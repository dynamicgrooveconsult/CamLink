# Making YouTube and Facebook sign-in work for the public (Play build)

Today every user would have to create their own Google / Facebook project. For the Play version YOU register once, and the app carries your IDs.

## Steps
1. Google Cloud project "Groove CamLink" (the one you already made) > OAuth consent screen > fill app name, support email, logo, home page, privacy policy link (host play/PRIVACY_POLICY.html on a public website you own), authorized domain. Add the scope .../auth/youtube. Click "Publish app" and submit for verification (Google asks for a short demo video of the sign-in and what each permission is used for).
2. Create TWO Android OAuth clients in Credentials: one with your sideload SHA-1 (already done) and one with the Play App Signing SHA-1 (Play Console > Setup > App signing > "App signing key certificate"). Turn on "Enable custom URI scheme" for both. Note: a Client ID is tied to one SHA-1, so build the Play version with the Play client's ID.
3. YouTube API Services compliance audit: until Google audits the project, videos uploaded through the API are forced Private and there is a small daily quota. Request the audit (YouTube API Services - Audit and Quota Extension form) once the app is live.
4. Facebook developer app: add your privacy policy URL, app icon, category, switch to Live mode. Request advanced access / App Review for pages_show_list, pages_manage_posts and publish_video, with a screencast. Business verification may be required.
5. Put the IDs in android/app/src/main/res/values/config.xml (yt_client_id, fb_app_id, fb_client_token), then run GroovePlayBuild.ps1. Users then see only "Connect" - no setup screen.

## What stays manual for users
Instagram and TikTok do not allow apps to start lives or upload for you. The app shares to their apps or uses stream keys.

Timelines (Google verification, YouTube audit, Facebook review) are set by those companies and can take days to weeks.
