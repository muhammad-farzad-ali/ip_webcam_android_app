package com.farzad.simplewebcam;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A tiny EGL-backed consumer used as the camera preview target while the Activity is not visible.
 * Camera1 needs a preview surface even when only preview callbacks are used. The texture is
 * drained on its own GL thread, so the camera never stalls waiting for free preview buffers when
 * the app is in the background.
 */
final class HeadlessPreview {

    private HandlerThread thread;
    private Handler handler;
    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private volatile SurfaceTexture texture;
    private boolean released;

    synchronized SurfaceTexture getTexture() {
        if (texture != null) {
            return texture;
        }
        if (released) {
            return null;
        }
        if (thread == null) {
            thread = new HandlerThread("webcam-headless-preview");
            thread.start();
            handler = new Handler(thread.getLooper());
        }

        final CountDownLatch ready = new CountDownLatch(1);
        handler.post(new Runnable() {
            @Override
            public void run() {
                createTextureOnGlThread();
                ready.countDown();
            }
        });
        try {
            if (!ready.await(2, TimeUnit.SECONDS)) {
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        return texture;
    }

    private void createTextureOnGlThread() {
        if (texture != null || released) {
            return;
        }
        try {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
                return;
            }
            int[] version = new int[2];
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                eglDisplay = EGL14.EGL_NO_DISPLAY;
                return;
            }

            int[] configAttributes = {
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] configCount = new int[1];
            if (!EGL14.eglChooseConfig(eglDisplay, configAttributes, 0, configs, 0, 1, configCount, 0)
                    || configCount[0] <= 0) {
                return;
            }

            int[] contextAttributes = {
                    EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                    EGL14.EGL_NONE
            };
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT,
                    contextAttributes, 0);
            if (eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT) {
                return;
            }

            int[] surfaceAttributes = {
                    EGL14.EGL_WIDTH, 1,
                    EGL14.EGL_HEIGHT, 1,
                    EGL14.EGL_NONE
            };
            eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, configs[0], surfaceAttributes, 0);
            if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
                return;
            }
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                return;
            }

            int[] textures = new int[1];
            GLES20.glGenTextures(1, textures, 0);
            if (textures[0] == 0) {
                return;
            }
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textures[0]);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);

            final SurfaceTexture surfaceTexture = new SurfaceTexture(textures[0]);
            final Handler frameHandler = handler;
            surfaceTexture.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
                @Override
                public void onFrameAvailable(SurfaceTexture surfaceTexture) {
                    frameHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                surfaceTexture.updateTexImage();
                            } catch (RuntimeException ignored) {
                                // Texture is being released while a frame is still in flight.
                            }
                        }
                    });
                }
            });
            texture = surfaceTexture;
        } catch (RuntimeException ignored) {
            // If headless preview cannot be created, foreground preview can still be used.
        }
    }

    synchronized void release() {
        released = true;
        final SurfaceTexture oldTexture = texture;
        texture = null;
        if (handler != null) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (oldTexture != null) {
                        oldTexture.release();
                    }
                    if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                        EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE,
                                EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                        if (eglSurface != EGL14.EGL_NO_SURFACE) {
                            EGL14.eglDestroySurface(eglDisplay, eglSurface);
                        }
                        if (eglContext != EGL14.EGL_NO_CONTEXT) {
                            EGL14.eglDestroyContext(eglDisplay, eglContext);
                        }
                        EGL14.eglTerminate(eglDisplay);
                    }
                }
            });
            thread.quitSafely();
        }
    }
}
