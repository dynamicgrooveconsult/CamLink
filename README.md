# Groove CamLink
Turn Android phones and iPhones into pro wireless/USB cameras for OBS, vMix, Restream and any webcam app.
Up to 4K, HEVC/H.264, Wi-Fi · USB · SRT · bonded Wi-Fi + mobile data, **multiple phones at once**.

```
 phone app (Android / iPhone)  ──Wi-Fi / USB / SRT / bonded──►  PC receiver or HUB  ──►  OBS · vMix · Restream · virtual webcam
```

## 1. Build the apps in the cloud (no Mac, no Android Studio)
Upload this whole folder to a **private GitHub repository**. Two workflows run automatically (Actions tab):

| Workflow | Output | Time |
|---|---|---|
| Build Groove CamLink APK (Android) | artifact `GrooveCamLink-apk` → `app-release.apk` | ~5 min |
| Build Groove CamLink IPA (iPhone)  | artifact `GrooveCamLink-ipa` → `GrooveCamLink.ipa` (unsigned) | ~10 min on a GitHub Mac |
| Build Groove CamLink Hub (Windows installer) | artifact `GrooveCamLinkHub-Setup` → `GrooveCamLinkHub-Setup.exe` | ~6 min |

**Android install:** copy the APK to the phone, allow "install unknown apps", tap it.

**iPhone install from Windows (no Mac):** the IPA is unsigned, so it must be signed with your Apple ID:
1. Install **iTunes / Apple Devices** (needed for USB mode too) and **Sideloadly** (sideloadly.io) on Windows.
2. Plug in the iPhone, trust the computer, open Sideloadly, drag in `GrooveCamLink.ipa`, enter your Apple ID, Start.
3. On the iPhone: Settings → General → VPN & Device Management → trust your Apple ID. Turn on Developer Mode if asked (Settings → Privacy & Security).
4. A free Apple ID gives apps a **7-day** certificate (re-run Sideloadly weekly; max 3 apps). A paid Apple Developer account ($99/yr) lasts 1 year and allows TestFlight.
(GitHub macOS minutes count 10× on private repos – the free allowance covers a few iPhone builds a month. A public repo is free.)

## 2. PC setup (Windows)
- Python 3.10+ (tick "Add to PATH"), then `pip install -r receiver/requirements.txt`
- `ffmpeg.exe` with SRT (gyan.dev "full" build) next to the scripts or in PATH
- Android USB: Android platform-tools (`adb`) + USB debugging on · iPhone USB: iTunes / Apple Devices installed
- Webcam output (optional): the free **Unity Capture** virtual-camera driver

## 3. One camera
`python receiver/groove_receiver.py <method> [options]`

| Method | Command | Notes |
|---|---|---|
| wifi | `wifi --phone 192.168.1.50` | app mode "Wi-Fi / USB cable" |
| usb (Android) | `usb` | adb tunnel, lowest latency |
| usb-ios (iPhone) | `usb-ios` | usbmuxd tunnel, same app mode |
| srt-listen | `srt-listen --port 9000` | app mode "SRT caller", enter PC IP:9000 |
| srt-call | `srt-call --phone <ip>` | app mode "SRT listener" |
| bonded | `bonded --port 5000` | app mode "Bonded"; forward UDP 5000 on your router; latency ≥ 1000 ms |

Source for OBS/vMix: `udp://127.0.0.1:9000` (add `--vcam` for a virtual webcam, `--srt-out 9001` for an SRT source).

## 4. Multiple cameras – the Hub
```
python receiver/groove_hub.py --config receiver/cameras.example.json
python receiver/groove_hub.py --quick "Wide=wifi:192.168.1.50 Close=usb-ios Roof=srt-listen:9100"
```
- Camera *i* → `udp://127.0.0.1:(9000+10·i)` (and `srt://127.0.0.1:(9003+10·i)`): add each as its own source in OBS / vMix.
- Dashboard at **http://127.0.0.1:8080**: live thumbnails, LIVE/WAITING status, bitrate, click-to-copy URLs.
- Each camera is its own process: one phone dropping never disturbs the others; dropped phones reconnect automatically.
- Several phones on USB: use `"serial"` in the config (Android `adb devices`; iPhone serial from the hub error/Apple Devices).
- Give each camera a name in the app's *Camera name / stream ID* box (it is sent as the SRT stream ID).

OBS: *Media Source* → untick Local File → Input `udp://127.0.0.1:9000`, Format `mpegts`, untick "Restart playback…", lower Network Buffering.
vMix: *Add Input → Stream / SRT* → `udp://127.0.0.1:9000` (or the SRT caller URL).

## 5. Staying lag-free (checklist)
- USB or 5 GHz Wi-Fi on a router **in the same room**; avoid guest/mesh networks. 4K30: 25-40 Mbps HEVC. 1080p60: 12-18 Mbps.
- Keep **Adaptive bitrate** on – the app lowers bitrate instead of buffering and asks for a fresh keyframe.
- Phone plugged in, screen on (iPhone must stay in the foreground), not hot; remove thick cases for long 4K sessions.
- SRT latency: 120-250 ms on LAN, 800-2000 ms over internet/bonded. Windows: set power plan to High performance.
- OBS Media Source buffering low; for multi-cam use 1080p30 on the secondary angles and 4K only on the main one.

## 6. Pro features (v0.2)
| Feature | How it works |
|---|---|
| **Remote control + phone light** | Hub dashboard buttons per camera: 💡 **Light on/off**, zoom, exposure, lock AE/WB, mute, record, **lens switch** (wide / ultra-wide / tele / front). Works over Wi-Fi, USB, SRT and bonded links. |
| **Tally** | Automatic from **vMix** (`"tally":{"vmix":{"host":"127.0.0.1","port":8088}}`) or **OBS** (`"tally":{"obs":{...}}`, obs-websocket 5). Phone screen turns red (ON AIR) / green (next). Manual PGM/PVW buttons too. |
| **Multi-camera sync** | Hub syncs every phone's clock (NTP-style, sub-ms on LAN) so all cameras stamp video with one shared timebase. Dashboard shows each camera's live latency; **Align all cameras** adds per-camera delay so every angle lines up. |
| **Backup recording** | Tick *Record backup copy* (or press Rec in the hub): the phone also saves the stream to a `.ts` file (Android: Movies/GrooveCamLink; iPhone: Files app → Groove CamLink). Keeps recording if Wi-Fi drops. Convert: `ffmpeg -i x.ts -c copy x.mp4`. |
| **NDI output** | Add `"ndi": true` to a camera in the hub config → appears as an NDI source. Needs `pip install ndi-python` + NDI Tools runtime. |
| **QR pairing** | Hub dashboard → **Pair** on a camera shows a QR; in the phone app tap *Scan pairing QR*. Fills mode, address, port, name, PIN, latency. |
| **Windows installer + GUI** | `GrooveCamLinkHub-Setup.exe` installs the hub (ffmpeg + adb bundled, firewall rule added), opens the browser dashboard where you can **add / remove cameras**, pair, control and align. Config is saved between runs. |
| **Phone health + audio sync** | Dashboard shows battery, charging, thermal state, bitrate, fps per phone. The phone lowers bitrate by itself when it overheats. Per-camera **audio delay** (ms) for lip-sync. |

Optional **Control PIN**: set the same PIN in the hub config (`"pin"`) and on each phone to stop others on your network controlling your cameras. Protocol details: `PROTOCOL.md`.

## 7. Test status – read this
**Verified here on a PC:**
- Video path: TS muxer (H.264+AAC, HEVC+AAC) decodes cleanly in ffmpeg · receiver Wi-Fi/TCP, SRT listen/call, SRT-out, OBS-style UDP relay, virtual-cam frame pipeline · SRTLA bonding with a lossy 2nd link.
- Hub: 4 simultaneous cameras (incl. mock iPhone-USB tunnel), per-camera isolation and auto-reconnect, thumbnails, dashboard.
- Control: **the real Android control code (`Control.kt`) was compiled on the JVM and run against the real hub in both directions** (phone dials hub, hub dials phone): hello, telemetry, torch / zoom / exposure commands, tally, clock sync all worked. Mock phones verified record/lens commands, latency measurement (relative error ≈ 2 ms), Align, delayed output, vMix auto-tally, QR page, audio-delay option.
- The hub packaged with PyInstaller (Linux test build) starts, spawns its own receivers, and serves the dashboard.

**NOT verified:**
- Neither phone app was compiled or run on a device (Android and Apple build servers were unreachable from my environment). Swift files only passed a syntax parse. **Expect a few compile errors on the first cloud build – send me the Actions log and I'll fix them.**
- The Windows installer workflow, real usbmuxd (iPhone USB), obs-websocket tally against real OBS, NDI output, and lens switching / torch / thermal behaviour on real phones.
- "Align" equalises latency up to the hub's measurement; real-world sync should be checked with a clap test.

## Lowest latency checklist
- Phone: 1080p / 30 fps / H.264, 5 GHz Wi-Fi (or USB cable), phone plugged in.
- OBS Media Source: untick *Local File*, Input `udp://127.0.0.1:9000`, Input Format `mpegts`,
  **Network Buffering = 0 MB** (the default 2 MB alone adds ~2 s), tick *Use hardware decoding*.
- Leave the Hub's "delay" fields at 0 unless you are aligning several cameras.

## Getting the Hub installer when Chrome says "dangerous"
The installer is not code-signed, so Chrome flags it. Download it with PowerShell instead (no browser check):
    gh run download -R <you>/CamLink -n GrooveCamLinkHub-Setup -D HubSetup
    Unblock-File .\HubSetup\GrooveCamLinkHub-Setup.exe
If Windows SmartScreen appears: *More info → Run anyway*.

## Phone orientation
- Phone held **sideways** -> 16:9 frame (e.g. 1920x1080), picture fills it.
- Phone held **upright** -> the frame becomes upright too (e.g. 1080x1920), picture fills it, no black bars.
  In OBS, right-click the source -> Transform -> *Fit to screen* (or crop) if you want it full-canvas.
- The shape is chosen when streaming/recording starts and stays fixed for that session.

## 0.3.0 - what changed
- 1080p / 30 fps is the real default; the resolution list only offers sizes this phone's encoder supports.
- If a size fails (e.g. 4K), the app drops to the next size by itself and tells you; errors always show a reason.
- About -> Diagnostics -> COPY LOG shows what went wrong.
- Hub: a phone that scans the QR is added automatically; the Hub opens with a QR on screen. Firewall rule covers all networks.
- Fixed signing key: later builds install over this one (uninstall builds older than 0.3.0 once).
- Run `GrooveUpdate.ps1` to upload, build and download everything in one go.

## 0.3.1
- The sent/recorded frame is always landscape 1920x1080 (or the size you pick), upright, filling the frame. Held upright, it crops to fill - hold the phone landscape for the full wide view.
- The phone screen is always upright for the person looking at it; Full screen follows how you turn the phone (portrait or landscape).
- "Camera busy" errors no longer lock 1080p / 4K out: busy cameras are retried, and only a real refusal lowers the size. Picking a size again clears any limit.
- Hub: live ~12 fps preview on the dashboard (was one still every few seconds).
- Smaller send buffer on the phone = less hidden delay.

## 0.3.2
- Hub camera card shows the phone app version and the real frame size (e.g. v0.3.2 · 1920x1080). "(old app - update it)" means the phone still runs an old build.

## 0.3.3
- Phone preview is portrait-shaped (9:16) when upright: whole picture, no bars. OBS/Hub get the 1920x1080 landscape frame.
- 1080p/30 is the default on every launch; a lowered size is never saved. Every Start tries the chosen size first (waits up to 15 s for slow cameras). If it fails, the reason is shown under the Record button.

## 0.4.0 - direct to OBS (no Hub)
- Home shows "Connect OBS directly" with the address to paste into an OBS Media Source (tcp://PHONE-IP:5000, Input Format mpegts).
- The resolution list shows every size the camera offers again (1080p default).

## 0.4.1
- Home preview is the same 16:9 landscape picture OBS receives. Full screen is landscape (turn the phone sideways to fill it).

## 0.5.0
- Front/back camera can now be switched while live (hot swap, stream keeps running).
- Lower latency: H.264 default, 1080p default 6 Mbps, shorter send queue (0.2 s), faster bitrate back-off, 50 ms PCR lead.

## 0.5.1
- SRT option on the Home OBS card (TCP fast / SRT smoother).

## 0.5.2
- Front camera no longer upside down.

## 0.6.0
- Smooth zoom: pinch on the preview (home + full screen), 1x/2x/5x buttons, volume keys, Settings slider. Zoom glides instead of jumping.

## 0.7.0 - Broadcast
- New "LIVE (RTMP)" option on Home: send one camera feed to several destinations at once (YouTube, Facebook, Instagram, TikTok, Twitch, Kick, any custom RTMP/RTMPS server). H.264 + AAC, auto-reconnect.
- Destinations are saved on the phone. Paste a stream key from an event you scheduled on a laptop.
- Schedule: set a start time and the app goes live by itself (keep app open, phone charging).
- Microphone source (Audio tab): phone mic, USB, wired or Bluetooth mic.
- OBS TCP / SRT modes are unchanged.

## 0.7.1
- Broadcast: Wi-Fi + mobile data both kept ready, automatic failover; network status row; "Log in to <platform> to get your key" button.

## 0.8.0 - Production tools
- Stream health card (bitrate, fps, queue delay, battery, heat) with warnings; camera watchdog.
- Record a backup copy on the phone while live.
- Vertical 9:16 output (Instagram / TikTok).
- On-screen graphics drawn into the video: logo, lower third, scrolling ticker (off by default).

## 0.9.0 - Pro tools
- Pro camera (Settings): manual focus, white balance presets, framing grid.
- Event profiles: save / load / delete a whole setup by name.
- First-run welcome and a Quick guide in About.

## 0.9.1 - Play Store preparation
- Real app icon (adaptive), backups off (stream keys stay on the phone).
- play/ folder: listing text, privacy policy, data-safety answers, declarations, graphics, test plan.
- GroovePlayBuild.ps1 builds the Play bundle (.aab, targets API 36); the sideload APK is unchanged (targets 34).

## 0.9.2
- App id is now com.dynamicgroove.camlink (installs as a new app next to the old one; uninstall the old one).

## 0.9.3
- Get-key flow: opens the live / schedule page of YouTube and Facebook in the browser with step-by-step help; the key copied there is pasted automatically when you return.

## 0.10.0 - YouTube sign-in
Live card > CREATE YOUTUBE LIVE (SIGN IN): sign in once, type a title, and the app creates the YouTube event, stream key and destination for you (auto-starts when video arrives). See YOUTUBE_SETUP.md for the one-time Google setup.

## 0.11.0 - External cameras
USB / HDMI-capture cameras that Android exposes through Camera2 now appear as "External (USB/HDMI)" in the Camera list, with whatever resolutions they offer (1080p/720p first). Their picture is not rotated with the phone (use the Orientation setting if it needs a turn). The list refreshes by itself when a camera is plugged in. Phones that do not expose USB cameras to apps need a UVC library (future).

## 0.12.0 - USB camera driver (UVC)
Added the UVC driver library (com.herohan:UVCAndroid). USB webcams, camcorders and HDMI capture cards now show as "USB camera (UVC)" even on phones that do not expose USB cameras to Android's camera system. The app asks Android for USB permission; the picture size is matched to what the camera offers. Storage permissions the library asks for are removed in the manifest.

## 0.13.0
- Audio delay slider (Audio tab, -500..+500 ms) shifts the app's own audio timestamps for lip-sync.
- Ticker: LEFT / RIGHT direction, SLOWER / FASTER (6 speeds), raised off the bottom edge (OBS safe area); lower third sits above it.
- Upload a recorded video (Live card): YouTube and Facebook Page upload in the background (resumable), optional scheduled publish; Instagram / TikTok through the Android share sheet.

## 0.16.1
- Google Client ID and Facebook App ID / token can be built into the app: put them once in GrooveKeys.txt (user folder); every update bakes them in so nobody pastes anything. Built-in keys hide the paste boxes.
- Facebook sign-in: code can be copied (COPY CODE button), renews itself before it expires, and shows Facebook's real answer if it fails.
- Countdown + YOU ARE LIVE only after GO LIVE (or when an automatic event is confirmed live). Nothing shows at START STREAMING. Recording shows started / stopped.

## 0.16.0
- AI background removal without a green cloth (Google ML Kit, on the phone) and a BLUR background option. Choose METHOD: AI in the Remove background card. Play: check the build log for the "16 KB" line (ML Kit native libraries).

## 0.15.0
- GREEN SCREEN: remove a green or blue cloth live and replace it with a colour, a picture or a looping video (Home > Production area, under the flyer buttons). Works on the screen, the stream and recordings. Sliders: strength, soft edge, green-glow removal.

## 0.14.3
- 7-second "GOING LIVE" countdown, then "YOU ARE LIVE" (waits for YouTube to confirm). Automatic events count down at START; manual ones after GO LIVE.
- GO LIVE no longer fails with "Invalid transition": already-live events count as done; ended events give a clear message.

## 0.14.2
- Facebook menu now says clearly: PAGE sign-in, or PROFILE / GROUP / PAGE with a stream key (Facebook only allows sign-in streaming to Pages). Group steps added.

## 0.14.1
- Battery percentage shown in the Home header and in full screen (amber at 30%, red at 15%, bolt while charging).

## 0.14.0
- Ticker scrolls again (the clock value lost precision in the graphics code and froze it).
- Stream picture is locked at GO LIVE: going full screen or turning the phone no longer flips the picture in OBS. Rotate button added to full screen. External cameras no longer turn sideways in full screen.
- USB camera: retries opening by itself, rescans the USB list every 2 s, asks Android to remember USB permission.
- SRT caller: mobile-data backup. If Wi-Fi drops or gets weak the stream moves to mobile data and reconnects (needs an OBS address reachable from the internet; a 192.168.x.x address works on Wi-Fi only).
- Flyer / banner: pick a picture and show or hide it live (full, bottom banner or corner).

## 0.13.2
- Installs on Android 8.0 and newer (was Android 10+). Older-phone safe Wi-Fi lock and thermal reading.

## 0.13.1
- Fixed: UPLOAD A RECORDED VIDEO did nothing (its code was missing from 0.13.0).
- + ADD DESTINATION is now a platform picker: YouTube / Facebook offer "Connect (sign in)" or custom RTMP; the key guide is a separate item ("Where do I find a stream key?").
- Publisher IDs for the Play build can be set in res/values/config.xml (see play/OAUTH_SETUP_FOR_PLAY.md).
- Privacy policy / data-safety / permissions notes updated for sign-in, uploads and USB.

## 0.17.0
- Settings > Recording storage: save to the phone, or straight onto an SD card / USB drive folder you pick. If the drive is missing, the take goes to the phone instead.
- Recording now also works on Android 8 and 9 (saved in the app's Movies folder, shown in the Recordings tab).
- Audio tab > Hear audio in headphones: plays exactly what is sent and recorded (after gain, limiter and mute). Headphones only (wired, USB, Bluetooth); never the speaker, so no squealing. Works while streaming or recording. Bluetooth headphones add their own delay.

## 0.17.1
- Headphone monitor: works while idle too (the level meter feeds it), shows which headphone it uses and which microphone Android really uses (Audio tab). Wider headphone detection.
- Facebook sign-in opens facebook.com/device with the code filled in, and survives slow connections instead of timing out.
- GrooveKeys.txt is read more forgivingly (labels optional, quotes and hidden characters ignored) and GrooveUpdate.ps1 prints which keys it found.
- GO LIVE with a Facebook stream key explains why Facebook must be started on Facebook, and how to go live from the app (Page sign-in).

## 0.17.2
- "Phone microphone (built-in)" now really uses the phone's mic even when a USB mic is plugged in (before, Android picked the USB mic).
- Static burst guard: the first 0.6 s after start and 0.7 s after any microphone change is silenced (USB / Bluetooth mics can make a burst of white-noise static while they switch on). Mic changes are written to the log (About > Copy log).
- Monitor prefers the headphone jack / Bluetooth over a USB device.
- Facebook sign-in writes every check it makes to the log.

## 0.17.3
- Facebook: when sign-in works but no Page is listed, the app shows exactly what Facebook granted, and offers ENTER PAGE NUMBER (Page ID) or Sign in again, instead of a dead end.

## 0.17.4
- Facebook: "My personal profile" is offered next to your Pages (needs Meta's approval for the public; works for app admins/testers if Facebook allows it). If Facebook refuses, the app says so and offers the stream-key route.
- New OPEN FACEBOOK LIVE button under the Facebook sign-in line: opens Facebook's Live Producer to copy a stream key.

## 0.17.5
- USB / HDMI-capture cameras now zoom (digital zoom up to 4x, pinch, slider, volume keys); they have no zoom control of their own.
- Default video bitrate is 2.5 Mbps (was 6 at 1080p). Settings > Video bitrate: type 1.5 for weak networks, 4+ for strong ones. Changing it while live takes effect at once.
- Audio tab: choose which headphones the monitor uses (or Automatic).

## 0.18.0
- Photo button (camera icon) on the preview and in full screen. Phone camera: full-resolution Fine JPEG (quality 100, high-quality noise reduction and sharpening), or RAW (DNG) + JPEG, taken while you keep streaming or recording. USB / HDMI camera: a clean frame at the video size (no ticker or logo). Choose the quality in Settings > Photos. Photos go to Pictures/GrooveCamLink, or the SD card / USB folder chosen for recordings.
- Bluetooth microphone: the headset's voice link is now opened properly (it was never switched on, so the meter showed no sound), recorded at 16 kHz mono and converted for the stream. Needs the Nearby devices permission on Android 12+.

## 0.18.1
- Sound and picture sync: the picture was stamped when the video encoder produced its first frame (often 0.1-0.3 s after the camera captured it), so the picture ran late. Video now keeps the camera's own capture time, and audio is stamped with the real capture time of the microphone samples. After updating, set Audio tab > Audio delay back to 0 and re-test; use the slider only for a small leftover.

## 0.18.2
- Sync no longer drifts: twice a second the sound is compared with the real clock and silence is added (or a chunk dropped) when a microphone's clock runs slow or fast, or loses data. Bluetooth and USB mics need this most. The log (About > Copy log) lists any correction made. Includes 0.18.1.

## 0.18.3
- Share link: as soon as a YouTube or Facebook event is created, its public link is shown with SHARE LINK and COPY LINK buttons. Each event in the destinations list also has a SHARE button, so the link can be sent before you start streaming or go live.

## 0.19.0
- **Add or remove destinations while live** - the stream, camera and other destinations keep running.
- **Picture-in-picture** - leave the app while streaming/recording and a small window keeps showing the picture; the live continues.
- **Crash report** - if the app ever closes unexpectedly, the next launch shows what happened with a COPY button.
- **Smarter bitrate** - starts at your setting (default 2.5 Mbps), measures what the network really carries, drops fast, climbs back when it improves, and may rise up to 1.5x when the link is clearly fine. Send queue shortened to about 2 s.
- **Clean picture on OBS** - after any overflow the phone now sends nothing until the next key frame (freeze for a moment instead of smeared blocks).
- **Mic / headphone pickers** keep your choice; lists only rebuild when devices really change.
- Facebook key dialog has a link to the Live Producer page.

## 0.19.1
- Every destination row now has a SHARE LINK button. Events made in the app share their link automatically; for stream-key destinations paste the platform link once and it is saved.

## 0.19.2
- Bluetooth mic: the app now asks Android for the headset in the right (call) list, which is why it said "refused to open".
- USB mic: if the mic refuses stereo, the app retries in mono and with another source; the log says what happened.
- USB devices (camera, mic) are listed in About > Copy log with their class and permission state.

## 0.19.3
- Zoom restored (the camera list was not loaded, so zoom was stuck at 1x).
- Photo: shutter click, white flash and buzz the instant you tap; saving continues in the background.

## 0.20.0
- **Pre-recorded video as a live source.** Settings > Video > Camera > "Pre-recorded video (play as live)". Tap CHOOSE VIDEO FILE, pick an edited video from the phone, then START STREAMING / GO LIVE as normal. The picture and the file's own sound go to every destination (and the recording) like a camera, with overlays, logo, ticker and zoom still working. Picture and sound share one clock, so they stay in sync. When the video ends the live ends, unless "Play again from the start" is on.

## 0.21.0
- **Groove Bible on the stream (no laptop).** On the Home page, under the ticker: paste the Groove Bible output link (Present tab > Copy output link) and tap SHOW GROOVE BIBLE. A hidden browser inside CamLink opens that page with a transparent background and draws its lower thirds, verses, songs, ticker, timers and captions over the camera picture (and recording). Control it from a second phone with the Groove Bible remote. Needs internet (the relay). Keep CamLink open or in its small window while streaming. Beta: not yet tested on a real phone.

## 0.22.0
- **Motion background / video flyer.** CHOOSE FLYER now takes a picture or a video. A video plays in a silent loop over the camera (style FULL = whole frame, BOTTOM = band, CORNER = small window).
- **Waiting-screen music.** CHOOSE MUSIC picks a song. It plays while the flyer shows and stops the moment you tap HIDE FLYER. Before going live it plays on the phone speaker; once streaming or recording it goes out with the stream (instead of the microphone) so viewers hear it. REMOVE MUSIC deletes it.

- GrooveUpdate.ps1 hardened: ignores the iPhone build, keeps waiting through weak internet instead of reporting a false failure, downloads each build into its own folder (fixes "file exists"), retries downloads, and puts GrooveCamLink.apk in Downloads\GrooveCamLink-latest.

## 0.22.1
- **Pre-recorded video now waits, then starts from the first second.** In the preview and after START STREAMING the video shows its first picture and is silent. It starts from the very beginning when GO LIVE succeeds, when you tap PLAY VIDEO NOW (new green button under GO LIVE, for stream-key destinations such as TikTok or a Facebook key), or immediately if "Start playing as soon as streaming starts" is on, or when an already-live scheduled event is armed. When the video ends the live ends (unless Loop is on).

## 0.22.2
- Pre-recorded video: when the video ends, the YouTube/Facebook broadcast is now also ended (the LIVE - TAP TO END button no longer stays).

## 0.23.0
- Audio tab > Voice preset: Natural (original), Clean voice (cuts room echo), Studio voice, Radio, Church hall (reverb), Echo, Telephone, with an Effect amount slider. Applies live to the stream, recordings and headphone monitor.

## 0.23.1
- OBS picture now follows how the phone is really held, also while live (no more sideways picture after turning to landscape).
- Audio delay slider works live; Bluetooth mic is auto-corrected by 200 ms for lip-sync.

## 0.23.2
- Stream health card shows the video delay leaving the phone (camera+encoder, send queue, SRT buffer) and a suggested Sync Offset for OBS / vMix when the sound comes from a mixer.

## 0.24.0 - Studio dashboard (stage 1)
- Home is now Studio: live Broadcast health panel (network, bitrate, fps, delay, all real numbers), Live destinations summary with Manage, and 9 shortcut tiles (Video Source, Graphics, Bible & Lyrics, Flyer & Music, Audio Mixer, Recordings, Schedule, Event Profiles, Settings).
- Bottom bar: Studio, Recordings, Audio Mixer, More (Settings, Event profiles, About).
- Asks for confirmation before ending a broadcast.

## 0.24.1
- Clean voice preset now really removes room echo/reverb (spectral late-reverb removal + gentle gate), strength never below 35%.
- Flyer and Music are in one box ("Flyer & Music").
- Studio tiles scroll exactly to the item and flash it (Graphics, Bible, Flyer & Music, Camera, Schedule, Profiles).

## 0.24.2
- More > Camera check (two cameras): shows if the phone allows front+back together and lists every USB camera, with a COPY button.

## 0.25.0 - Camera mixer
- Studio > Camera mixer: pick a Camera 2 (phone, USB or external); CAMERA 1 / CAMERA 2 buttons cut or fade what is ON AIR (stream, OBS and recordings), manual blend slider, small Camera 2 preview. Camera 2 runs at 720p; the preview pauses if the phone is busy.

## 0.25.0 - Camera mixer
- Studio > Camera mixer: pick a Camera 2 (phone, USB or external); CAMERA 1 / CAMERA 2 buttons cut or fade what is ON AIR (stream, OBS, recordings), manual blend slider, small Camera 2 preview. Camera 2 runs at 720p; preview pauses if the phone is busy.

## 0.25.1 - Camera mixer fixes
- Camera 2 list only shows cameras that can really run with camera 1 (USB always; phone cameras only if the phone allows two at once). USB cameras plugged in later now appear. Card hides when there is no second camera.
- Camera 2 preview sits right under the camera 1 preview and shows only when camera 2 is running.

## 0.25.2
- Camera mixer card always shows; with no usable second camera it says what to plug in.
