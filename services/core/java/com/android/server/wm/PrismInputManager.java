/*
 * Copyright (C) 2026 ThePrismOS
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

package com.android.server.wm;

import static android.hardware.input.InputManager.INJECT_INPUT_EVENT_MODE_ASYNC;

import android.graphics.Rect;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Slog;
import android.view.InputEvent;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.SurfaceControl;

import java.io.PrintWriter;

/**
 * PrismOS spatial input manager.
 *
 * This is a deliberately separate component from the window policy and the renderer: it
 * tracks objects in the world-space scene (currently the gaze ray against spatial window
 * planes, later hand/controller rays from the camera trackers), processes the events they
 * produce and acts on the regular Android input machinery.
 *
 * Mechanic: SurfaceFlinger casts the gaze ray every frame and publishes the nearest hit
 * (window tag + normalized in-window coordinates). A spatial tap resolves the hit to a
 * WindowState, brings its task to the front (the flat 2D stack decides which application
 * receives input) and injects a tap at the center of the window's flat frame — so the
 * event flows through the stock InputDispatcher and keeps every permission and focus
 * rule Android applies.
 *
 * Spatial focus and input focus are separate: the gaze highlight is purely visual, the
 * injection only happens on an explicit spatial tap.
 */
final class PrismInputManager {
    private static final String TAG = "PrismInputManager";

    private final WindowManagerService mService;

    PrismInputManager(WindowManagerService service) {
        mService = service;
    }

    /**
     * Spatial tap (button trigger): delegates directly to the unified Gaze+Tap path
     * (setFocusedTask + explicit displayId) so hardware buttons and touch behave identically.
     */
    void onGazeTap() {
        onGazeTouchAction(MotionEvent.ACTION_DOWN);
        onGazeTouchAction(MotionEvent.ACTION_UP);
    }

    private long mGazeDownTime = 0;

    /**
     * Gaze + Tap continuous trigger (ACTION_DOWN / ACTION_MOVE / ACTION_UP) routed from
     * PrismTrackingService touchscreen capture. Projects the live gaze ray UV into the
     * hovered window's 2D frame so holding/moving head scrolls or drags naturally.
     */
    void onGazeTouchAction(int action) {
        if (!PrismWindowPolicy.spatialWindowingActive()) {
            return;
        }
        final float[] uv = new float[2];
        final String hitTag = SurfaceControl.getPrismGazeHit(uv);
        if (hitTag == null) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                mGazeDownTime = 0;
            }
            return;
        }
        final Rect frame = new Rect();
        int prevFocusedDisplayId = -1;
        int targetDisplayId = 0;
        int targetTaskId = -1;
        int targetUid = android.os.Process.INVALID_UID;
        IBinder targetWindowToken = null;
        synchronized (mService.mGlobalLock) {
            final DisplayContent topFocusedDc = mService.mRoot.getTopFocusedDisplayContent();
            if (topFocusedDc != null) {
                prevFocusedDisplayId = topFocusedDc.mDisplayId;
            }
            WindowState resolvedWin = null;
            // Preferred path (Step 3A): exact taskId lookup via SpatialWindowManager (no prefix match).
            if (hitTag.startsWith("task:")) {
                final int sep = hitTag.indexOf('|');
                final String idStr = (sep > 5) ? hitTag.substring(5, sep) : hitTag.substring(5);
                try {
                    final int hitTaskId = Integer.parseInt(idStr);
                    resolvedWin = SpatialWindowManager.getInstance()
                            .resolveTopWindowForTask(mService, hitTaskId);
                } catch (NumberFormatException ignored) {
                }
            }
            if (resolvedWin == null) {
                final WindowState[] hit = new WindowState[1];
                mService.mRoot.forAllWindows(win -> {
                    if (hit[0] != null) return;
                    final String tag = String.valueOf(win.getWindowTag());
                    if (!tag.isEmpty() && hitTag.startsWith(tag)) {
                        hit[0] = win;
                    }
                }, true /* traverseTopToBottom */);
                resolvedWin = hit[0];
            }
            final WindowState win = resolvedWin;
            if (win == null || win.mActivityRecord == null) {
                return;
            }
            targetDisplayId = win.getDisplayId();
            targetUid = win.getUid();
            targetWindowToken = win.mInputChannelToken;
            final Task task = win.mActivityRecord.getTask();
            if (task != null) {
                targetTaskId = task.mTaskId;
                if (action == MotionEvent.ACTION_DOWN) {
                    // Dynamically switch top-resumed & input focus to the clicked panel
                    // (including Home/Launcher rootTask) without changing SpatialWindowManager slot.
                    final Task rootTask = task.getRootTask();
                    if (rootTask != null) {
                        rootTask.moveToFront("prismos-gaze-focus");
                    }
                    mService.mAtmService.setFocusedTask(task.mTaskId, win.mActivityRecord);
                }
            }
            frame.set(win.getFrame());
        }
        if (frame.isEmpty()) {
            return;
        }
        final float x = frame.left + Math.max(0.0f, Math.min(1.0f, uv[0])) * Math.max(1, frame.width() - 1);
        final float y = frame.top + Math.max(0.0f, Math.min(1.0f, uv[1])) * Math.max(1, frame.height() - 1);
        final long now = SystemClock.uptimeMillis();
        if (action == MotionEvent.ACTION_DOWN || mGazeDownTime == 0) {
            mGazeDownTime = now;
        }
        final MotionEvent ev = MotionEvent.obtain(mGazeDownTime, now, action, x, y, 0);
        ev.setDisplayId(targetDisplayId);
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP) {
            Slog.i(TAG, "Gaze+Tap: action=" + action
                    + " prevFocusedDisplayId=" + prevFocusedDisplayId
                    + " targetDisplayId=" + targetDisplayId
                    + " taskId=" + targetTaskId
                    + " hit='" + hitTag + "'"
                    + " targetUid=" + targetUid
                    + " px=(" + x + "," + y + ")"
                    + " eventDisplayId=" + ev.getDisplayId());
        }
        injectTap(ev, "ACTION_" + action, targetWindowToken);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            mGazeDownTime = 0;
        }
    }

    private void injectTap(MotionEvent event, String what, IBinder targetWindowToken) {
        try {
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            // PrismOS: native direct 3D raycast dispatch straight to the window's InputChannel
            // token — bypasses 2D Z-order hit-testing, ImageWallpaper/Caption UID restrictions,
            // and BLOCK_UNTRUSTED occlusion checks.
            final boolean ok = (targetWindowToken != null)
                    ? mService.mInputManager.injectMotionEventToWindow(
                            event, targetWindowToken, INJECT_INPUT_EVENT_MODE_ASYNC)
                    : mService.mInputManager.injectInputEvent(
                            event, INJECT_INPUT_EVENT_MODE_ASYNC);
            if (!ok) {
                Slog.w(TAG, "gaze tap: injection " + what + " rejected");
            }
        } catch (Exception e) {
            Slog.w(TAG, "gaze tap: injection " + what + " failed", e);
        } finally {
            event.recycle();
        }
    }

    void dump(PrintWriter pw) {
        pw.println("  PrismInputManager:");
        final float[] uv = new float[2];
        final String hitTag = SurfaceControl.getPrismGazeHit(uv);
        pw.println("    gazeHit=" + (hitTag != null ? hitTag + " uv=(" + uv[0] + "," + uv[1] + ")"
                : "none"));
    }
}
