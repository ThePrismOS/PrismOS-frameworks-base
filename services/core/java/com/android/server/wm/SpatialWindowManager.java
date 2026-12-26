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

import android.os.IBinder;
import android.os.SystemClock;
import android.app.WindowConfiguration;
import android.os.SystemProperties;
import android.util.Slog;

import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * PrismOS Step 3A: Single Source of Truth (SSOT) for spatial window identity,
 * persistent slot allocation, and cylindrical arc poses.
 *
 * Key invariants:
 *  - Every spatial window is keyed strictly by Android taskId.
 *  - slotIndex is allocated once when the task appears and is NEVER changed by
 *    Z-order, setFocusedTask(), or top-resumed transitions.
 *  - displayId is stored in SpatialWindowRecord in preparation for Step 3B
 *    (per-task VirtualDisplay isolation).
 */
public final class SpatialWindowManager {
    private static final String TAG = "SpatialWindowManager";

    /** SurfaceControl layer metadata keys reserved for PrismOS. */
    static final int METADATA_SPATIAL_FLAG = 10000;
    static final int METADATA_SPATIAL_TASK_ID = 10001;
    static final int METADATA_SPATIAL_SLOT_INDEX = 10002;


    private static volatile SpatialWindowManager sInstance;

    public static SpatialWindowManager getInstance() {
        SpatialWindowManager inst = sInstance;
        if (inst == null) {
            synchronized (SpatialWindowManager.class) {
                inst = sInstance;
                if (inst == null) {
                    inst = new SpatialWindowManager();
                    sInstance = inst;
                }
            }
        }
        return inst;
    }

    /** Authoritative placement record for one spatial task. */
    public static final class SpatialWindowRecord {
        public final int taskId;
        public int displayId;
        public IBinder windowToken;
        public int slotIndex;
        public float widthMeters;
        public float heightMeters;
        public float arcAngleRad;
        public float targetX;
        public float targetY;
        public float targetZ;
        public float yawDegrees;
        public long lastSeenUptimeMs;

        SpatialWindowRecord(int taskId, int slotIndex, int displayId) {
            this.taskId = taskId;
            this.slotIndex = slotIndex;
            this.displayId = displayId;
            this.heightMeters = 0.72f;
            this.widthMeters = 0.72f * 1.6f;
            this.lastSeenUptimeMs = SystemClock.uptimeMillis();
        }
    }

    private final Object mLock = new Object();
    private final Map<Integer, SpatialWindowRecord> mRecords = new LinkedHashMap<>();

    private SpatialWindowManager() {}

    /**
     * Registers or refreshes a spatial task record and returns its persistent slotIndex.
     * Never alters slotIndex on focus or Z-order changes.
     */
    public SpatialWindowRecord ensureRecord(WindowState win) {
        if (win == null || win.mActivityRecord == null) {
            return null;
        }
        final Task task = win.mActivityRecord.getTask();
        if (task == null || task.mTaskId <= 0) {
            return null;
        }
        final int taskId = task.mTaskId;
        final int displayId = win.getDisplayId();
        final IBinder token = win.mToken != null ? win.mToken.token : null;
        final long now = SystemClock.uptimeMillis();

        synchronized (mLock) {
            pruneDeadTasksLocked(win.mWmService);
            SpatialWindowRecord rec = mRecords.get(taskId);
            if (rec == null) {
                final int slot = nextFreeSlotLocked();
                rec = new SpatialWindowRecord(taskId, slot, displayId);
                mRecords.put(taskId, rec);
                recomputeArcPosesLocked();
                Slog.i(TAG, "registered taskId=" + taskId + " slot=" + slot
                        + " displayId=" + displayId);
            }
            rec.displayId = displayId;
            rec.windowToken = token;
            rec.lastSeenUptimeMs = now;
            // Step 3B Desktop Mode: ensure already-created fullscreen tasks (e.g. Home created
            // before spatial props were enabled) migrate cleanly into WINDOWING_MODE_FREEFORM.
            if (SystemProperties.getBoolean("debug.prismos.desktop_mode", true)
                    && task.getWindowingMode() == WindowConfiguration.WINDOWING_MODE_FULLSCREEN) {
                try {
                    final Task root = task.getRootTask();
                    if (root != null && root.getWindowingMode()
                            == WindowConfiguration.WINDOWING_MODE_FULLSCREEN) {
                        root.setWindowingMode(WindowConfiguration.WINDOWING_MODE_FREEFORM);
                    }
                    if (task.getWindowingMode() == WindowConfiguration.WINDOWING_MODE_FULLSCREEN) {
                        task.setWindowingMode(WindowConfiguration.WINDOWING_MODE_FREEFORM);
                    }
                    final android.graphics.Rect curBounds = task.getBounds();
                    if (curBounds == null || curBounds.width() >= 2000 || curBounds.height() >= 1060) {
                        task.setBounds(new android.graphics.Rect(0, 42, 1600, 1042));
                    }
                    Slog.i(TAG, "promoted taskId=" + taskId + " to WINDOWING_MODE_FREEFORM (1600x1000)");
                } catch (Throwable t) {
                    Slog.w(TAG, "failed to promote taskId=" + taskId + " to freeform", t);
                }
            } else if (SystemProperties.getBoolean("debug.prismos.desktop_mode", true)
                    && task.getWindowingMode() == WindowConfiguration.WINDOWING_MODE_FREEFORM) {
                final android.graphics.Rect curBounds = task.getBounds();
                if (curBounds != null && curBounds.height() > curBounds.width()
                        && curBounds.height() >= 1100) {
                    try {
                        task.setBounds(new android.graphics.Rect(0, 42, 1600, 1042));
                        Slog.i(TAG, "normalized portrait freeform taskId=" + taskId + " -> 1600x1000");
                    } catch (Throwable ignored) {
                    }
                }
            }
            return rec;
        }
    }

    public SpatialWindowRecord getRecord(int taskId) {
        synchronized (mLock) {
            return mRecords.get(taskId);
        }
    }

    public void removeTask(int taskId) {
        synchronized (mLock) {
            if (mRecords.remove(taskId) != null) {
                compactSlotsLocked();
                recomputeArcPosesLocked();
                Slog.i(TAG, "removed taskId=" + taskId + " remaining=" + mRecords.size());
            }
        }
    }

    public List<SpatialWindowRecord> getSnapshot() {
        synchronized (mLock) {
            final List<SpatialWindowRecord> list = new ArrayList<>(mRecords.values());
            list.sort(Comparator.comparingInt(r -> r.slotIndex));
            return Collections.unmodifiableList(list);
        }
    }

    /** Resolves a WindowState directly from a gaze-hit taskId (replaces prefix string match). */
    public WindowState resolveTopWindowForTask(WindowManagerService wms, int taskId) {
        if (wms == null || taskId <= 0) {
            return null;
        }
        final WindowState[] result = new WindowState[1];
        wms.mRoot.forAllWindows(win -> {
            if (result[0] != null || win == null || win.mActivityRecord == null) {
                return;
            }
            final Task task = win.mActivityRecord.getTask();
            if (task != null && task.mTaskId == taskId && PrismWindowPolicy.isSpatialWindow(win)) {
                result[0] = win;
            }
        }, true /* traverseTopToBottom */);
        return result[0];
    }

    private int nextFreeSlotLocked() {
        final Set<Integer> used = new HashSet<>();
        for (SpatialWindowRecord r : mRecords.values()) {
            used.add(r.slotIndex);
        }
        int slot = 0;
        while (used.contains(slot)) {
            slot++;
        }
        return slot;
    }

    private void compactSlotsLocked() {
        final List<SpatialWindowRecord> ordered = new ArrayList<>(mRecords.values());
        ordered.sort(Comparator.comparingInt(r -> r.slotIndex));
        for (int i = 0; i < ordered.size(); i++) {
            ordered.get(i).slotIndex = i;
        }
    }

    /**
     * Prunes ONLY tasks that no longer exist in WindowManager (genuinely closed).
     * Static screens never expire or reorder slots.
     */
    private void pruneDeadTasksLocked(WindowManagerService wms) {
        if (wms == null || wms.mRoot == null || mRecords.isEmpty()) {
            return;
        }
        boolean removed = false;
        final List<Integer> dead = new ArrayList<>();
        for (SpatialWindowRecord r : mRecords.values()) {
            final Task task = wms.mRoot.anyTaskForId(r.taskId,
                    RootWindowContainer.MATCH_ATTACHED_TASK_ONLY);
            if (task == null || !task.isAttached()) {
                dead.add(r.taskId);
            }
        }
        for (Integer id : dead) {
            mRecords.remove(id);
            removed = true;
            Slog.i(TAG, "pruned closed taskId=" + id);
        }
        if (removed) {
            compactSlotsLocked();
            recomputeArcPosesLocked();
        }
    }

    private void recomputeArcPosesLocked() {
        final float radius = Math.max(0.5f, parseFloatProp("debug.prismos.arc.radius", 1.4f));
        final float gap = Math.max(0.0f, parseFloatProp("debug.prismos.arc.gap", 0.12f));
        final float cameraY = parseFloatProp("debug.prismos.camera_y", 2.5f);
        final float arcHeight = parseFloatProp("debug.prismos.arc.height", 0.0f);
        final float winHeight = parseFloatProp("debug.prismos.arc.window_height", 0.72f);
        final float aspect = parseFloatProp("debug.prismos.arc.window_aspect", 1.6f);

        final List<SpatialWindowRecord> ordered = new ArrayList<>(mRecords.values());
        ordered.sort(Comparator.comparingInt(r -> r.slotIndex));
        if (ordered.isEmpty()) {
            return;
        }
        final float gapRad = gap / radius;
        float totalSpan = 0.0f;
        final float[] angWidths = new float[ordered.size()];
        for (int i = 0; i < ordered.size(); i++) {
            final SpatialWindowRecord r = ordered.get(i);
            r.heightMeters = winHeight;
            r.widthMeters = (aspect > 0.2f) ? winHeight * aspect : winHeight;
            angWidths[i] = (float) (2.0 * Math.atan(r.widthMeters / (2.0 * radius)));
            totalSpan += angWidths[i];
        }
        if (ordered.size() > 1) {
            totalSpan += gapRad * (ordered.size() - 1);
        }
        float cursor = -totalSpan * 0.5f;
        for (int i = 0; i < ordered.size(); i++) {
            final SpatialWindowRecord r = ordered.get(i);
            final float angle = cursor + angWidths[i] * 0.5f;
            r.arcAngleRad = angle;
            r.targetX = (float) Math.sin(angle) * radius;
            r.targetY = cameraY + arcHeight;
            r.targetZ = (float) -Math.cos(angle) * radius;
            r.yawDegrees = (float) (-angle * 180.0 / Math.PI);
            cursor += angWidths[i] + gapRad;
        }
    }

    private static float parseFloatProp(String key, float def) {
        try {
            final String val = SystemProperties.get(key, "");
            return val.isEmpty() ? def : Float.parseFloat(val);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    public void dump(PrintWriter pw) {
        synchronized (mLock) {
            pw.println("  SpatialWindowManager (SSOT):");
            for (SpatialWindowRecord r : mRecords.values()) {
                pw.println("    taskId=" + r.taskId + " slot=" + r.slotIndex
                        + " displayId=" + r.displayId
                        + " size=" + r.widthMeters + "x" + r.heightMeters
                        + " yaw=" + r.yawDegrees);
            }
        }
    }
}
