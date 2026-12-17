package com.farzad.simplewebcam;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.YuvImage;
import android.hardware.Camera;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Surface;
import android.view.SurfaceHolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.BindException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/**
 * Owns the camera, its worker thread, and the HTTP server. It runs as a foreground service while
 * streaming, so closing the Activity or turning the screen off does not stop the webcam.
 */
public final class WebcamService extends Service implements Camera.PreviewCallback {

    static final String ACTION_START = "com.farzad.simplewebcam.action.START";
    static final String ACTION_STOP = "com.farzad.simplewebcam.action.STOP";

    static final int STATE_STOPPED = 0;
    static final int STATE_STARTING = 1;
    static final int STATE_STREAMING = 2;

    interface Listener {
        void onWebcamStateChanged();
    }

    final class LocalBinder extends Binder {
        WebcamService getService() {
            return WebcamService.this;
        }
    }

    private static final String CHANNEL_ID = "webcam_streaming";
    private static final int NOTIFICATION_ID = 1;
    private static final int PORT = 8080;

    private static final int MAX_PREVIEW_WIDTH = 480;
    private static final int MAX_PREVIEW_HEIGHT = 360;
    private static final int JPEG_QUALITY = 65;
    private static final long FRAME_INTERVAL_MS = 100L;

    private final LocalBinder binder = new LocalBinder();
    private final HeadlessPreview headlessPreview = new HeadlessPreview();

    private Handler mainHandler;
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private Listener listener;

    // Main-thread state.
    private FrameServer server;
    private int state = STATE_STOPPED;
    private int sessionId;
    private String statusMessage;
    private String currentBatteryText;
    private boolean batteryReceiverRegistered;
    private boolean inForeground;
    private int outputWidth;
    private int outputHeight;
    private PowerManager.WakeLock wakeLock;

    // The Activity updates this from the main thread; the camera worker reads it when switching
    // preview targets.
    private volatile SurfaceHolder previewHolder;

    // Camera-thread state.
    private Camera camera;
    private FrameServer cameraServer;
    private SurfaceHolder activePreviewHolder;
    private byte[] rotatedBuffer;
    private int previewBufferBytes;
    private int previewWidth;
    private int previewHeight;
    private int frameRotation;
    private long lastFrameTime;

    private final Runnable stopCameraRunnable = new Runnable() {
        @Override
        public void run() {
            releaseCameraOnWorker();
        }
    };

    private final Runnable syncPreviewRunnable = new Runnable() {
        @Override
        public void run() {
            switchPreviewTargetOnWorker();
        }
    };

    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            applyBatteryStatus(intent);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        mainHandler = new Handler(Looper.getMainLooper());
        statusMessage = getString(R.string.status_stopped);
        currentBatteryText = getString(R.string.battery_loading);

        cameraThread = new HandlerThread("simple-webcam-camera");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());

        createNotificationChannel();
        registerBatteryReceiver();

        PowerManager powerManager = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SimpleWebcam:streaming");
        wakeLock.setReferenceCounted(false);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_START.equals(action)) {
            startStreaming();
        } else if (ACTION_STOP.equals(action)) {
            stopStreaming();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        sessionId++;
        state = STATE_STOPPED;
        FrameServer activeServer = server;
        server = null;
        if (activeServer != null) {
            activeServer.stop();
        }
        if (cameraHandler != null) {
            cameraHandler.post(stopCameraRunnable);
        }
        if (mainHandler != null) {
            mainHandler.removeCallbacksAndMessages(null);
        }
        if (cameraThread != null) {
            cameraThread.quitSafely();
        }
        unregisterBatteryReceiver();
        releaseWakeLock();
        stopForegroundCompat();
        headlessPreview.release();
        listener = null;
        super.onDestroy();
    }

    void setListener(Listener listener) {
        this.listener = listener;
    }

    int getState() {
        return state;
    }

    String getStatusMessage() {
        return statusMessage;
    }

    String getBatteryText() {
        return currentBatteryText;
    }

    int getOutputWidth() {
        return outputWidth;
    }

    int getOutputHeight() {
        return outputHeight;
    }

    void attachPreview(SurfaceHolder holder) {
        if (holder == null) {
            return;
        }
        previewHolder = holder;
        cameraHandler.post(syncPreviewRunnable);
    }

    void detachPreview(SurfaceHolder holder) {
        if (previewHolder == holder) {
            previewHolder = null;
        }
        cameraHandler.post(syncPreviewRunnable);
    }

    private void notifyListener() {
        if (listener != null) {
            listener.onWebcamStateChanged();
        }
    }

    @SuppressLint("WakelockTimeout")
    private void startStreaming() {
        if (state != STATE_STOPPED) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            statusMessage = getString(R.string.status_permission_denied);
            notifyListener();
            return;
        }

        FrameServer newServer = new FrameServer(PORT);
        newServer.setBatteryStatus(currentBatteryText);

        final int session = ++sessionId;
        server = newServer;
        state = STATE_STARTING;
        statusMessage = getString(R.string.status_starting);
        startForegroundNow();
        if (wakeLock != null && !wakeLock.isHeld()) {
            wakeLock.acquire();
        }
        notifyListener();

        int cameraId = findRearCameraId();
        if (cameraId < 0) {
            onCameraStartFailed(session, getString(R.string.status_no_rear_camera));
            return;
        }

        final int selectedCamera = cameraId;
        final int displayDegrees = displayDegrees(getDisplayRotation());
        cameraHandler.post(new Runnable() {
            @Override
            public void run() {
                startCameraOnWorker(session, selectedCamera, displayDegrees, newServer);
            }
        });
    }

    @SuppressWarnings("deprecation")
    private int getDisplayRotation() {
        android.view.Display display = ((android.view.WindowManager) getSystemService(WINDOW_SERVICE))
                .getDefaultDisplay();
        return display.getRotation();
    }

    private void stopStreaming() {
        sessionId++;
        state = STATE_STOPPED;
        statusMessage = getString(R.string.status_stopped);

        FrameServer activeServer = server;
        server = null;
        if (activeServer != null) {
            activeServer.stop();
        }
        if (cameraHandler != null) {
            cameraHandler.post(stopCameraRunnable);
        }

        releaseWakeLock();
        stopForegroundCompat();
        notifyListener();
        stopSelf();
    }

    private void startCameraOnWorker(int session, int cameraId, int displayDegrees,
            FrameServer newServer) {
        releaseCameraOnWorker();

        // Binding a socket on the main thread throws NetworkOnMainThreadException, so the server
        // is started here on the camera worker.
        try {
            newServer.start();
        } catch (BindException e) {
            postCameraStartFailed(session, getString(R.string.status_port_in_use, PORT));
            return;
        } catch (IOException e) {
            postCameraStartFailed(session, getString(R.string.status_server_error, describe(e)));
            return;
        }

        cameraServer = newServer;
        try {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(cameraId, info);

            camera = Camera.open(cameraId);
            Camera activeCamera = camera;
            Camera.Parameters parameters = activeCamera.getParameters();
            Camera.Size size = choosePreviewSize(parameters.getSupportedPreviewSizes());
            if (size == null) {
                throw new IllegalStateException("No usable preview size");
            }
            parameters.setPreviewFormat(ImageFormat.NV21);
            parameters.setPreviewSize(size.width, size.height);
            activeCamera.setParameters(parameters);

            int rotation = ((info.orientation - displayDegrees) % 360 + 360) % 360;
            activeCamera.setDisplayOrientation(rotation);

            int frameBytes = size.width * size.height
                    * ImageFormat.getBitsPerPixel(ImageFormat.NV21) / 8;
            if (frameBytes <= 0) {
                throw new IllegalStateException("Invalid preview size");
            }

            previewWidth = size.width;
            previewHeight = size.height;
            previewBufferBytes = frameBytes;
            frameRotation = rotation;
            rotatedBuffer = rotation == 0 ? null : new byte[frameBytes];
            lastFrameTime = 0L;

            if (!attachPreviewTargetOnWorker(activeCamera)) {
                throw new IllegalStateException("No preview surface available");
            }
            startPreviewOnWorker(activeCamera);

            boolean swapped = rotation == 90 || rotation == 270;
            int width = swapped ? size.height : size.width;
            int height = swapped ? size.width : size.height;
            postCameraStarted(session, width, height);
        } catch (Exception e) {
            releaseCameraOnWorker();
            postCameraStartFailed(session,
                    getString(R.string.status_camera_error_detail, describe(e)));
        }
    }

    /**
     * Points the camera at the Activity preview when one is attached, otherwise at the headless
     * EGL consumer so streaming keeps working while the app is in the background.
     */
    private boolean attachPreviewTargetOnWorker(Camera activeCamera) {
        SurfaceHolder holder = previewHolder;
        if (holder != null) {
            try {
                activeCamera.setPreviewDisplay(holder);
                activePreviewHolder = holder;
                return true;
            } catch (Exception ignored) {
                // The surface may be going away; fall back to the headless preview.
            }
        }

        SurfaceTexture dummy = headlessPreview.getTexture();
        if (dummy != null) {
            try {
                activeCamera.setPreviewTexture(dummy);
                activePreviewHolder = null;
                return true;
            } catch (Exception ignored) {
                // No usable preview target.
            }
        }
        return false;
    }

    private void startPreviewOnWorker(Camera activeCamera) {
        activeCamera.addCallbackBuffer(new byte[previewBufferBytes]);
        activeCamera.setPreviewCallbackWithBuffer(this);
        activeCamera.startPreview();
        lastFrameTime = 0L;
    }

    private void switchPreviewTargetOnWorker() {
        Camera activeCamera = camera;
        if (activeCamera == null) {
            return;
        }
        SurfaceHolder target = previewHolder;
        if (target == activePreviewHolder) {
            return;
        }

        try {
            activeCamera.setPreviewCallbackWithBuffer(null);
            try {
                activeCamera.stopPreview();
            } catch (RuntimeException ignored) {
                // The preview may already be stopped.
            }
            if (!attachPreviewTargetOnWorker(activeCamera)) {
                throw new IllegalStateException("No preview surface available");
            }
            startPreviewOnWorker(activeCamera);
        } catch (Exception e) {
            // A surface can disappear while it is being attached. Retry once with the latest
            // target (or the headless fallback) instead of losing the stream.
            try {
                activeCamera.setPreviewCallbackWithBuffer(null);
                try {
                    activeCamera.stopPreview();
                } catch (RuntimeException ignored) {
                    // The preview may already be stopped.
                }
                if (attachPreviewTargetOnWorker(activeCamera)) {
                    startPreviewOnWorker(activeCamera);
                }
            } catch (Exception ignored) {
                // Leave the next attach/detach request to recover the preview.
            }
        }
    }

    private void releaseCameraOnWorker() {
        Camera activeCamera = camera;
        FrameServer activeServer = cameraServer;
        camera = null;
        cameraServer = null;
        activePreviewHolder = null;
        rotatedBuffer = null;
        lastFrameTime = 0L;

        if (activeCamera != null) {
            try {
                activeCamera.setPreviewCallbackWithBuffer(null);
            } catch (RuntimeException ignored) {
                // The camera may already be in a failed state.
            }
            try {
                activeCamera.stopPreview();
            } catch (RuntimeException ignored) {
                // The camera may already be in a failed state.
            }
            try {
                activeCamera.release();
            } catch (RuntimeException ignored) {
                // Nothing more can be done for a broken camera.
            }
        }
        if (activeServer != null) {
            // Usually the main thread already stopped the server. This also covers a stop request
            // that raced ahead of the worker's server.start() call.
            activeServer.stop();
        }
    }

    private void postCameraStarted(final int session, final int width, final int height) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (session != sessionId || state != STATE_STARTING) {
                    return;
                }
                state = STATE_STREAMING;
                outputWidth = width;
                outputHeight = height;
                statusMessage = buildStreamingStatus();
                updateNotification();
                notifyListener();
            }
        });
    }

    private void postCameraStartFailed(final int session, final String message) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                onCameraStartFailed(session, message);
            }
        });
    }

    private void onCameraStartFailed(int session, String message) {
        if (session != sessionId || state != STATE_STARTING) {
            return;
        }
        FrameServer failedServer = server;
        server = null;
        if (failedServer != null) {
            failedServer.stop();
        }
        state = STATE_STOPPED;
        statusMessage = message == null || message.isEmpty()
                ? getString(R.string.status_camera_error)
                : message;
        releaseWakeLock();
        stopForegroundCompat();
        notifyListener();
        stopSelf();
    }

    /**
     * Called by Camera1 on the camera worker thread. Returns exactly one JPEG at a time to the
     * server.
     */
    @Override
    public void onPreviewFrame(byte[] data, Camera cam) {
        try {
            FrameServer target = cameraServer;
            long now = SystemClock.elapsedRealtime();
            if (target != null && data != null && target.hasClients()
                    && now - lastFrameTime >= FRAME_INTERVAL_MS) {
                lastFrameTime = now;
                byte[] jpeg = encodeFrame(data);
                if (jpeg != null) {
                    target.publishFrame(jpeg);
                }
            }
        } catch (RuntimeException ignored) {
            // Drop only this frame; the camera thread remains available for the next one.
        } finally {
            if (data != null) {
                try {
                    cam.addCallbackBuffer(data);
                } catch (RuntimeException ignored) {
                    // The camera is shutting down.
                }
            }
        }
    }

    private byte[] encodeFrame(byte[] data) {
        int width = previewWidth;
        int height = previewHeight;
        if (width <= 0 || height <= 0) {
            return null;
        }
        int frameBytes = width * height * 3 / 2;
        if (data.length < frameBytes) {
            return null;
        }

        byte[] input = data;
        int widthOut = width;
        int heightOut = height;
        if (frameRotation != 0) {
            byte[] buffer = rotatedBuffer;
            if (buffer == null || buffer.length < frameBytes) {
                buffer = new byte[frameBytes];
                rotatedBuffer = buffer;
            }
            Nv21Rotator.rotateInto(data, buffer, width, height, frameRotation);
            input = buffer;
            if (frameRotation == 90 || frameRotation == 270) {
                widthOut = height;
                heightOut = width;
            }
        }

        YuvImage image = new YuvImage(input, ImageFormat.NV21, widthOut, heightOut, null);
        ByteArrayOutputStream output = new ByteArrayOutputStream(32 * 1024);
        if (!image.compressToJpeg(new Rect(0, 0, widthOut, heightOut), JPEG_QUALITY, output)) {
            return null;
        }
        return output.toByteArray();
    }

    private String buildStreamingStatus() {
        List<String> addresses = findLocalIpv4Addresses();
        if (addresses.isEmpty()) {
            return getString(R.string.status_streaming_no_wifi);
        }
        StringBuilder urls = new StringBuilder();
        for (int i = 0; i < addresses.size(); i++) {
            if (i > 0) {
                urls.append('\n');
            }
            urls.append("http://").append(addresses.get(i)).append(':').append(PORT).append('/');
        }
        return getString(R.string.status_streaming, urls.toString());
    }

    private static List<String> findLocalIpv4Addresses() {
        List<String> addresses = new ArrayList<String>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces == null) {
                return addresses;
            }
            while (interfaces.hasMoreElements()) {
                NetworkInterface networkInterface = interfaces.nextElement();
                if (!networkInterface.isUp() || networkInterface.isLoopback()
                        || networkInterface.isPointToPoint()) {
                    continue;
                }
                Enumeration<InetAddress> inetAddresses = networkInterface.getInetAddresses();
                while (inetAddresses.hasMoreElements()) {
                    InetAddress address = inetAddresses.nextElement();
                    if (address instanceof Inet4Address && !address.isLoopbackAddress()
                            && !address.isLinkLocalAddress()) {
                        String host = address.getHostAddress();
                        if (!addresses.contains(host)) {
                            addresses.add(host);
                        }
                    }
                }
            }
        } catch (SocketException ignored) {
            // Leave the list empty; the UI explains that no Wi-Fi address was found.
        }
        return addresses;
    }

    private static int findRearCameraId() {
        int cameraCount = Camera.getNumberOfCameras();
        for (int i = 0; i < cameraCount; i++) {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(i, info);
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) {
                return i;
            }
        }
        return -1;
    }

    static Camera.Size choosePreviewSize(List<Camera.Size> sizes) {
        if (sizes == null) {
            return null;
        }
        Camera.Size bestFitting = null;
        long bestFittingArea = -1L;
        Camera.Size smallest = null;
        long smallestArea = Long.MAX_VALUE;

        for (int i = 0; i < sizes.size(); i++) {
            Camera.Size size = sizes.get(i);
            if (size == null || size.width <= 0 || size.height <= 0) {
                continue;
            }
            if ((size.width & 1) != 0 || (size.height & 1) != 0) {
                continue;
            }
            long area = (long) size.width * (long) size.height;
            if (size.width <= MAX_PREVIEW_WIDTH && size.height <= MAX_PREVIEW_HEIGHT
                    && area > bestFittingArea) {
                bestFitting = size;
                bestFittingArea = area;
            }
            if (area < smallestArea) {
                smallest = size;
                smallestArea = area;
            }
        }
        return bestFitting != null ? bestFitting : smallest;
    }

    private static int displayDegrees(int rotation) {
        switch (rotation) {
            case Surface.ROTATION_90:
                return 90;
            case Surface.ROTATION_180:
                return 180;
            case Surface.ROTATION_270:
                return 270;
            default:
                return 0;
        }
    }

    private static String describe(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isEmpty() ? error.getClass().getSimpleName() : message;
    }

    private void applyBatteryStatus(Intent intent) {
        currentBatteryText = BatteryStatus.describe(this, intent);
        if (server != null) {
            server.setBatteryStatus(currentBatteryText);
        }
        if (inForeground) {
            updateNotification();
        }
        notifyListener();
    }

    private void registerBatteryReceiver() {
        if (batteryReceiverRegistered) {
            return;
        }
        IntentFilter filter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        Intent sticky;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            sticky = registerReceiver(batteryReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            sticky = registerReceiver(batteryReceiver, filter);
        }
        batteryReceiverRegistered = true;
        if (sticky != null) {
            currentBatteryText = BatteryStatus.describe(this, sticky);
        }
    }

    private void unregisterBatteryReceiver() {
        if (batteryReceiverRegistered) {
            unregisterReceiver(batteryReceiver);
            batteryReceiverRegistered = false;
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    getString(R.string.notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification() {
        Intent openIntent = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, openIntent, pendingFlags);

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }
        int textId = state == STATE_STARTING
                ? R.string.notification_starting
                : R.string.notification_streaming;
        builder.setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(textId, currentBatteryText))
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true);
        return builder.build();
    }

    private void startForegroundNow() {
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
        inForeground = true;
    }

    private void updateNotification() {
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        manager.notify(NOTIFICATION_ID, buildNotification());
    }

    @SuppressWarnings("deprecation")
    private void stopForegroundCompat() {
        if (!inForeground) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
        inForeground = false;
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
    }
}
