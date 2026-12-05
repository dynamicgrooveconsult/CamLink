# Groove CamLink control protocol (v1)

Control channel = TCP, **newline-delimited UTF-8 JSON objects** (one object per line). Video is separate (MPEG-TS, unchanged).

Ports: phone control **server** = TCP **5001** (runs while the phone is streaming). Hub control **server** = TCP **8765**.
Who dials whom:
* Phone ALWAYS listens on 5001 while streaming (hub dials it: Wi-Fi IP, `adb forward`, or usbmuxd tunnel).
* If the phone has a *Hub address* configured (typed, from QR pairing, or – for SRT caller / bonded modes – the video host), it ALSO dials `hub:8765` (override port via pairing `ctl`) and retries every 2 s while streaming.
* The hub keeps ONE session per camera name; a newer session replaces the older one.

## Phone → hub
```json
{"t":"hello","name":"Cam1","platform":"android","app":"0.2.0","pin":"","video_port":5000,"mode":"tcp|srt-listener|srt-caller|bonded",
 "cams":[{"id":"0","label":"Back – main"}],"res":"3840x2160","fps":30,"streaming":true}
{"t":"tel","battery":87,"charging":false,"temp_c":33.4,"thermal":"nominal|fair|serious|critical","torch":false,"zoom":1.0,"ev":0.5,
 "lock":false,"mute":false,"rec":false,"rec_mb":0.0,"lens":"0","bitrate_kbps":24000,"fps":30.0,"streaming":true,
 "tally":"off|preview|program","clock_synced":true}          // sent every 1 s
{"t":"pong","id":12,"phone_us":123456789}                      // reply to ping; phone_us = phone clock (see below)
{"t":"err","msg":"bad pin"}
```
`hello` is sent immediately after connecting (when the phone dials the hub) and also right after a hub-dialled session is accepted.
Phone clock `phone_us` = the clock the encoder timestamps use: Android `SystemClock.elapsedRealtimeNanos()/1000`, iOS host-time seconds×1e6.

## Hub → phone
```json
{"t":"hello","pin":"1234","hub":"groove-hub"}     // first message when the hub dials the phone
{"t":"set","torch":true,"zoom":2.5,"ev":0.6,"lock":true,"mute":false,"record":true,"lens":"2","tally":"program"}
{"t":"ping","id":12}
{"t":"clock","offset_us":987654321,"epoch_us":1764340000000000}
```
* `set` may contain any subset of keys. `zoom` = absolute zoom ratio (clamped); `ev` = normalised 0..1 exposure slider position (0 = min comp, 1 = max, 0.5 = neutral for symmetric ranges); `lens` = a camera id from `cams`; `tally` = on-air indicator.
* If the phone has a PIN configured and `hello.pin` / dialled `hello.pin` differs → reply `{"t":"err","msg":"bad pin"}` and close. Empty PIN on the phone = no check.
* `clock`: hub_wall_clock_us = phone_clock_us + offset_us. `epoch_us` = hub wall clock when the hub started. **When a stream starts and a `clock` message has been received**, set `ptsOriginUs = epoch_us - offset_us` (in phone-clock µs) and use it as the timestamp origin for BOTH video and audio (PTS_us = capture_clock_us - ptsOriginUs). If no clock has been received, keep the old behaviour (origin = clock at stream start). Never change the origin mid-stream.

## Pairing QR (shown by the hub dashboard, scanned by the phone app)
`groove://pair?name=Cam1&mode=srt-caller&host=192.168.1.20&port=9100&ctl=8765&latency=200&pass=&pin=`
* `mode`: `tcp` | `srt-listener` | `srt-caller` | `bonded`. For `tcp` and `srt-listener`, `host` is the HUB address (used only for the control channel); for `srt-caller`/`bonded`, `host`+`port` are the video target.
* Phone applies: mode, name (into the "Camera name" field), host (the video host field AND hub address), port, latency (if present), pass, pin, ctl.

## Local backup recording
"Record backup copy" = the same MPEG-TS bytes the muxer emits are also appended to a local `.ts` file (playable, crash-safe). Android: `getExternalFilesDir(Environment.DIRECTORY_MOVIES)/GrooveCamLink/<name>_<yyyyMMdd_HHmmss>.ts`. iOS: app Documents folder (enable file sharing so it shows in the Files app). Toggle via checkbox or `set.record`; on start request a key frame. Recording continues even if the network sink is down.
