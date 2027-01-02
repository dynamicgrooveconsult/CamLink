# Data safety form - suggested answers

Google's form asks what data the app **collects** (sends off the phone to the developer or a third party) and whether it is shared. Answer in the Console wizard with the points below. Where the wizard's own help text disagrees with this page, follow the Console.

**Does the app collect or share any of the required user data types?** Yes (see below) - because the app sends the camera and microphone feed over the network at the user's request.

| Data type | Collected? | Why | Shared with third parties? |
|---|---|---|---|
| Photos and videos (live camera feed) | Yes - sent off the phone only when the user starts streaming, to the destination the user chose | App functionality | Only to the destination the user selects (their own PC, or YouTube/Facebook/etc.). Not shared with us. |
| Audio (microphone) | Yes - same as above | App functionality | Same as above |
| Personal info, financial info, health, location, contacts, messages, web history, device IDs, app activity | No | - | - |

- **Is all data encrypted in transit?** Mostly. Streams to platforms use RTMPS where the platform offers it; streams to your own PC on the local network use TCP/SRT which may be unencrypted. Answer **No** to "all data is encrypted in transit" to be accurate, unless you only use RTMPS/SRT with a passphrase.
- **Can users request data deletion?** The app keeps no data on our servers. Say so; users clear data by uninstalling / clearing app storage.
- **Data processed ephemerally?** Yes for the live feed.
- **Developer receives data?** No.
- **Privacy policy link:** the public link to `PRIVACY_POLICY.html`.

## Added with YouTube / Facebook sign-in and uploads (0.10 - 0.13)

| Data type | Collected? | Why | Shared? |
|---|---|---|---|
| Name / account name (YouTube channel name, Facebook name, shown in the app) | Stored on the device only, never sent to the developer | App functionality | No |
| Sign-in tokens for YouTube / Facebook | Stored on the device only | App functionality | Sent only to Google / Facebook to perform the action the user asked for |
| Videos picked for upload | Sent from the phone to YouTube / Facebook only when the user starts an upload | App functionality | Only to the platform the user picked |

Answers to give: "Data is encrypted in transit" = Yes. "Users can request deletion" = Yes (sign out removes tokens; uninstall removes everything). The developer does not collect or receive any of this, so "Data collected" can stay No for these rows if you receive nothing on a server; list them as "shared" only if Google's form asks about data sent to the platforms the user chooses.


## Background removal (0.16.0)
- Green screen and AI person cut-out run fully on the device (Google ML Kit selfie segmentation, bundled model). No data collected or shared for these features. Backgrounds picked by the user stay in app storage.
