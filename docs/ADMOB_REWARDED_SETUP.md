# PureVideo Rewarded Ads Integration

This branch prepares the Android project for Google Mobile Ads (GMA) Next-Gen SDK.

## Current status

- Added the official GMA Next-Gen Android SDK dependency (1.7.0).
- No production ad IDs are committed.
- The app does not yet show ads or gate cloud processing on a reward.
- Cloud processing is not yet wired into the Android app; rewarded ads must not be treated as proof of payment or as permission to upload a file.

## AdMob setup required

1. Register the Android app in the AdMob console: https://admob.google.com/
2. Use package name: `com.purevideo.offline`.
3. Create one ad unit with format **Rewarded**.
4. Supply the AdMob App ID and Rewarded Ad Unit ID through a protected CI secret or local untracked configuration. Never commit production identifiers or secrets to source control.
5. During development, use Google's official GMA Next-Gen test rewarded unit ID: `/21775744923/example/rewarded`. Do not use live ads for development.

## Required runtime flow

1. User explicitly selects Cloud Processing.
2. App explains that the selected file will be uploaded to the cloud and asks for consent.
3. Only after consent, show an optional rewarded ad.
4. Grant a short-lived cloud-processing authorization only from the SDK's reward-earned callback (ideally verified server-side with SSV).
5. Upload only after both consent and reward are confirmed.
6. If the user declines, the ad is unavailable, or verification fails, do not upload; keep local processing available without ads.

## Official documentation

- GMA Next-Gen setup: https://developers.google.com/admob/android/next-gen/quick-start
- Rewarded ads: https://developers.google.com/ad-manager/mobile-ads-sdk/android/next-gen/rewarded
