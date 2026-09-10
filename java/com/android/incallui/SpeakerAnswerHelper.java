/*
 * Copyright (C) 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.incallui;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.telecom.CallAudioState;
import com.android.dialer.common.LogUtil;
import com.android.incallui.audiomode.AudioModeProvider;
import com.android.incallui.call.TelecomAdapter;
import com.android.incallui.audiomode.AudioModeProvider.AudioModeListener;

/**
 * Keeps the audio route on the speaker for a few seconds after "Answer on speaker".
 *
 * <p>A single setAudioRoute(ROUTE_SPEAKER) right after answering is not enough when a Bluetooth
 * headset is connected: Telecom brings the SCO/LE link up once the call goes active (often more
 * than a second later) and moves the route to Bluetooth, overriding the earlier request. So the
 * request is treated as sticky for a short window — every route change away from the speaker
 * inside that window is answered with another ROUTE_SPEAKER request.
 */
final class SpeakerAnswerHelper implements AudioModeListener {

  private static final long STICKY_WINDOW_MS = 8000;
  private static final long RETRY_DELAY_MS = 700;
  private static final int MAX_REASSERTS = 6;

  private static SpeakerAnswerHelper active;

  private final Handler handler = new Handler(Looper.getMainLooper());
  private final long deadline = SystemClock.uptimeMillis() + STICKY_WINDOW_MS;
  private final Runnable assertSpeakerRunnable = this::assertSpeaker;
  private int reasserts;

  static void request() {
    if (active != null) {
      active.finish();
    }
    active = new SpeakerAnswerHelper();
    active.start();
  }

  private void start() {
    AudioModeProvider.getInstance().addListener(this);
    // First attempt as soon as the call is likely active; the listener covers later overrides.
    handler.postDelayed(assertSpeakerRunnable, RETRY_DELAY_MS);
    handler.postDelayed(this::finish, STICKY_WINDOW_MS);
  }

  private void assertSpeaker() {
    if (SystemClock.uptimeMillis() > deadline || reasserts >= MAX_REASSERTS) {
      finish();
      return;
    }
    CallAudioState state = AudioModeProvider.getInstance().getAudioState();
    if (state.getRoute() == CallAudioState.ROUTE_SPEAKER) {
      return;
    }
    if ((state.getSupportedRouteMask() & CallAudioState.ROUTE_SPEAKER) == 0) {
      LogUtil.i("SpeakerAnswerHelper.assertSpeaker", "speaker not supported: " + state);
      return;
    }
    reasserts++;
    LogUtil.i("SpeakerAnswerHelper.assertSpeaker", "route " + state.getRoute()
        + " -> speaker (attempt " + reasserts + ")");
    TelecomAdapter.getInstance().setAudioRoute(CallAudioState.ROUTE_SPEAKER);
  }

  @Override
  public void onAudioStateChanged(CallAudioState audioState) {
    if (audioState.getRoute() != CallAudioState.ROUTE_SPEAKER) {
      // Let Telecom settle its own transition (e.g. BT SCO coming up) before overriding it.
      handler.removeCallbacks(assertSpeakerRunnable);
      handler.postDelayed(assertSpeakerRunnable, 300);
    }
  }

  private void finish() {
    handler.removeCallbacksAndMessages(null);
    AudioModeProvider.getInstance().removeListener(this);
    if (active == this) {
      active = null;
    }
  }
}
