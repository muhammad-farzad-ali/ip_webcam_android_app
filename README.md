# Simple Webcam

A minimal Android app that turns an old phone into a webcam for browsers on the same local
network. No account, cloud service, ads, or third-party libraries.

## Use it

1. Install `dist/SimpleWebcam-1.0.apk` on the phone (Android 4.4 KitKat or newer).
   You may need to allow "Install unknown apps" for the file manager or browser you use to
   open the APK.
2. Connect the phone and the viewing device to the same Wi-Fi network.
3. Open **Simple Webcam**, tap **Start**, and allow camera access when Android asks.
4. Open the address shown in the app, for example `http://192.168.1.20:8080/`, in the other
   device's browser.

Tap **Stop**, leave the app, or turn the screen off to stop the camera and close the server.
The app keeps the screen awake only while it is streaming.

## How it keeps things small and fast

- **One Activity, one tiny server.** No services, settings screens, database, or preferences.
- **Android 4.4+ compatible.** Uses the framework `Camera` API directly and the platform
  `Activity`/Holo theme, with zero app dependencies.
- **Camera and server startup run off the UI thread.** A dedicated `HandlerThread` binds the
  server, opens the camera, and receives preview callbacks. Encoding therefore never blocks
  the preview or buttons, and binding a socket never trips Android's main-thread network check.
- **Modest preview size.** Picks the largest even camera size that fits within 640x480, or the
  smallest available if the camera offers nothing that small.
- **At most 10 frames per second.** Frames are skipped when 100 ms has not passed since the last
  encoded frame. Preview callbacks with no viewers connected do no conversion work.
- **Single JPEG encode, no bitmap rotation.** NV21 preview data is rotated in-place into a
  reusable buffer (luma plane and 2x2 chroma blocks) and compressed once with `YuvImage`.
- **Latest frame only.** The server keeps one JPEG and wakes viewers when it changes. Each
  viewer sends the newest frame and drops stale ones, so a slow browser cannot create a queue.
- **No per-client work.** Every browser receives the same pre-encoded JPEG bytes.
- **Built-in HTTP only.** `ServerSocket` on port 8080 serves a small HTML page and an MJPEG
  (`multipart/x-mixed-replace`) stream; there is no web framework or native library.

## Project layout

- `app/src/main/java/com/farzad/simplewebcam/MainActivity.java` - UI, permission flow, camera
  lifecycle, frame encoding, and local address detection.
- `app/src/main/java/com/farzad/simplewebcam/MjpegServer.java` - HTTP page and MJPEG fan-out.
- `app/src/main/java/com/farzad/simplewebcam/Nv21Rotator.java` - rotation of NV21 camera frames.
- `app/src/main/java/com/farzad/simplewebcam/PreviewLayout.java` - centers the preview at the
  camera's aspect ratio.
- `app/src/main/AndroidManifest.xml` - `CAMERA` and `INTERNET` permissions, launcher Activity.
- `app/src/test` - host JVM tests for frame rotation and the HTTP/MJPEG server.

## Build

Requirements: JDK 17 and an Android SDK with platform 35 and build-tools 35.0.0. Point
`local.properties` (or `ANDROID_HOME`) at the SDK.

```sh
./gradlew test assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. The packaged APK in
`dist/` is debug-signed, which is fine for sideloading. For public distribution, rebuild a
release variant with your own signing key.

`./gradlew test` covers NV21 rotation in all directions/round trips, the page and error routes,
MJPEG frame framing, a slow-viewer burst, server restart, and port release. The app was also
exercised end to end on Android 4.4.2 (API 19) and Android 6.0 (API 23) emulators with an
emulated rear camera: install, Android 6 camera permission prompt, Start/Stop, Home/relaunch,
restart, 480x640 JPEG output, concurrent viewers, and display in a real browser.

## Limits by design

- Streaming runs only while the app is open and the screen is kept on; there is no background
  service.
- Rear camera only, fixed portrait layout, fixed port 8080, no resolution or quality settings.
- Anyone who can reach the phone on the network can view the stream while it is running. There
  is no login or encryption, because this is intended only for a trusted local network.
- IPv4 only. The app lists non-loopback, non-point-to-point interface addresses and skips
  link-local addresses.

## Troubleshooting

- **The browser cannot connect:** Confirm both devices are on the same Wi-Fi and that the
  router does not have client/AP isolation enabled. Try any other address shown in the app.
- **Port 8080 is already in use:** Close the other app using that port and tap Start again.
- **Camera error:** Close other camera apps and try again. Some devices do not allow the camera
  to be reopened immediately after a failure; reopen Simple Webcam if needed.
- **No local Wi-Fi address:** Connect the phone to Wi-Fi first. If the network changes after
  starting, stop and start again to refresh the displayed address.
