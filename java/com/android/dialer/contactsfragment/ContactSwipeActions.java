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

package com.android.dialer.contactsfragment;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.os.Handler;
import android.os.Looper;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.telephony.PhoneNumberUtils;
import android.widget.Toast;

import com.android.dialer.R;
import com.android.dialer.callintent.CallInitiationType;
import com.android.dialer.callintent.CallIntentBuilder;
import com.android.dialer.precall.PreCall;
import com.android.dialer.util.DialerUtils;
import com.android.dialer.util.IntentUtil;

import java.util.ArrayList;
import java.util.List;

/**
 * Swipe actions for the Contacts tab: looks up the contact's numbers off the main thread, then
 * calls or messages the default number (or the only one), or lets the user pick one.
 */
final class ContactSwipeActions {

  private static final String[] PROJECTION = {
    Phone.NUMBER, Phone.TYPE, Phone.LABEL, Phone.IS_SUPER_PRIMARY
  };

  private ContactSwipeActions() {}

  static void run(Context context, long contactId, boolean call) {
    final Context app = context.getApplicationContext();
    final Handler main = new Handler(Looper.getMainLooper());
    new Thread(
            () -> {
              final List<String> numbers = new ArrayList<>();
              final List<String> labels = new ArrayList<>();
              String primary = null;
              try (Cursor c =
                  app.getContentResolver()
                      .query(
                          Phone.CONTENT_URI,
                          PROJECTION,
                          Phone.CONTACT_ID + "=?",
                          new String[] {String.valueOf(contactId)},
                          null)) {
                while (c != null && c.moveToNext()) {
                  String number = c.getString(0);
                  if (number == null || number.isEmpty() || contains(numbers, number)) {
                    continue;
                  }
                  numbers.add(number);
                  labels.add(
                      Phone.getTypeLabel(app.getResources(), c.getInt(1), c.getString(2))
                          + ": "
                          + number);
                  if (c.getInt(3) != 0) {
                    primary = number;
                  }
                }
              }
              final String chosen = primary != null || numbers.size() != 1 ? primary
                  : numbers.get(0);
              main.post(() -> deliver(context, call, chosen, numbers, labels));
            },
            "ContactSwipe")
        .start();
  }

  private static boolean contains(List<String> numbers, String number) {
    for (String n : numbers) {
      if (PhoneNumberUtils.compare(n, number)) {
        return true;
      }
    }
    return false;
  }

  private static void deliver(
      Context context, boolean call, String chosen, List<String> numbers, List<String> labels) {
    if (context instanceof Activity && ((Activity) context).isFinishing()) {
      return;
    }
    if (chosen != null) {
      act(context, call, chosen);
    } else if (numbers.isEmpty()) {
      Toast.makeText(context, R.string.swipe_no_phone_number, Toast.LENGTH_SHORT).show();
    } else {
      new AlertDialog.Builder(context)
          .setTitle(call ? R.string.swipe_action_call : R.string.swipe_action_message)
          .setItems(
              labels.toArray(new CharSequence[0]),
              (dialog, which) -> act(context, call, numbers.get(which)))
          .show();
    }
  }

  private static void act(Context context, boolean call, String number) {
    final Intent intent =
        call
            ? PreCall.getIntent(
                context, new CallIntentBuilder(number, CallInitiationType.Type.REGULAR_SEARCH))
            : IntentUtil.getSendSmsIntent(number);
    DialerUtils.startActivityWithErrorToast(context, intent);
  }
}
