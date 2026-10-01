/*
 * Copyright (C) 2026 The LineageOS Project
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

package com.android.dialer.dialhistory;

import android.content.Context;
import android.database.ContentObserver;
import android.database.Cursor;
import android.os.SystemClock;
import android.provider.CallLog.Calls;
import android.telephony.PhoneNumberUtils;
import android.text.TextUtils;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;
import androidx.collection.ArrayMap;
import com.android.dialer.common.LogUtil;
import com.android.dialer.location.GeoUtil;
import com.android.dialer.util.PermissionsUtil;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Outgoing-call history per phone number, used to rank search results.
 *
 * <p>ContactsProvider's {@code times_used} / {@code last_time_used} columns are always 0 since
 * Android 10, so the smart-dial sort order silently degraded to alphabetical. This rebuilds the
 * same signal from the call log: how often and how recently each number was dialed.
 *
 * <p>The table is loaded lazily on a worker thread and invalidated by a call-log observer.
 */
public final class DialHistory {

  /** Dial statistics of one number; {@link #NONE} when the number was never dialed. */
  public static final class Rank {
    public final int count;
    public final long lastTime;
    /** The number exactly as it was last dialed (empty for {@link #NONE}). */
    public final String rawNumber;

    Rank(int count, long lastTime, String rawNumber) {
      this.count = count;
      this.lastTime = lastTime;
      this.rawNumber = rawNumber;
    }

    public boolean isEmpty() {
      return count == 0;
    }
  }

  public static final Rank NONE = new Rank(0, 0, "");

  private static final long MAX_AGE_MS = 15 * 60 * 1000;

  private static DialHistory instance;

  private final Context context;
  private final Object lock = new Object();
  private Map<String, Rank> ranks = new ArrayMap<>();
  private boolean dirty = true;
  private long loadedAt;

  private DialHistory(Context context) {
    this.context = context.getApplicationContext();
    if (PermissionsUtil.hasCallLogReadPermissions(this.context)) {
      this.context
          .getContentResolver()
          .registerContentObserver(
              Calls.CONTENT_URI,
              true,
              new ContentObserver(null) {
                @Override
                public void onChange(boolean selfChange) {
                  synchronized (lock) {
                    dirty = true;
                  }
                }
              });
    }
  }

  public static synchronized DialHistory get(Context context) {
    if (instance == null) {
      instance = new DialHistory(context);
    }
    return instance;
  }

  /** Normalizes a number the same way for contacts and call-log rows so they can be matched. */
  @Nullable
  public String key(@Nullable String number) {
    if (TextUtils.isEmpty(number)) {
      return null;
    }
    String e164 = PhoneNumberUtils.formatNumberToE164(number, GeoUtil.getCurrentCountryIso(context));
    if (!TextUtils.isEmpty(e164)) {
      return e164;
    }
    String normalized = PhoneNumberUtils.normalizeNumber(number);
    return TextUtils.isEmpty(normalized) ? null : normalized;
  }

  @NonNull
  @WorkerThread
  public Rank rank(@Nullable String number) {
    String key = key(number);
    if (key == null) {
      return NONE;
    }
    ensureLoaded();
    Rank rank;
    synchronized (lock) {
      rank = ranks.get(key);
    }
    return rank == null ? NONE : rank;
  }

  /**
   * The most-dialed numbers, most frequent first (ties: most recent first), at most {@code limit}
   * entries. Each entry's key is the E.164 form, its value the number as last dialed.
   */
  @NonNull
  @WorkerThread
  public List<Map.Entry<String, Rank>> topNumbers(int limit) {
    ensureLoaded();
    // ranks is an ArrayMap, whose entrySet() iterator hands out ONE recycled Map.Entry
    // object: copying the set gives N references to the last entry. Copy the pairs.
    List<Map.Entry<String, Rank>> all = new ArrayList<>();
    synchronized (lock) {
      for (Map.Entry<String, Rank> e : ranks.entrySet()) {
        all.add(new AbstractMap.SimpleImmutableEntry<>(e.getKey(), e.getValue()));
      }
    }
    Collections.sort(
        all,
        (a, b) -> {
          if (a.getValue().count != b.getValue().count) {
            return b.getValue().count - a.getValue().count;
          }
          return Long.compare(b.getValue().lastTime, a.getValue().lastTime);
        });
    return all.size() > limit ? new ArrayList<>(all.subList(0, limit)) : all;
  }

  @WorkerThread
  private void ensureLoaded() {
    synchronized (lock) {
      if (!dirty && SystemClock.elapsedRealtime() - loadedAt < MAX_AGE_MS) {
        return;
      }
    }
    Map<String, Rank> fresh = load();
    synchronized (lock) {
      ranks = fresh;
      dirty = false;
      loadedAt = SystemClock.elapsedRealtime();
    }
  }

  @WorkerThread
  private Map<String, Rank> load() {
    Map<String, Rank> result = new ArrayMap<>();
    if (!PermissionsUtil.hasCallLogReadPermissions(context)) {
      return result;
    }
    try (Cursor cursor =
        context
            .getContentResolver()
            .query(
                Calls.CONTENT_URI,
                new String[] {Calls.NUMBER, Calls.DATE},
                Calls.TYPE + " = " + Calls.OUTGOING_TYPE,
                null,
                null)) {
      if (cursor == null) {
        return result;
      }
      while (cursor.moveToNext()) {
        String raw = cursor.getString(0);
        String key = key(raw);
        if (key == null) {
          continue;
        }
        long date = cursor.getLong(1);
        Rank old = result.get(key);
        if (old == null) {
          result.put(key, new Rank(1, date, raw));
        } else {
          boolean newer = date >= old.lastTime;
          result.put(
              key,
              new Rank(old.count + 1, newer ? date : old.lastTime, newer ? raw : old.rawNumber));
        }
      }
    } catch (Exception e) {
      LogUtil.w("DialHistory.load", "call log query failed", e);
    }
    LogUtil.i("DialHistory.load", "%d dialed numbers", result.size());
    return result;
  }
}
