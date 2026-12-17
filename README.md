# Simple Webcam

A minimal Android app that turns an old phone into a webcam for browsers on the same local
network. No account, cloud service, ads, or third-party libraries.

## Use it

1. Install `dist/SimpleWebcam-1.3.apk` on the phone (Android 4.4 KitKat or newer).
   You may need to allow "Install unknown apps" for the file manager or browser you use to
   open the APK.
2. Connect the phone and the viewing device to the same strong Wi-Fi network.
3. Open **Simple Webcam**, tap **Start**, and allow camera access when Android asks.
4. Open the address shown in the app, for example `http://192.168.1.20:8080/`, in the other
   device's browser.

Streaming runs in a foreground service with an ongoing notification, so you can leave the app
or turn the screen off and the webcam keeps running. Tap the notification to return to the app
and tap **Stop** to end streaming and close the server. The app keeps the screen awake only
while its screen is in front.

## How it keeps things small and fast

- **One screen plus one small service.** No settings screen, database, or preferences.
- **Battery and power status everywhere.** The phone screen and the browser page both show a
  live line such as `Battery: 76% - Charging (USB)`, `Full (AC)`, `Plugged in, not charging`, or
  `On battery`. It comes from Android's built-in battery broadcast, needs no extra permission,
  and the browser page refreshes it through `/battery` every five seconds.
- **Background streaming without the Activity.** `WebcamService` owns the camera and server.
  When the app is hidden, the camera switches to a tiny EGL-backed headless preview target so
  preview callbacks keep flowing while the screen is off. A partial wake lock keeps processing
  and serving frames in the background.
- **Android 4.4+ compatible.** Uses the framework `Camera` API directly and the platform
  `Activity`/Holo theme, with zero app dependencies.
- **Camera and server startup run off the UI thread.** A dedicated `HandlerThread` binds the
  server, opens the camera, and receives preview callbacks. Encoding never blocks the UI, and
  binding a socket never trips Android's main-thread network check.
- **Lightweight preview size.** Picks the largest even camera size that fits within 480x360,
  or the smallest available if the camera offers nothing that small. On the SM-G530H this
  selects 352x288 (about one third the pixels of 640x480), cutting encode time and bandwidth.
- **At most 10 frames per second.** Frames are skipped when 100 ms has not passed since the
  last encoded frame. Encoding stops about half a second after the last browser request.
- **Single JPEG encode, no bitmap rotation.** NV21 preview data is rotated in-place into a
  reusable buffer (luma plane and 2x2 chroma blocks) and compressed once with `YuvImage`.
- **One frame in flight per viewer.** The page holds two image layers and requests the next
  JPEG only after the previous one has finished loading. The server waits for a fresh frame
  and returns exactly one JPEG, so a slow Wi-Fi link can lower the frame rate but cannot build
  a multi-second backlog in TCP buffers.
- **Latest frame only.** The server keeps one JPEG and every viewer receives the same
  pre-encoded bytes.
- **Built-in HTTP only.** `ServerSocket` on port 8080 serves the page, `/frame` JPEG responses,
  and the `/battery` text line; there is no web framework or native library.

## Project layout

- `app/src/main/java/com/farzad/simplewebcam/MainActivity.java` - screen, camera permission,
  service binding, preview attachment, and Start/Stop controls.
- `app/src/main/java/com/farzad/simplewebcam/WebcamService.java` - foreground service, camera
  lifecycle, frame encoding, battery updates, notification, and local address detection.
- `app/src/main/java/com/farzad/simplewebcam/FrameServer.java` - HTTP page, JPEG frame
  responses, and battery status endpoint.
- `app/src/main/java/com/farzad/simplewebcam/HeadlessPreview.java` - EGL consumer used as the
  camera preview target in the background.
- `app/src/main/java/com/farzad/simplewebcam/BatteryStatus.java` - battery/power text formatting.
- `app/src/main/java/com/farzad/simplewebcam/Nv21Rotator.java` - rotation of NV21 camera frames.
- `app/src/main/java/com/farzad/simplewebcam/PreviewLayout.java` - centers the preview at the
  camera's aspect ratio.
- `app/src/main/AndroidManifest.xml` - permissions and the foreground camera service.
- `app/src/test` - host JVM tests for frame rotation and the HTTP frame server.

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
fresh one-frame responses, sequential requests, viewer inactivity, battery status responses,
server restart, and port release. The camera/server path was also verified on Android 4.4.2
(API 19) and Android 6.0 (API 23) emulators. Version 1.3 was verified on a real Android 6.0.1
SM-G530H: foreground and background streaming with the app closed and the screen off, ongoing
foreground notification, automatic preview switching on return, live battery changes on the
phone and in `/battery`, browser battery overlay, Start/Stop, and restart.

### If the video is slow or delayed

- Check the phone's Wi-Fi signal. Streaming needs a reliable link; a weak 2.4 GHz connection
  (poor RSSI or high ping) will reduce the frame rate.
- Because only one frame is in flight, a weak link produces lower fps rather than growing
  delay. Move the phone closer to the access point or use a strong shared network.
- For a USB-only check while the phone is connected with ADB debugging enabled:

```sh
adb forward tcp:18080 tcp:8080
```

Then open `http://127.0.0.1:18080/` on the computer.

## Limits by design

- Rear camera only, fixed portrait layout, fixed port 8080, no resolution or quality settings.
- On Android 8+ a persistent foreground notification is required while the camera runs. On
  newer Android versions, background execution is also subject to the system's battery
  optimizations and foreground-service rules.
- The viewing page uses a few lines of JavaScript to request frames and update battery status.
  No JavaScript runs on the phone.
- Anyone who can reach the phone on the network can view the frames while it is running. There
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
