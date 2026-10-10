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

package com.android.dialer.widget;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.view.HapticFeedbackConstants;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.RecyclerView;

import com.android.dialer.R;

/**
 * Samsung-style swipe actions on a list entry: swipe right to call, swipe left to message. The
 * entry springs back after the action, nothing is removed. View holders opt in by implementing
 * {@link Target}; every other row (headers, promos, "add contact") does not swipe.
 */
public final class SwipeToActHelper extends ItemTouchHelper.SimpleCallback {

  /** A row that can be swiped. */
  public interface Target {
    boolean canSwipeCall();

    boolean canSwipeMessage();

    void onSwipeCall();

    void onSwipeMessage();

    /**
     * The part of the row that slides. Defaults to the whole row; rows that carry a section
     * header (the call log's "Today" / "Yesterday", the contacts' letter) return the entry below
     * it so the header stays put.
     */
    default View getSwipeView() {
      return null;
    }
  }

  private static final float THRESHOLD = 0.4f;
  private static final int CALL_COLOR = Color.rgb(0x2E, 0xA0, 0x4F);
  private static final int MESSAGE_COLOR = Color.rgb(0x2F, 0x7C, 0xE0);

  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Drawable callIcon;
  private final Drawable messageIcon;
  private final int iconMargin;

  private RecyclerView.ViewHolder armedHolder;
  private boolean armed;

  private SwipeToActHelper(Context context) {
    super(0, ItemTouchHelper.LEFT | ItemTouchHelper.RIGHT);
    callIcon = context.getDrawable(R.drawable.quantum_ic_call_vd_theme_24).mutate();
    messageIcon = context.getDrawable(R.drawable.quantum_ic_message_vd_theme_24).mutate();
    callIcon.setTint(Color.WHITE);
    messageIcon.setTint(Color.WHITE);
    iconMargin = Math.round(24 * context.getResources().getDisplayMetrics().density);
  }

  public static void attach(RecyclerView recyclerView) {
    new ItemTouchHelper(new SwipeToActHelper(recyclerView.getContext()))
        .attachToRecyclerView(recyclerView);
  }

  @Override
  public int getSwipeDirs(
      @NonNull RecyclerView recyclerView, @NonNull RecyclerView.ViewHolder holder) {
    if (!(holder instanceof Target)) {
      return 0;
    }
    Target target = (Target) holder;
    return (target.canSwipeCall() ? ItemTouchHelper.RIGHT : 0)
        | (target.canSwipeMessage() ? ItemTouchHelper.LEFT : 0);
  }

  @Override
  public boolean onMove(
      @NonNull RecyclerView recyclerView,
      @NonNull RecyclerView.ViewHolder holder,
      @NonNull RecyclerView.ViewHolder target) {
    return false;
  }

  @Override
  public float getSwipeThreshold(@NonNull RecyclerView.ViewHolder holder) {
    return THRESHOLD;
  }

  @Override
  public float getSwipeEscapeVelocity(float defaultValue) {
    // A quick flick while scrolling must not place a call: only a deliberate drag counts.
    return defaultValue * 8;
  }

  @Override
  public void onSwiped(@NonNull RecyclerView.ViewHolder holder, int direction) {
    RecyclerView.Adapter<?> adapter = holder.getBindingAdapter();
    int position = holder.getBindingAdapterPosition();
    if (adapter != null && position != RecyclerView.NO_POSITION) {
      adapter.notifyItemChanged(position); // spring the row back
    }
    Target target = (Target) holder;
    if (direction == ItemTouchHelper.RIGHT) {
      target.onSwipeCall();
    } else {
      target.onSwipeMessage();
    }
  }

  private static View swipeView(RecyclerView.ViewHolder holder) {
    View view = holder instanceof Target ? ((Target) holder).getSwipeView() : null;
    return view != null ? view : holder.itemView;
  }

  @Override
  public void onSelectedChanged(RecyclerView.ViewHolder holder, int actionState) {
    if (holder != null) {
      getDefaultUIUtil().onSelected(swipeView(holder));
    }
  }

  @Override
  public void clearView(
      @NonNull RecyclerView recyclerView, @NonNull RecyclerView.ViewHolder holder) {
    getDefaultUIUtil().clearView(swipeView(holder));
    if (holder == armedHolder) {
      armedHolder = null;
      armed = false;
    }
  }

  @Override
  public void onChildDraw(
      @NonNull Canvas c,
      @NonNull RecyclerView recyclerView,
      @NonNull RecyclerView.ViewHolder holder,
      float dX,
      float dY,
      int actionState,
      boolean isCurrentlyActive) {
    View view = swipeView(holder);
    if (actionState == ItemTouchHelper.ACTION_STATE_SWIPE && dX != 0) {
      View item = holder.itemView;
      // The sliding part's bounds in RecyclerView coordinates (it may be nested in the row).
      int top = item.getTop() + view.getTop();
      int bottom = top + view.getHeight();
      int start = item.getLeft() + view.getLeft();
      int end = start + view.getWidth();
      boolean call = dX > 0;
      paint.setColor(call ? CALL_COLOR : MESSAGE_COLOR);
      float left = call ? start : end + dX;
      float right = call ? start + dX : end;
      c.drawRect(left, top, right, bottom, paint);

      Drawable icon = call ? callIcon : messageIcon;
      int size = icon.getIntrinsicWidth();
      int iconTop = top + (bottom - top - size) / 2;
      int iconLeft = call ? start + iconMargin : end - iconMargin - size;
      icon.setBounds(iconLeft, iconTop, iconLeft + size, iconTop + size);
      c.save();
      c.clipRect(left, top, right, bottom);
      icon.draw(c);
      c.restore();

      if (isCurrentlyActive) {
        boolean past = Math.abs(dX) >= view.getWidth() * THRESHOLD;
        if (holder != armedHolder) {
          armedHolder = holder;
          armed = false;
        }
        if (past != armed) {
          armed = past;
          if (past) {
            item.performHapticFeedback(HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE);
          }
        }
      }
    }
    getDefaultUIUtil().onDraw(c, recyclerView, view, dX, dY, actionState, isCurrentlyActive);
  }

  @Override
  public void onChildDrawOver(
      @NonNull Canvas c,
      @NonNull RecyclerView recyclerView,
      RecyclerView.ViewHolder holder,
      float dX,
      float dY,
      int actionState,
      boolean isCurrentlyActive) {
    getDefaultUIUtil()
        .onDrawOver(c, recyclerView, swipeView(holder), dX, dY, actionState, isCurrentlyActive);
  }
}
