/*
 * Copyright (C) 2017 The Android Open Source Project
 * Copyright (C) 2023 The LineageOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.dialer.searchfragment.cp2;

import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.database.MergeCursor;
import android.net.Uri;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.ContactsContract.Directory;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.loader.content.CursorLoader;

import com.android.dialer.R;
import com.android.dialer.common.LogUtil;
import com.android.dialer.contacts.ContactsComponent;
import com.android.dialer.contacts.displaypreference.ContactDisplayPreferences.DisplayOrder;
import com.android.dialer.contacts.displaypreference.ContactDisplayPreferences.SortOrder;
import com.android.dialer.dialhistory.DialHistory;
import com.android.dialer.searchfragment.common.Projections;
import com.android.dialer.searchfragment.common.SearchCursor;
import com.android.dialer.smartdial.SmartDialCursorLoader;
import com.android.dialer.util.PermissionsUtil;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Cursor Loader for CP2 contacts. */
public final class SearchContactsCursorLoader extends CursorLoader {

  /** How many distinct numbers the empty-query "frequently called" list may show. */
  private static final int MAX_FREQUENTS = 25;

  private final String query;
  private final boolean isRegularSearch;

  /** @param query Contacts cursor will be filtered based on this query. */
  public SearchContactsCursorLoader(
          Context context, @Nullable String query, boolean isRegularSearch) {
    super(
        context,
        buildUri(query),
        getProjection(context),
        getWhere(context),
        null,
        getSortKey(context) + " ASC");
    this.query = TextUtils.isEmpty(query) ? "" : query;
    this.isRegularSearch = isRegularSearch;
  }

  private static String[] getProjection(Context context) {
    boolean displayOrderPrimary =
        (ContactsComponent.get(context).contactDisplayPreferences().getDisplayOrder()
            == DisplayOrder.PRIMARY);
    return displayOrderPrimary
        ? Projections.CP2_PROJECTION
        : Projections.CP2_PROJECTION_ALTERNATIVE;
  }

  private static String getWhere(Context context) {
    String where = getProjection(context)[Projections.DISPLAY_NAME] + " IS NOT NULL";
    where += " AND " + Phone.NUMBER + " IS NOT NULL";
    return where;
  }

  private static String getSortKey(Context context) {
    boolean sortOrderPrimary =
        (ContactsComponent.get(context).contactDisplayPreferences().getSortOrder()
            == SortOrder.BY_PRIMARY);
    return sortOrderPrimary ? Phone.SORT_KEY_PRIMARY : Phone.SORT_KEY_ALTERNATIVE;
  }

  private static Uri buildUri(String query) {
    return Phone.CONTENT_FILTER_URI.buildUpon().appendPath(query).build();
  }

  @Override
  public Cursor loadInBackground() {
    if (!PermissionsUtil.hasContactsReadPermissions(getContext())) {
      LogUtil.i("SearchContactsCursorLoader.loadInBackground", "Contacts permission denied.");
      return null;
    }
    if (isRegularSearch && query.isEmpty()) {
      // Phone.CONTENT_FILTER_URI + appendPath("") yields ".../filter/", whose last path
      // segment is the literal word "filter" once Uri drops the empty trailing segment, so
      // the provider searched for "filter" and an empty search box listed whichever contact
      // happens to contain that word. Nothing has been typed yet: offer the most-dialed
      // contacts instead.
      return frequentsLoadInBackground();
    }
    return isRegularSearch ? regularSearchLoadInBackground() : dialpadSearchLoadInBackground();
  }

  /** Contacts to offer before anything is typed: the most-dialed numbers, most frequent first. */
  private Cursor frequentsLoadInBackground() {
    Context context = getContext();
    List<Map.Entry<String, DialHistory.Rank>> top =
        DialHistory.get(context).topNumbers(MAX_FREQUENTS);
    if (top.isEmpty()) {
      return RegularSearchCursor.newInstance(context, null);
    }
    // Match on the provider's E.164 column and, for numbers it could not normalize, on the
    // number exactly as dialed.
    StringBuilder where = new StringBuilder(getWhere(context)).append(" AND (");
    List<String> args = new ArrayList<>();
    where.append(Phone.NORMALIZED_NUMBER).append(" IN (");
    for (int i = 0; i < top.size(); i++) {
      where.append(i == 0 ? "?" : ",?");
      args.add(top.get(i).getKey());
    }
    where.append(") OR ").append(Phone.NUMBER).append(" IN (");
    for (int i = 0; i < top.size(); i++) {
      where.append(i == 0 ? "?" : ",?");
      args.add(top.get(i).getValue().rawNumber);
    }
    where.append("))");
    Cursor cursor =
        context
            .getContentResolver()
            .query(
                Phone.CONTENT_URI,
                getProjection(context),
                where.toString(),
                args.toArray(new String[0]),
                getSortKey(context) + " ASC");
    LogUtil.i(
        "SearchContactsCursorLoader.frequents",
        "%d dialed numbers, %d rows",
        top.size(),
        cursor == null ? -1 : cursor.getCount());
    return RegularSearchCursor.newInstance(
        context, rankByDialHistory(context, cursor), R.string.frequently_called);
  }

  private Cursor regularSearchLoadInBackground() {
    return RegularSearchCursor.newInstance(
        getContext(), rankByDialHistory(getContext(), super.loadInBackground()));
  }

  /**
   * Reorders the provider's alphabetical rows by outgoing-call history: contacts dialed most come
   * first, and inside a contact its numbers are listed most-recently-dialed first. Rows without
   * history keep their original relative order.
   */
  @Nullable
  private static Cursor rankByDialHistory(Context context, @Nullable Cursor cursor) {
    if (cursor == null || cursor.getCount() == 0) {
      return cursor;
    }
    String[] columns = cursor.getColumnNames();
    DialHistory history = DialHistory.get(context);
    // contactId -> rows, in first-seen (alphabetical) order
    Map<Long, List<RankedRow>> byContact = new LinkedHashMap<>();
    // A contact merged from several raw contacts (Google + SIM + WhatsApp ...) has the same
    // number once per raw contact; the filter URI folds those, a plain data query does not.
    Set<String> seen = new HashSet<>();
    cursor.moveToPosition(-1);
    while (cursor.moveToNext()) {
      String number = cursor.getString(Projections.PHONE_NUMBER);
      long contactId = cursor.getLong(Projections.CONTACT_ID);
      String key = history.key(number);
      if (!seen.add(contactId + "/" + (key != null ? key : number))) {
        continue;
      }
      RankedRow row = new RankedRow();
      row.values = copyRow(cursor, columns);
      row.rank = history.rank(number);
      List<RankedRow> rows = byContact.get(contactId);
      if (rows == null) {
        rows = new ArrayList<>();
        byContact.put(contactId, rows);
      }
      rows.add(row);
    }
    cursor.close();

    List<List<RankedRow>> contacts = new ArrayList<>(byContact.values());
    for (List<RankedRow> rows : contacts) {
      Collections.sort(rows, (a, b) -> Long.compare(b.rank.lastTime, a.rank.lastTime));
    }
    Collections.sort(
        contacts,
        (a, b) -> {
          int countA = 0;
          int countB = 0;
          long lastA = 0;
          long lastB = 0;
          for (RankedRow r : a) {
            countA += r.rank.count;
            lastA = Math.max(lastA, r.rank.lastTime);
          }
          for (RankedRow r : b) {
            countB += r.rank.count;
            lastB = Math.max(lastB, r.rank.lastTime);
          }
          return countA != countB ? Integer.compare(countB, countA) : Long.compare(lastB, lastA);
        });

    MatrixCursor sorted = new MatrixCursor(columns);
    for (List<RankedRow> rows : contacts) {
      for (RankedRow row : rows) {
        sorted.addRow(row.values);
      }
    }
    return sorted;
  }

  private static class RankedRow {
    Object[] values;
    DialHistory.Rank rank;
  }

  private static Object[] copyRow(Cursor cursor, String[] columns) {
    Object[] row = new Object[columns.length];
    for (int i = 0; i < columns.length; i++) {
      switch (cursor.getType(i)) {
        case Cursor.FIELD_TYPE_INTEGER:
          row[i] = cursor.getLong(i);
          break;
        case Cursor.FIELD_TYPE_STRING:
          row[i] = cursor.getString(i);
          break;
        case Cursor.FIELD_TYPE_FLOAT:
          row[i] = cursor.getDouble(i);
          break;
        case Cursor.FIELD_TYPE_BLOB:
          row[i] = cursor.getBlob(i);
          break;
        case Cursor.FIELD_TYPE_NULL:
        default:
          break;
      }
    }
    return row;
  }

  private Cursor dialpadSearchLoadInBackground() {
    SmartDialCursorLoader loader = new SmartDialCursorLoader(getContext());
    loader.configureQuery(query);
    Cursor cursor = loader.loadInBackground();
    return SmartDialCursor.newInstance(getContext(), cursor);
  }

  static class SmartDialCursor extends MergeCursor implements SearchCursor {

    static SmartDialCursor newInstance(Context context, Cursor smartDialCursor) {
      if (smartDialCursor == null || smartDialCursor.getCount() == 0) {
        LogUtil.i("SmartDialCursor.newInstance", "Cursor was null or empty");
        return new SmartDialCursor(new Cursor[] {new MatrixCursor(Projections.CP2_PROJECTION)});
      }

      MatrixCursor headerCursor = new MatrixCursor(HEADER_PROJECTION);
      headerCursor.addRow(new String[] {context.getString(R.string.all_contacts)});
      return new SmartDialCursor(
          new Cursor[] {headerCursor, convertSmartDialCursorToSearchCursor(smartDialCursor)});
    }

    private SmartDialCursor(Cursor[] cursors) {
      super(cursors);
    }

    @Override
    public boolean isHeader() {
      return isFirst();
    }

    @Override
    public boolean updateQuery(@Nullable String query) {
      return false;
    }

    @Override
    public long getDirectoryId() {
      return Directory.DEFAULT;
    }

    private static MatrixCursor convertSmartDialCursorToSearchCursor(Cursor smartDialCursor) {
      MatrixCursor cursor = new MatrixCursor(Projections.CP2_PROJECTION);
      if (!smartDialCursor.moveToFirst()) {
        return cursor;
      }

      do {
        Object[] newRow = new Object[Projections.CP2_PROJECTION.length];
        for (int i = 0; i < Projections.CP2_PROJECTION.length; i++) {
          String column = Projections.CP2_PROJECTION[i];
          int index = smartDialCursor.getColumnIndex(column);
          if (index != -1) {
            switch (smartDialCursor.getType(index)) {
              case FIELD_TYPE_INTEGER:
                newRow[i] = smartDialCursor.getInt(index);
                break;
              case FIELD_TYPE_STRING:
                newRow[i] = smartDialCursor.getString(index);
                break;
              case FIELD_TYPE_FLOAT:
                newRow[i] = smartDialCursor.getFloat(index);
                break;
              case FIELD_TYPE_BLOB:
                newRow[i] = smartDialCursor.getBlob(index);
                break;
              case FIELD_TYPE_NULL:
              default:
                // No-op
                break;
            }
          }
        }
        cursor.addRow(newRow);
      } while (smartDialCursor.moveToNext());
      return cursor;
    }
  }

  static class RegularSearchCursor extends MergeCursor implements SearchCursor {

    static RegularSearchCursor newInstance(Context context, Cursor regularSearchCursor) {
      return newInstance(context, regularSearchCursor, R.string.all_contacts);
    }

    static RegularSearchCursor newInstance(
        Context context, Cursor regularSearchCursor, int headerRes) {
      if (regularSearchCursor == null || regularSearchCursor.getCount() == 0) {
        LogUtil.i("RegularSearchCursor.newInstance", "Cursor was null or empty");
        return new RegularSearchCursor(new Cursor[] {new MatrixCursor(Projections.CP2_PROJECTION)});
      }

      MatrixCursor headerCursor = new MatrixCursor(HEADER_PROJECTION);
      headerCursor.addRow(new String[] {context.getString(headerRes)});
      return new RegularSearchCursor(new Cursor[] {headerCursor, regularSearchCursor});
    }

    public RegularSearchCursor(Cursor[] cursors) {
      super(cursors);
    }

    @Override
    public boolean isHeader() {
      return isFirst();
    }

    @Override
    public boolean updateQuery(@NonNull String query) {
      return false; // no-op
    }

    @Override
    public long getDirectoryId() {
      return 0; // no-op
    }
  }
}
