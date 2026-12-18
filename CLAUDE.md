# CamView

Android app (Kotlin, no UI libraries) for low-latency viewing and recording of an RTSP IP camera
plugged into the phone over a USB Ethernet adapter. Built for an MS350DH-USB camera board.

## Build / install / debug
- Build: `JAVA_HOME=/opt/homebrew/opt/openjdk/libexec/openjdk.jdk/Contents/Home gradle assembleDebug`
  (local Gradle 9.6.1, AGP 9.2.1 with built-in Kotlin, compileSdk 36, minSdk 29, targetSdk 34; no wrapper yet)
- Phone: OnePlus 6, LineageOS (Android 15, kernel 4.9), reached with `adb` over wireless debugging
  (`adb mdns services` -> `adb connect <ip:port>`).
- Install: `adb install -r app/build/outputs/apk/debug/app-debug.apk`
- Logs: `adb logcat -s CamView:*`
- Debug build: settings can be written with `run-as com.pavliha.camview` (shared_prefs/camview.xml:
  host, path, user, pass).

## Architecture (app/src/main/java/com/pavliha/camview)
- RtspClient.kt: RTSP over TCP (RTP interleaved), Basic + Digest auth, SDP parser, keep-alive.
- Depacketizer.kt: H.264 (RFC 6184) / H.265 (RFC 7798) -> access units.
- StreamSession.kt: MediaCodec async decode straight to Surface, render on release (no clock,
  no buffering); KEY_LOW_LATENCY + Qualcomm vendor low-latency keys; decode-latency metric;
  recording hook. setSurface(null) drops the decoder but keeps RTSP + recording running; a new
  surface restarts the decoder at the next key frame.
- Mp4Recorder.kt: MediaMuxer MP4 into MediaStore Movies/CamView, no re-encode, starts on key frame.
  Phone microphone (CAMCORDER source) -> AAC-LC 44.1 kHz mono track when RECORD_AUDIO is granted,
  video-only otherwise. Audio timestamps are by sample count from recorder start.
- OnvifDiscovery.kt: WS-Discovery multicast + unicast probe and TCP :554 scan on wired subnets
  (Android does not route app multicast onto a tethered Ethernet port).
- Tethering.kt: turns on Ethernet tethering through hidden TetheringManager.startTethering
  (needs WRITE_SETTINGS; HiddenApiBypass dependency). Adapter detected via UsbManager when eth0
  is invisible. Tethering on + USB adapter present + no eth/usb/rndis interface at all = the
  kernel has no driver for the chip; the app shows an "adapter won't work" card naming it.
- RecordingService.kt: connectedDevice (+ microphone when granted) foreground service that exists only while recording;
  notification with timer + "Stop recording" (broadcast to the activity), "Saved" notification
  when a recording ends while the app is hidden.
- MainActivity.kt: auto flow (adapter -> tethering -> discovery -> autoplay with saved password),
  reconnect + rediscovery, USB_DEVICE_ATTACHED auto-launch (res/xml/usb_ethernet.xml).
  UI is a `Screen` state (Busy / Message card / Password card / Live) rendered by show();
  after 3 empty searches a diagnosis card names the failed stage (no adapter / no network /
  camera silent). Settings sheet holds address, stream, user, Disconnect.
- UI: plain Views, dark theme (res/values/themes.xml, colors.xml), vector icons and adaptive
  launcher icon in res/drawable, no UI libraries.

## Verified (1 Dec 2026)
- Against a MediaMTX test stream: H.265 and H.264 720p25, ~10-12 ms arrival-to-render, recording
  valid (hvc1 MP4, 0 decode errors), auto-reconnect.
- On the real camera: auto tethering ON works ("startTethering result: ok"), discovery finds
  MS350DH at 192.168.23.x.
- Real camera: stream0 H.265 2592x1944 at 25 fps, ~21 ms decode.
- Recording kept running with the app in the background: 141 s hvc1 MP4, 0 decode errors;
  video resumed on return after one key frame; notification Stop works from the shade.
- Password card: keyboard opens, Go connects, wrong password shows inline error.
- NOT yet verified: diagnosis cards (needs camera/adapter unplugged), tethering permission
  card on a fresh install, USB auto-launch prompt.

## Hardware notes
- Camera: MS350DH-USB (Shenzhen Zhongxi / NIHON), FW V3.3.1.8 (HBGK ONVIF extensions), set to DHCP.
  Streams rtsp://<ip>:554/stream0 (2592x1944) and /stream1 (704x576, H.265). Basic auth, user admin.
- PWR NET pinout (left->right, pin 8 at regulators): 1-2 unused (LED?), 3-4 pair A, 5-6 pair B,
  7 GND, 8 +12V. Mounting holes are NOT ground.
- USB Ethernet drivers built into this kernel (4.9, /proc/config.gz): r8152, asix (AX88772),
  ax88179_178a, cdc_ether, cdc_ncm. No sr9700/dm9601.
- Adapters: works = Realtek RTL8152 (0bda:8152, via USB-C hub). Fails = RTL8153B 0bda:8153
  ("r8152: Unknown version 0x6010", same USB ID as the older RTL8153 that works), CoreChips
  SR9700 0fe6:9700 (no driver, nothing binds). Buy by chip: ASIX AX88179 / AX88772.
  Kernel driver messages: `adb logcat -d -b kernel | grep -iE "r8152|usb 1-"`.
- Security: camera's ONVIF hands out stream URLs incl. password hash without auth.

## Known limits / next steps
- Audio is the phone mic, not the camera (the RTSP client takes the video track only). Live view pauses when the app is hidden; recording continues (foreground service).
- A dropped connection ends the recording (saved) and does not resume it after reconnect.
- MP4 is lost if the process is killed mid-recording (consider fragmented MP4 / MPEG-TS).
- Password stored unencrypted in app prefs.
- Hidden-API tethering may break on future Android versions; fallback opens tethering settings.

## Related
- ~/ms350dh/cam.sh: Mac-side helper (tethering via UI tap, find camera by MAC, open in VLC,
  record via ffmpeg over adb forward).
- User guide with app screenshots: https://pavlokostiuk.cloud/en/guides/ms350dh, source in
  ~/Code/pavlokostiuk/site (`app/[locale]/guides/ms350dh`, copy in `messages/*.json` for 4
  locales, images `public/screenshots/camview-*.webp`). When the UI changes, retake the
  affected screenshots (adb screencap, crop status/nav bar, 720 px wide WebP).
- Releases: GitHub releases on pavliha/camview; the guide's download button points at the
  latest one, so publish a release when a UI change lands in the guide.
