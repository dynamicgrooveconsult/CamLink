# One-time Google setup for YouTube sign-in (free, ~15 minutes, do it on a computer)

1. Go to https://console.cloud.google.com and sign in with the Google account that owns your YouTube channel.
2. Top bar > project list > NEW PROJECT. Name: Groove CamLink. Create, then make sure it is selected.
3. Menu > APIs & Services > Library. Search "YouTube Data API v3" > ENABLE.
4. Menu > APIs & Services > OAuth consent screen (or "Google Auth Platform").
   - App name: Groove CamLink. Support email + developer email: your Gmail.
   - Audience / User type: External. Leave it in TESTING.
   - Test users > ADD USERS > add your Gmail (and any other account you will sign in with). Save.
   - Data access / Scopes: add ".../auth/youtube" if it asks.
5. Menu > APIs & Services > Credentials > CREATE CREDENTIALS > OAuth client ID.
   - Application type: Android
   - Package name: com.dynamicgroove.camlink
   - SHA-1 certificate fingerprint: 88:4A:41:72:EE:5F:30:70:19:45:BA:7F:5F:3A:09:C4:53:58:5E:EC
   - Open "Advanced settings" and switch ON "Enable custom URI scheme". Create.
6. Copy the Client ID (ends with .apps.googleusercontent.com).
7. In the app: Live card > CREATE YOUTUBE LIVE > paste the Client ID > sign in.

Notes
- While the project is in Testing, Google may ask you to sign in again about every 7 days.
- Google shows "unverified app": tap Advanced > Continue. It is your own app.
- Play Store builds are signed by Google with a different key: create a second Android client with that SHA-1 (Play Console > Setup > App signing) and paste that Client ID in the Play version.
