package com.farzad.simplewebcam;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.Camera;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.TextView;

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
 * The whole app: previews the rear camera, turns preview frames into JPEGs, and hands them to
 * {@link FrameServer} for browsers on the local network.
 */
public final class MainActivity extends Activity implements SurfaceHolder.Callback, Camera.PreviewCallback {

    private static final int PORT = 8080;
    private static final int REQUEST_CAMERA_PERMISSION = 1;

    // Small enough to encode quickly on old phones and fit through weak Wi-Fi. Prefer a supported
    // size that fits inside these bounds; if the camera has none, fall back to its smallest size.
    // A 480x360 ceiling selects 352x288 on the SM-G530H instead of the much heavier 640x480.
    private static final int MAX_PREVIEW_WIDTH = 480;
    private static final int MAX_PREVIEW_HEIGHT = 360;
    private static final int JPEG_QUALITY = 65;
    private static final long FRAME_INTERVAL_MS = 100L; // At most 10 encoded frames per second.

    private static final int STATE_STOPPED = 0;
    private static final int STATE_STARTING = 1;
    private static final int STATE_STREAMING = 2;

    private PreviewLayout previewContainer;
    private TextView statusView;
    private TextView batteryView;
    private Button toggleButton;
    private boolean batteryReceiverRegistered;

    private Handler mainHandler;
    private HandlerThread cameraThread;
    private Handler cameraHandler;

    // Main-thread state.
    private boolean surfaceReady;
    private SurfaceHolder previewHolder;
    private int state = STATE_STOPPED;
    private int sessionId;
    private FrameServer server;

    // Camera-thread state. Camera.open() happens on cameraThread, so preview callbacks and all
    // frame encoding stay off the UI thread.
    private Camera camera;
    private FrameServer cameraServer;
    private byte[] rotatedBuffer;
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

    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            updateBatteryStatus(intent);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        previewContainer = (PreviewLayout) findViewById(R.id.preview_container);
        SurfaceView previewView = (SurfaceView) findViewById(R.id.preview);
        statusView = (TextView) findViewById(R.id.status);
        batteryView = (TextView) findViewById(R.id.battery);
        toggleButton = (Button) findViewById(R.id.toggle);

        previewView.getHolder().addCallback(this);
        toggleButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                onToggleClicked();
            }
        });

        mainHandler = new Handler(Looper.getMainLooper());
        cameraThread = new HandlerThread("simple-webcam-camera");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
    }

    @Override
    protected void onStart() {
        super.onStart();
        registerBatteryReceiver();
    }

    @Override
    protected void onStop() {
        unregisterBatteryReceiver();
        if (state != STATE_STOPPED) {
            stopStreaming(R.string.status_stopping);
        }
        super.onStop();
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
            updateBatteryStatus(sticky);
        }
    }

    private void unregisterBatteryReceiver() {
        if (batteryReceiverRegistered) {
            unregisterReceiver(batteryReceiver);
            batteryReceiverRegistered = false;
        }
    }

    private void updateBatteryStatus(Intent intent) {
        int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        String power = describePowerStatus(status, plugged);

        if (level < 0 || scale <= 0) {
            batteryView.setText(getString(R.string.battery_status_unknown, power));
        } else {
            int percent = Math.max(0, Math.min(100, (level * 100 + scale / 2) / scale));
            batteryView.setText(getString(R.string.battery_status, percent, power));
        }
    }

    private String describePowerStatus(int status, int plugged) {
        String source = powerSource(plugged);
        if (status == BatteryManager.BATTERY_STATUS_CHARGING) {
            return source == null
                    ? getString(R.string.power_charging)
                    : getString(R.string.power_charging_source, source);
        }
        if (status == BatteryManager.BATTERY_STATUS_FULL) {
            return source == null
                    ? getString(R.string.power_full)
                    : getString(R.string.power_full_source, source);
        }
        if (plugged != 0) {
            return getString(R.string.power_plugged_not_charging);
        }
        return getString(R.string.power_on_battery);
    }

    private String powerSource(int plugged) {
        switch (plugged) {
            case BatteryManager.BATTERY_PLUGGED_AC:
                return getString(R.string.power_source_ac);
            case BatteryManager.BATTERY_PLUGGED_USB:
                return getString(R.string.power_source_usb);
            case BatteryManager.BATTERY_PLUGGED_WIRELESS:
                return getString(R.string.power_source_wireless);
            default:
                return plugged != 0 ? getString(R.string.power_source_other) : null;
        }
    }

    @Override
    protected void onDestroy() {
        if (state != STATE_STOPPED) {
            stopStreaming(R.string.status_stopping);
        }
        if (mainHandler != null) {
            mainHandler.removeCallbacksAndMessages(null);
        }
        if (cameraThread != null) {
            // All camera work is posted without delay, so quitSafely() finishes pending start/stop
            // work before the looper exits.
            cameraThread.quitSafely();
        }
        super.onDestroy();
    }

    private void onToggleClicked() {
        if (state == STATE_STOPPED) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                    && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                statusView.setText(R.string.status_permission_request);
                requestPermissions(new String[] { Manifest.permission.CAMERA }, REQUEST_CAMERA_PERMISSION);
                return;
            }
            startStreaming();
        } else if (state == STATE_STREAMING) {
            stopStreaming(R.string.status_stopped);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_CAMERA_PERMISSION) {
            return;
        }
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startStreaming();
        } else {
            toggleButton.setEnabled(true);
            toggleButton.setText(R.string.start);
            statusView.setText(R.string.status_permission_denied);
        }
    }

    private void startStreaming() {
        if (state != STATE_STOPPED) {
            return;
        }
        if (!surfaceReady || previewHolder == null) {
            statusView.setText(R.string.status_preview_not_ready);
            return;
        }

        int cameraId = findRearCameraId();
        if (cameraId < 0) {
            statusView.setText(R.string.status_no_rear_camera);
            return;
        }

        int displayDegrees = displayDegrees(getWindowManager().getDefaultDisplay().getRotation());
        final FrameServer newServer = new FrameServer(PORT);

        final int session = ++sessionId;
        final int selectedCamera = cameraId;
        final int selectedDisplayDegrees = displayDegrees;
        final SurfaceHolder holder = previewHolder;
        final FrameServer startedServer = newServer;

        server = newServer;
        state = STATE_STARTING;
        toggleButton.setEnabled(false);
        toggleButton.setText(R.string.starting);
        statusView.setText(R.string.status_starting);

        cameraHandler.post(new Runnable() {
            @Override
            public void run() {
                startCameraOnWorker(session, selectedCamera, selectedDisplayDegrees, holder, startedServer);
            }
        });
    }

    private void stopStreaming(int messageResId) {
        sessionId++;
        state = STATE_STOPPED;

        FrameServer activeServer = server;
        server = null;
        if (activeServer != null) {
            activeServer.stop();
        }
        cameraHandler.post(stopCameraRunnable);

        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        toggleButton.setEnabled(true);
        toggleButton.setText(R.string.start);
        statusView.setText(messageResId);
    }

    private void startCameraOnWorker(int session, int cameraId, int displayDegrees,
            SurfaceHolder holder, FrameServer newServer) {
        releaseCameraOnWorker();

        // Binding a ServerSocket on the main thread throws NetworkOnMainThreadException, so the
        // server is started here on the camera worker. This also keeps startup off the UI thread.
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
            if (holder == null) {
                throw new IllegalStateException("Preview surface is not available");
            }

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
            activeCamera.setPreviewDisplay(holder);

            int frameBytes = size.width * size.height * ImageFormat.getBitsPerPixel(ImageFormat.NV21) / 8;
            if (frameBytes <= 0) {
                throw new IllegalStateException("Invalid preview size");
            }

            previewWidth = size.width;
            previewHeight = size.height;
            frameRotation = rotation;
            rotatedBuffer = rotation == 0 ? null : new byte[frameBytes];
            lastFrameTime = 0L;

            activeCamera.addCallbackBuffer(new byte[frameBytes]);
            activeCamera.setPreviewCallbackWithBuffer(this);
            activeCamera.startPreview();

            boolean swapped = rotation == 90 || rotation == 270;
            int outputWidth = swapped ? size.height : size.width;
            int outputHeight = swapped ? size.width : size.height;
            postCameraStarted(session, outputWidth, outputHeight);
        } catch (Exception e) {
            releaseCameraOnWorker();
            postCameraStartFailed(session, getString(R.string.status_camera_error_detail, describe(e)));
        }
    }

    private void releaseCameraOnWorker() {
        Camera activeCamera = camera;
        FrameServer activeServer = cameraServer;
        camera = null;
        cameraServer = null; // Stop accepting frames into the server before tearing the camera down.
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
            // Usually the UI thread already stopped the server. This also covers a stop request
            // that raced ahead of the worker's server.start() call.
            activeServer.stop();
        }
    }

    private void postCameraStarted(final int session, final int outputWidth, final int outputHeight) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (session != sessionId || state != STATE_STARTING) {
                    return;
                }
                state = STATE_STREAMING;
                previewContainer.setAspectRatio(outputWidth, outputHeight);
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                toggleButton.setEnabled(true);
                toggleButton.setText(R.string.stop);
                statusView.setText(buildStreamingStatus());
            }
        });
    }

    private void postCameraStartFailed(final int session, final String message) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (session != sessionId || state != STATE_STARTING) {
                    return;
                }
                FrameServer failedServer = server;
                server = null;
                if (failedServer != null) {
                    failedServer.stop();
                }
                state = STATE_STOPPED;
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                toggleButton.setEnabled(true);
                toggleButton.setText(R.string.start);
                if (message == null || message.isEmpty()) {
                    statusView.setText(R.string.status_camera_error);
                } else {
                    statusView.setText(message);
                }
            }
        });
    }

    /**
     * Called by the camera on cameraThread (because Camera.open() was called there).
     * Never runs on the UI thread.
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
        int outputWidth = width;
        int outputHeight = height;
        if (frameRotation != 0) {
            byte[] buffer = rotatedBuffer;
            if (buffer == null || buffer.length < frameBytes) {
                buffer = new byte[frameBytes];
                rotatedBuffer = buffer;
            }
            Nv21Rotator.rotateInto(data, buffer, width, height, frameRotation);
            input = buffer;
            if (frameRotation == 90 || frameRotation == 270) {
                outputWidth = height;
                outputHeight = width;
            }
        }

        YuvImage image = new YuvImage(input, ImageFormat.NV21, outputWidth, outputHeight, null);
        ByteArrayOutputStream output = new ByteArrayOutputStream(32 * 1024);
        if (!image.compressToJpeg(new Rect(0, 0, outputWidth, outputHeight), JPEG_QUALITY, output)) {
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

    static List<String> findLocalIpv4Addresses() {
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

    /**
     * Picks the largest supported even-sized preview that fits inside 480x360. If the camera
     * offers nothing that small, picks its smallest size to keep CPU and bandwidth low.
     */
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

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        previewHolder = holder;
        surfaceReady = true;
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        // The camera handles the preview size; nothing to do when the surface is resized.
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        previewHolder = null;
        surfaceReady = false;
        if (state != STATE_STOPPED) {
            stopStreaming(R.string.status_stopping);
        }
    }
}
