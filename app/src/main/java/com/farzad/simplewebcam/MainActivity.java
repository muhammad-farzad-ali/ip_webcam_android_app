package com.farzad.simplewebcam;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

/**
 * The single app screen: shows preview, server address, battery status, and Start/Stop. Camera
 * and server work live in {@link WebcamService} so streaming continues in the background.
 */
public final class MainActivity extends Activity implements SurfaceHolder.Callback {

    private static final int REQUEST_CAMERA_PERMISSION = 1;

    private PreviewLayout previewContainer;
    private TextView statusView;
    private TextView batteryView;
    private Button toggleButton;

    private boolean surfaceReady;
    private SurfaceHolder previewHolder;
    private WebcamService boundService;
    private boolean bound;

    private final WebcamService.Listener serviceListener = new WebcamService.Listener() {
        @Override
        public void onWebcamStateChanged() {
            updateUiFromService();
        }
    };

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            boundService = ((WebcamService.LocalBinder) service).getService();
            boundService.setListener(serviceListener);
            updateUiFromService();
            if (surfaceReady && previewHolder != null) {
                boundService.attachPreview(previewHolder);
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            if (boundService != null) {
                boundService.setListener(null);
            }
            boundService = null;
            toggleButton.setEnabled(true);
            toggleButton.setText(R.string.start);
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
    }

    @Override
    protected void onStart() {
        super.onStart();
        bound = bindService(new Intent(this, WebcamService.class), serviceConnection,
                BIND_AUTO_CREATE);
    }

    @Override
    protected void onStop() {
        if (boundService != null && previewHolder != null) {
            boundService.detachPreview(previewHolder);
        }
        if (bound) {
            if (boundService != null) {
                boundService.setListener(null);
            }
            unbindService(serviceConnection);
            bound = false;
        }
        boundService = null;
        super.onStop();
    }

    private void updateUiFromService() {
        if (boundService == null) {
            return;
        }
        int state = boundService.getState();
        if (state == WebcamService.STATE_STREAMING) {
            toggleButton.setEnabled(true);
            toggleButton.setText(R.string.stop);
            previewContainer.setAspectRatio(boundService.getOutputWidth(), boundService.getOutputHeight());
        } else if (state == WebcamService.STATE_STARTING) {
            toggleButton.setEnabled(false);
            toggleButton.setText(R.string.starting);
        } else {
            toggleButton.setEnabled(true);
            toggleButton.setText(R.string.start);
        }
        statusView.setText(boundService.getStatusMessage());
        batteryView.setText(boundService.getBatteryText());
    }

    private void onToggleClicked() {
        if (boundService == null) {
            return;
        }
        int state = boundService.getState();
        if (state == WebcamService.STATE_STREAMING) {
            startService(new Intent(this, WebcamService.class).setAction(WebcamService.ACTION_STOP));
            return;
        }
        if (state == WebcamService.STATE_STARTING) {
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            statusView.setText(R.string.status_permission_request);
            requestPermissions(new String[] { Manifest.permission.CAMERA }, REQUEST_CAMERA_PERMISSION);
            return;
        }
        sendStartCommand();
    }

    private void sendStartCommand() {
        Intent intent = new Intent(this, WebcamService.class).setAction(WebcamService.ACTION_START);
        toggleButton.setEnabled(false);
        toggleButton.setText(R.string.starting);
        statusView.setText(R.string.status_starting);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_CAMERA_PERMISSION) {
            return;
        }
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            sendStartCommand();
        } else {
            updateUiFromService();
            statusView.setText(R.string.status_permission_denied);
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        previewHolder = holder;
        surfaceReady = true;
        if (boundService != null) {
            boundService.attachPreview(holder);
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        // The camera handles the preview size; nothing to do when the surface is resized.
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        if (boundService != null) {
            boundService.detachPreview(holder);
        }
        previewHolder = null;
        surfaceReady = false;
    }
}
