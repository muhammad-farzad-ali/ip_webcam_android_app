package com.farzad.simplewebcam;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.Camera;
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
 * {@link MjpegServer} for browsers on the local network.
 */
public final class MainActivity extends Activity implements SurfaceHolder.Callback, Camera.PreviewCallback {

    private static final int PORT = 8080;
    private static final int REQUEST_CAMERA_PERMISSION = 1;

    // Small enough for old phones, large enough to be useful. Prefer a supported size that fits
    // inside these bounds; if the camera has none, fall back to its smallest size.
    private static final int MAX_PREVIEW_WIDTH = 640;
    private static final int MAX_PREVIEW_HEIGHT = 480;
    private static final int JPEG_QUALITY = 65;
    private static final long FRAME_INTERVAL_MS = 100L; // At most 10 encoded frames per second.

    private static final int STATE_STOPPED = 0;
    private static final int STATE_STARTING = 1;
    private static final int STATE_STREAMING = 2;

    private PreviewLayout previewContainer;
    private TextView statusView;
    private Button toggleButton;

    private Handler mainHandler;
    private HandlerThread cameraThread;
    private Handler cameraHandler;

    // Main-thread state.
    private boolean surfaceReady;
    private SurfaceHolder previewHolder;
    private int state = STATE_STOPPED;
    private int sessionId;
    private MjpegServer server;

    // Camera-thread state. Camera.open() happens on cameraThread, so preview callbacks and all
    // frame encoding stay off the UI thread.
    private Camera camera;
    private MjpegServer cameraServer;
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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        previewContainer = (PreviewLayout) findViewById(R.id.preview_container);
        SurfaceView previewView = (SurfaceView) findViewById(R.id.preview);
        statusView = (TextView) findViewById(R.id.status);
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
    protected void onStop() {
        if (state != STATE_STOPPED) {
            stopStreaming(R.string.status_stopping);
        }
        super.onStop();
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
        MjpegServer newServer = new MjpegServer(PORT);
        try {
            newServer.start();
        } catch (BindException e) {
            statusView.setText(getString(R.string.status_port_in_use, PORT));
            return;
        } catch (IOException e) {
            statusView.setText(getString(R.string.status_server_error, describe(e)));
            return;
        }

        final int session = ++sessionId;
        final int selectedCamera = cameraId;
        final int selectedDisplayDegrees = displayDegrees;
        final SurfaceHolder holder = previewHolder;
        final MjpegServer startedServer = newServer;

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

        MjpegServer activeServer = server;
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
            SurfaceHolder holder, MjpegServer newServer) {
        releaseCameraOnWorker();
        Camera opened = null;
        try {
            if (holder == null) {
                throw new IllegalStateException("Preview surface is not available");
            }

            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(cameraId, info);

            opened = Camera.open(cameraId);
            Camera.Parameters parameters = opened.getParameters();
            Camera.Size size = choosePreviewSize(parameters.getSupportedPreviewSizes());
            if (size == null) {
                throw new IllegalStateException("No usable preview size");
            }
            parameters.setPreviewFormat(ImageFormat.NV21);
            parameters.setPreviewSize(size.width, size.height);
            opened.setParameters(parameters);

            int rotation = ((info.orientation - displayDegrees) % 360 + 360) % 360;
            opened.setDisplayOrientation(rotation);
            opened.setPreviewDisplay(holder);

            int frameBytes = size.width * size.height * ImageFormat.getBitsPerPixel(ImageFormat.NV21) / 8;
            if (frameBytes <= 0) {
                throw new IllegalStateException("Invalid preview size");
            }

            previewWidth = size.width;
            previewHeight = size.height;
            frameRotation = rotation;
            rotatedBuffer = rotation == 0 ? null : new byte[frameBytes];
            lastFrameTime = 0L;
            camera = opened;
            cameraServer = newServer;

            opened.addCallbackBuffer(new byte[frameBytes]);
            opened.setPreviewCallbackWithBuffer(this);
            opened.startPreview();

            boolean swapped = rotation == 90 || rotation == 270;
            int outputWidth = swapped ? size.height : size.width;
            int outputHeight = swapped ? size.width : size.height;
            postCameraStarted(session, outputWidth, outputHeight);
        } catch (Exception e) {
            String detail = e.getMessage();
            if (opened != null) {
                try {
                    opened.setPreviewCallbackWithBuffer(null);
                } catch (RuntimeException ignored) {
                    // The camera may already be in a failed state.
                }
                try {
                    opened.stopPreview();
                } catch (RuntimeException ignored) {
                    // The camera may already be in a failed state.
                }
                try {
                    opened.release();
                } catch (RuntimeException ignored) {
                    // Nothing more can be done for a broken camera.
                }
            }
            camera = null;
            cameraServer = null;
            rotatedBuffer = null;
            postCameraStartFailed(session, detail);
        }
    }

    private void releaseCameraOnWorker() {
        Camera activeCamera = camera;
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

    private void postCameraStartFailed(final int session, final String detail) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (session != sessionId || state != STATE_STARTING) {
                    return;
                }
                MjpegServer failedServer = server;
                server = null;
                if (failedServer != null) {
                    failedServer.stop();
                }
                state = STATE_STOPPED;
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                toggleButton.setEnabled(true);
                toggleButton.setText(R.string.start);
                if (detail == null || detail.isEmpty()) {
                    statusView.setText(R.string.status_camera_error);
                } else {
                    statusView.setText(getString(R.string.status_camera_error_detail, detail));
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
            MjpegServer target = cameraServer;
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
     * Picks the largest supported even-sized preview that fits inside 640x480. If the camera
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
