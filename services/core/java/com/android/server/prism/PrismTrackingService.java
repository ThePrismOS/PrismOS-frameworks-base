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

package com.android.server.prism;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.IInputFilter;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.InputFilter;
import android.view.MotionEvent;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Slog;

import com.android.server.SystemService;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * PrismOS unified tracking service for IMU (3DoF) and camera-based (6DoF VIO / hands) tracking.
 *
 * Providers:
 *  - {@link ImuTrackingProvider}: reads TYPE_GAME_ROTATION_VECTOR (fallback TYPE_ROTATION_VECTOR)
 *    for low-latency orientation tracking.
 *  - {@link CameraVioTrackingProvider}: scaffold for Camera2-based 6DoF VIO and optical tracking.
 *
 * Controlled by property: {@code persist.prismos.tracking.mode} ("imu" | "camera" | "fused").
 */
public class PrismTrackingService extends SystemService {
    private static final String TAG = "PrismTrackingService";
    private static final String PROP_TRACKING_MODE = "persist.prismos.tracking.mode";
    private static final String PROP_TRACKING_ENABLED = "persist.prismos.tracking.enabled";

    public static final int MODE_IMU_ONLY = 0;
    public static final int MODE_CAMERA_VIO = 1;
    public static final int MODE_FUSED = 2;

    /** Immutable snapshot of the latest tracked head pose. */
    public static final class HeadPose {
        public final float qx, qy, qz, qw;
        public final float px, py, pz;
        public final long timestampNanos;
        public final int mode;
        public final boolean valid;

        public HeadPose(float qx, float qy, float qz, float qw,
                        float px, float py, float pz,
                        long timestampNanos, int mode, boolean valid) {
            this.qx = qx;
            this.qy = qy;
            this.qz = qz;
            this.qw = qw;
            this.px = px;
            this.py = py;
            this.pz = pz;
            this.timestampNanos = timestampNanos;
            this.mode = mode;
            this.valid = valid;
        }

        public static HeadPose identity() {
            return new HeadPose(0f, 0f, 0f, 1f, 0f, 0f, 0f, 0L, MODE_IMU_ONLY, false);
        }
    }

    /** Pluggable tracking source interface. */
    public interface TrackingProvider {
        String getName();
        boolean start(Handler handler);
        void stop();
        HeadPose getLatestPose();
    }

    private final Object mLock = new Object();
    private final Context mContext;
    private HandlerThread mWorkerThread;
    private Handler mWorkerHandler;
    private ImuTrackingProvider mImuProvider;
    private CameraVioTrackingProvider mCameraProvider;
    private volatile HeadPose mLatestPose = HeadPose.identity();
    private volatile int mMode = MODE_IMU_ONLY;
    private boolean mStarted;

    public PrismTrackingService(Context context) {
        super(context);
        mContext = context;
    }

    private static volatile PrismTrackingService sInstance;

    public static PrismTrackingService getInstance() {
        return sInstance;
    }

    @Override
    public void onStart() {
        sInstance = this;
        Slog.i(TAG, "onStart: PrismTrackingService initializing");
        mImuProvider = new ImuTrackingProvider(mContext, this::onPoseSample);
        mCameraProvider = new CameraVioTrackingProvider(mContext, this::onPoseSample);
    }

    @Override
    public void onBootPhase(int phase) {
        if (phase == PHASE_BOOT_COMPLETED) {
            if (SystemProperties.getBoolean(PROP_TRACKING_ENABLED, true)) {
                startTracking();
            } else {
                Slog.i(TAG, "Tracking disabled by " + PROP_TRACKING_ENABLED);
            }
        }
    }

    public synchronized void startTracking() {
        if (mStarted) {
            return;
        }
        mMode = parseMode(SystemProperties.get(PROP_TRACKING_MODE, "imu"));
        mWorkerThread = new HandlerThread("PrismTrackingWorker");
        mWorkerThread.start();
        mWorkerHandler = new Handler(mWorkerThread.getLooper());

        boolean imuOk = false;
        boolean camOk = false;
        if (mMode == MODE_IMU_ONLY || mMode == MODE_FUSED) {
            imuOk = mImuProvider.start(mWorkerHandler);
        }
        if (mMode == MODE_CAMERA_VIO || mMode == MODE_FUSED) {
            camOk = mCameraProvider.start(mWorkerHandler);
        }
        startTrackerUdpBridge();
        mStarted = true;
        Slog.i(TAG, "Tracking started: mode=" + mMode + " imuOk=" + imuOk + " camOk=" + camOk);
    }

    public synchronized void stopTracking() {
        if (!mStarted) {
            return;
        }
        if (mImuProvider != null) {
            mImuProvider.stop();
        }
        if (mCameraProvider != null) {
            mCameraProvider.stop();
        }
        if (mWorkerThread != null) {
            mWorkerThread.quitSafely();
            mWorkerThread = null;
            mWorkerHandler = null;
        }
        mStarted = false;
        Slog.i(TAG, "Tracking stopped");
    }

    public HeadPose getLatestPose() {
        return mLatestPose;
    }

    public int getMode() {
        return mMode;
    }

    /** Listener receiving consumed touchscreen events as VR Gaze+Tap trigger actions. */
    public interface TouchTriggerListener {
        void onTriggerAction(int motionAction);
    }

    private volatile TouchTriggerListener mTouchTriggerListener;

    public void setTouchTriggerListener(TouchTriggerListener listener) {
        mTouchTriggerListener = listener;
    }

    /**
     * Consumes raw 2D touchscreen MotionEvent actions when spatial VR mode is active
     * and dispatches them strictly as VR Gaze+Tap trigger events (DOWN/MOVE/UP).
     */
    public boolean dispatchTouchTrigger(int motionAction) {
        if (!SystemProperties.getBoolean("debug.prismos.stereo", false)
                || !SystemProperties.getBoolean("debug.prismos.3d", false)
                || !SystemProperties.getBoolean("debug.prismos.gaze_touch", true)) {
            return false;
        }
        final TouchTriggerListener listener = mTouchTriggerListener;
        if (listener != null) {
            listener.onTriggerAction(motionAction);
        }
        return true;
    }

    /**
     * Creates a system InputFilter owned by PrismTrackingService that absorbs raw 2D
     * touchscreen events while VR mode is active and routes them strictly as Gaze+Tap triggers.
     */
    public IInputFilter createGazeTouchFilter(Looper looper) {
        return new InputFilter(looper) {
            @Override
            public void onInputEvent(InputEvent event, int policyFlags) {
                if (event instanceof MotionEvent
                        && event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)
                        && (policyFlags & 0x01000000 /* FLAG_INJECTED */) == 0) {
                    final MotionEvent me = (MotionEvent) event;
                    final int action = me.getActionMasked();
                    if (action == MotionEvent.ACTION_DOWN
                            || action == MotionEvent.ACTION_MOVE
                            || action == MotionEvent.ACTION_UP
                            || action == MotionEvent.ACTION_CANCEL) {
                        if (dispatchTouchTrigger(action)) {
                            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP) {
                                Slog.i(TAG, "Gaze+Tap absorbed raw 2D touch action=" + action
                                        + " raw=(" + me.getX() + "," + me.getY() + ") -> VR trigger");
                            }
                            return; // Consumed by VR Gaze+Tap trigger; blocked from 2D windows
                        }
                    }
                }
                super.onInputEvent(event, policyFlags);
            }
        };
    }

    private volatile DatagramSocket mBridgeSocket;
    private Thread mBridgeThread;

    /**
     * Unified Spatial Tracker IPC Hub (UDP 127.0.0.1:54241):
     *  1) Relays 48-byte packets from PrismTrackingForegroundService to SurfaceFlinger
     *     (@prism_tracker) from system_server context (clean SELinux, zero untrusted_app denials).
     *  2) Pulses @prism_tracker_wake whenever hand is active or 6-DoF moves > 0.5mm so
     *     SurfaceFlinger repaints at 60Hz even when headset is stationary on a stand.
     *  3) Drives 3D Pinch ACTION_DOWN / ACTION_MOVE / ACTION_UP with automatic release on hand loss.
     */
    private void startTrackerUdpBridge() {
        if (mBridgeThread != null) {
            return;
        }
        mBridgeThread = new Thread(() -> {
            final byte[] raw = new byte[48];
            final byte[] wakeByte = new byte[]{1};
            final ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            LocalSocket sfSock = null;
            LocalSocket wakeSock = null;
            long lastSfRetryMs = 0L;
            boolean pinchDownActive = false;
            boolean prevHandVisible = false;
            long lastMoveDispatchMs = 0L;
            float lastWakeX = 0f, lastWakeY = 0f, lastWakeZ = 0f;

            try (DatagramSocket sock = new DatagramSocket(54241,
                    InetAddress.getByName("127.0.0.1"))) {
                sock.setSoTimeout(350);
                mBridgeSocket = sock;
                Slog.i(TAG, "PrismTrackingService unified XR IPC hub listening on 127.0.0.1:54241");
                final DatagramPacket pkt = new DatagramPacket(raw, raw.length);
                while (!Thread.currentThread().isInterrupted()) {
                    try {
                        sock.receive(pkt);
                    } catch (java.net.SocketTimeoutException ste) {
                        if (pinchDownActive) {
                            pinchDownActive = false;
                            Slog.i(TAG, "Hand timeout (350ms) -> auto PINCH UP");
                            dispatchTouchTrigger(MotionEvent.ACTION_UP);
                        }
                        if (prevHandVisible && wakeSock != null) {
                            prevHandVisible = false;
                            try { wakeSock.getOutputStream().write(wakeByte, 0, 1); } catch (Throwable ignored) {}
                        }
                        continue;
                    }
                    if (pkt.getLength() != 48) continue;
                    bb.rewind();
                    final int magic = bb.getInt();
                    if (magic != 0x5052534D) continue;
                    final float px = bb.getFloat();
                    final float py = bb.getFloat();
                    final float pz = bb.getFloat();
                    bb.position(40);
                    final int handDetected = bb.get() & 0xFF;
                    final int pinched = bb.get() & 0xFF;
                    final int pinchEvent = bb.get() & 0xFF;

                    final long nowMs = SystemClock.uptimeMillis();
                    if ((sfSock == null || wakeSock == null) && (nowMs - lastSfRetryMs > 1000L)) {
                        lastSfRetryMs = nowMs;
                        if (sfSock == null) {
                            try {
                                LocalSocket s = new LocalSocket(LocalSocket.SOCKET_DGRAM);
                                s.connect(new LocalSocketAddress("prism_tracker",
                                        LocalSocketAddress.Namespace.ABSTRACT));
                                sfSock = s;
                            } catch (Throwable ignored) {
                                sfSock = null;
                            }
                        }
                        if (wakeSock == null) {
                            try {
                                LocalSocket w = new LocalSocket(LocalSocket.SOCKET_DGRAM);
                                w.connect(new LocalSocketAddress("prism_tracker_wake",
                                        LocalSocketAddress.Namespace.ABSTRACT));
                                wakeSock = w;
                            } catch (Throwable ignored) {
                                wakeSock = null;
                            }
                        }
                    }

                    if (sfSock != null) {
                        try {
                            sfSock.getOutputStream().write(raw, 0, 48);
                        } catch (Throwable t) {
                            try { sfSock.close(); } catch (Throwable ignored) {}
                            sfSock = null;
                        }
                    }

                    final float dPos = Math.abs(px - lastWakeX) + Math.abs(py - lastWakeY) + Math.abs(pz - lastWakeZ);
                    if (handDetected == 1 || prevHandVisible || dPos > 0.0005f) {
                        lastWakeX = px;
                        lastWakeY = py;
                        lastWakeZ = pz;
                        prevHandVisible = (handDetected == 1);
                        if (wakeSock != null) {
                            try {
                                wakeSock.getOutputStream().write(wakeByte, 0, 1);
                            } catch (Throwable t) {
                                try { wakeSock.close(); } catch (Throwable ignored) {}
                                wakeSock = null;
                            }
                        }
                    }

                    if (pinchEvent == 1) {
                        pinchDownActive = true;
                        lastMoveDispatchMs = nowMs;
                        Slog.i(TAG, "Hand PINCH DOWN -> 3D trigger");
                        dispatchTouchTrigger(MotionEvent.ACTION_DOWN);
                    } else if (pinchEvent == 2 || (handDetected == 0 && pinchDownActive)) {
                        pinchDownActive = false;
                        Slog.i(TAG, "Hand PINCH UP -> 3D trigger");
                        dispatchTouchTrigger(MotionEvent.ACTION_UP);
                    } else if (handDetected == 1 && pinched == 1 && pinchDownActive
                            && (nowMs - lastMoveDispatchMs >= 16L)) {
                        lastMoveDispatchMs = nowMs;
                        dispatchTouchTrigger(MotionEvent.ACTION_MOVE);
                    }
                }
            } catch (Throwable t) {
                Slog.w(TAG, "UDP pinch bridge stopped: " + t.getMessage());
            } finally {
                if (sfSock != null) { try { sfSock.close(); } catch (Throwable ignored) {} }
                if (wakeSock != null) { try { wakeSock.close(); } catch (Throwable ignored) {} }
                mBridgeSocket = null;
            }
        }, "PrismTrackingUdpBridge");
        mBridgeThread.setDaemon(true);
        mBridgeThread.start();
    }

    private void onPoseSample(HeadPose pose) {
        synchronized (mLock) {
            if (mMode == MODE_FUSED) {
                // Prefer camera 6DoF pose when valid; fall back to IMU 3DoF orientation.
                if (pose.mode == MODE_CAMERA_VIO && pose.valid) {
                    mLatestPose = pose;
                } else if (mLatestPose.mode != MODE_CAMERA_VIO || !mLatestPose.valid) {
                    mLatestPose = pose;
                }
            } else {
                mLatestPose = pose;
            }
        }
    }

    private static int parseMode(String value) {
        if ("camera".equalsIgnoreCase(value)) return MODE_CAMERA_VIO;
        if ("fused".equalsIgnoreCase(value)) return MODE_FUSED;
        return MODE_IMU_ONLY;
    }

    private interface PoseCallback {
        void onPose(HeadPose pose);
    }

    /** Hardware IMU provider using Game Rotation Vector (fallback: Rotation Vector). */
    private static final class ImuTrackingProvider implements TrackingProvider, SensorEventListener {
        private final Context mContext;
        private final PoseCallback mCallback;
        private SensorManager mSensorManager;
        private Sensor mRotationSensor;
        private volatile HeadPose mPose = HeadPose.identity();

        ImuTrackingProvider(Context context, PoseCallback callback) {
            mContext = context;
            mCallback = callback;
        }

        @Override
        public String getName() {
            return "imu";
        }

        @Override
        public boolean start(Handler handler) {
            mSensorManager = mContext.getSystemService(SensorManager.class);
            if (mSensorManager == null) {
                Slog.w(TAG, "SensorManager unavailable");
                return false;
            }
            mRotationSensor = mSensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
            if (mRotationSensor == null) {
                mRotationSensor = mSensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
            }
            if (mRotationSensor == null) {
                Slog.w(TAG, "No rotation vector sensor available");
                return false;
            }
            boolean ok = mSensorManager.registerListener(
                    this, mRotationSensor, SensorManager.SENSOR_DELAY_GAME, handler);
            Slog.i(TAG, "IMU provider registered sensor=" + mRotationSensor.getName() + " ok=" + ok);
            return ok;
        }

        @Override
        public void stop() {
            if (mSensorManager != null) {
                mSensorManager.unregisterListener(this);
            }
        }

        @Override
        public HeadPose getLatestPose() {
            return mPose;
        }

        @Override
        public void onSensorChanged(SensorEvent event) {
            if (event == null || event.values == null || event.values.length < 3) {
                return;
            }
            float qx = event.values[0];
            float qy = event.values[1];
            float qz = event.values[2];
            float qw;
            if (event.values.length >= 4) {
                qw = event.values[3];
            } else {
                float t = 1.0f - (qx * qx + qy * qy + qz * qz);
                qw = (t > 0f) ? (float) Math.sqrt(t) : 0f;
            }
            HeadPose pose = new HeadPose(
                    qx, qy, qz, qw,
                    0f, 0f, 0f,
                    event.timestamp > 0 ? event.timestamp : SystemClock.elapsedRealtimeNanos(),
                    MODE_IMU_ONLY,
                    true);
            mPose = pose;
            mCallback.onPose(pose);
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {
            // No-op for now.
        }
    }

    /** Camera2-based 6DoF VIO and optical tracking provider scaffold. */
    private static final class CameraVioTrackingProvider implements TrackingProvider {
        private final Context mContext;
        private final PoseCallback mCallback;
        private volatile HeadPose mPose = HeadPose.identity();

        CameraVioTrackingProvider(Context context, PoseCallback callback) {
            mContext = context;
            mCallback = callback;
        }

        @Override
        public String getName() {
            return "camera_vio";
        }

        @Override
        public boolean start(Handler handler) {
            CameraManager cm = mContext.getSystemService(CameraManager.class);
            if (cm == null) {
                Slog.w(TAG, "CameraManager unavailable");
                return false;
            }
            try {
                String[] ids = cm.getCameraIdList();
                Slog.i(TAG, "CameraVio provider detected " + ids.length + " camera(s) (VIO pipeline pending)");
                // TODO: open tracking camera stream, extract grayscale frames, run VIO/SLAM estimator,
                // and emit HeadPose with MODE_CAMERA_VIO via mCallback.onPose(...).
                return ids.length > 0;
            } catch (CameraAccessException e) {
                Slog.w(TAG, "CameraVio access failed", e);
                return false;
            }
        }

        @Override
        public void stop() {
            // TODO: close CameraDevice / ImageReader and release VIO estimator.
        }

        @Override
        public HeadPose getLatestPose() {
            return mPose;
        }
    }
}
