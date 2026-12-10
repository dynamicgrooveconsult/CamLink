# Groove CamLink on Google Play - start here

Everything for the Play Store is prepared in this folder. You do not need to pay anything until step 4.

## What is ready
| File | What it is |
|---|---|
| `icon-512.png` | App icon for the store (512 x 512) |
| `feature-graphic-1024x500.png` | Banner image the store requires |
| `STORE_LISTING.md` | App name, short and full description, category, release notes - copy and paste |
| `PRIVACY_POLICY.html` | Privacy policy page (Play requires a public web link) |
| `DATA_SAFETY.md` | Answers for the "Data safety" form |
| `PERMISSIONS_AND_DECLARATIONS.md` | Why the app needs the camera, microphone, background service; the demo-video script |
| `SCREENSHOTS.md` | Which 6 screenshots to take on your phone |
| `TESTING_PLAN.md` | The 12-tester / 14-day test Google requires for new personal accounts |
| `../GroovePlayBuild.ps1` | Builds the Play Store file (`.aab`) for you |

## The steps
1. **Build the Play file (free).** Paste the usual update block (GrooveUpdate), then run `GroovePlayBuild.ps1` the same way. It downloads `app-release.aab` into `Downloads\GrooveCamLink-PlayStore`. Open the GitHub run link it prints and look for the line "native libraries ... 16 KB" - if it shows a warning, send me a screenshot and I will fix it before you upload.
2. **Host the privacy policy (free).** Put `PRIVACY_POLICY.html` on any public web page (for example a free GitHub Pages site or Google Sites). You will paste its link in the Play Console.
3. **Take the screenshots** listed in `SCREENSHOTS.md` (needs the real app on your phone).
4. **Create the developer account** at play.google.com/console - one-time fee of US$25 and an identity check. Choose Personal or Organization (Organization needs a business registration number; ask Google's help page which rules apply to you).
5. **Create the app** in the Console, then fill: store listing (`STORE_LISTING.md`), Data safety (`DATA_SAFETY.md`), App content / declarations (`PERMISSIONS_AND_DECLARATIONS.md`), Content rating (answer the questionnaire honestly - there is no violence or adult content in the app itself).
6. **Run the closed test** (`TESTING_PLAN.md`), then apply for production.

## Decisions to make before step 5
- **Package name (decided):** `com.dynamicgroove.camlink`. It becomes permanent once the app is published.
- **Developer name (decided):** Dynamic Groove.
- **Free or paid.** The app can be free now and paid later; a free app can never be turned into a paid one.

## Things worth knowing
- The Play version is **signed differently** from the APK you install by hand. Someone who has the hand-installed version must uninstall it before installing from Play (their saved settings do not carry over).
- Google requires new apps to target Android 16 (API 36). The Play build already does; your hand-installed APK stays on the version you know so nothing changes for you.
- The Play build keeps the same features. Only the build setting and the app icon differ (the app now has its own icon instead of the generic camera icon).
