# PureVideo Rewarded Ads Integration

## Configured AdMob identifiers

- Android package: `com.purevideo.offline`
- AdMob App ID: `ca-app-pub-5788795477427268~5648279312`
- Production Rewarded Ad Unit ID: `ca-app-pub-5788795477427268/6159928558`
- Google test Rewarded Ad Unit ID: `/21775744923/example/rewarded`

The identifiers are public AdMob configuration values, not account credentials. They are stored as Gradle BuildConfig fields. Debug builds use Google's test ad unit; release builds select the production ad unit.

## Implemented in this branch

- Added GMA Next-Gen Android SDK dependency `1.7.0`.
- Added the AdMob app and rewarded-unit IDs to BuildConfig.
- Added `RewardedAdsManager`, which initializes the SDK on a background thread, loads a rewarded ad only when the caller invokes `loadAfterConsent()`, uses Google's test ad unit in debug builds, and grants its callback only from Google's earned-reward event.
- The manager does not automatically upload files and does not treat an ad reward as upload consent.

## Not yet implemented

- The current Android UI has no cloud-processing choice or separate file-upload consent dialog.
- No cloud processing endpoint/job API is connected to the Android app.
- Reward callbacks are not verified server-side with AdMob Server-Side Verification (SSV).
- Therefore this branch is an SDK/configuration integration, not a released or working cloud-processing feature. Do not call `loadAfterConsent()` until the UI has collected explicit cloud-processing and upload consent. Do not start an upload from the local reward callback alone.

## Required runtime flow before release

1. User explicitly selects Cloud Processing.
2. App explains that the selected file will be uploaded and obtains separate, explicit consent.
3. Only after consent, call `RewardedAdsManager.loadAfterConsent()`.
4. Show the loaded ad only after the user chooses to watch it.
5. Grant a short-lived cloud-job authorization only after the SDK earned-reward callback; validate the reward server-side with SSV and a server-generated nonce before accepting a cloud job.
6. Upload only after both consent and server-validated reward are confirmed.
7. If the user declines, the ad is unavailable, or verification fails, do not upload; local processing remains available without ads.

## Google documentation

- [GMA Next-Gen setup](https://developers.google.com/admob/android/next-gen/quick-start)
- [Rewarded ads: load and show](https://developers.google.com/admob/android/next-gen/rewarded/single-load)
- [Server-side verification](https://developers.google.com/admob/android/next-gen/rewarded)
