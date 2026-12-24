# Permissions and declarations

## Permissions the app asks for, and why (use these words in the Console)
| Permission | Reason |
|---|---|
| Camera | Captures the live video that is streamed or recorded. |
| Microphone (RECORD_AUDIO) | Captures live audio for the stream or recording. Can be switched off. |
| Internet / network state / Wi-Fi state / change network state | Sends the stream to OBS or a streaming platform and chooses between Wi-Fi and mobile data. |
| Foreground service + camera + microphone types | Keeps a live stream or recording running when the screen turns off or the user switches apps. A notification is always shown. |
| Wake lock | Stops the phone sleeping in the middle of a live broadcast. |
| Notifications | Shows the "Streaming / Recording" notification with a Stop button. |
| Modify audio settings / Bluetooth connect | Only when the user chooses a Bluetooth or external microphone. |
| Local network access (Android 17+) | Lets the user's own PC on the same Wi-Fi connect to the phone for OBS. |

## Foreground service declaration (Console: App content -> Foreground service permissions)
- **Type: Camera** and **Type: Microphone**
- **Use case:** "The user starts a live stream or recording. It must continue when the screen is off or the app is in the background; otherwise the broadcast would stop. The service runs only while the user is streaming/recording and shows a persistent notification with a Stop button."
- **Demo video** (Google asks for a short screen recording, upload to YouTube as *unlisted* and paste the link). Record yourself doing this:
  1. Open the app, tap START STREAMING (or RECORD).
  2. Show the notification in the notification shade.
  3. Press the Home button, wait 10 seconds, show the notification is still there and the timer is running.
  4. Return to the app and tap STOP STREAMING.

## Other App content forms
- **Ads:** No ads.
- **Target audience:** 18 and over (avoids the Families programme rules).
- **Content rating questionnaire:** the app contains no violence, sexual content, gambling or user-to-user chat. Note that users can broadcast video to third-party platforms - answer the questions about "user-generated content / sharing" honestly in the wizard.
- **News app / COVID / government:** No.
- **Financial features / health features:** No.

## Added in 0.10 - 0.13

- FOREGROUND_SERVICE_DATA_SYNC: keeps a video upload running when the user leaves the app (foreground service type "dataSync"). Declare it in Play Console > App content > Foreground service permissions: "Uploading a video the user chose to YouTube or Facebook."
- USB host (optional feature): lets the app use USB cameras and capture cards. Marked not required, so phones without USB host can still install.
- Storage permissions requested by the USB camera library are removed in the manifest.
- Google sign-in (YouTube scope) and Facebook login: both need their own review before ordinary users can use them. See OAUTH_SETUP_FOR_PLAY.md.
