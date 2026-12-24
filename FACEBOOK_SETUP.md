# One-time Facebook setup (free, ~15 minutes, on a computer)

Facebook lives made by the app go on a PAGE you manage (Facebook no longer allows this for personal profiles).
Facebook also requires the Page/profile to have at least 100 followers and the account to be 60+ days old.

1. Go to https://developers.facebook.com, log in, and register as a developer if asked.
2. My Apps > Create App. Name: Groove CamLink. Choose the use case "Other" / "Business" if asked, and finish.
3. In the app dashboard: Add product / Use case > Facebook Login. Open Facebook Login > Settings and switch ON "Login from Devices". Save.
4. App settings > Advanced > copy the "Client token" (generate it if empty). Also copy the App ID from App settings > Basic.
5. Keep the app in Development mode. You (the admin) can use it without Facebook review.
6. In Groove CamLink: Live card > CREATE FACEBOOK LIVE > paste App ID and Client token > it shows a code > open facebook.com/device, enter the code and approve (tick your Page).

If Facebook says a permission (pages_manage_posts / publish_video) is not allowed, add it under App Review > Permissions and features (admins can use them in Development mode).
