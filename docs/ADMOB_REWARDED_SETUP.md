# PureVideo AdMob Rewarded + Cloud Processing

## AdMob configuration

- Android package: `com.purevideo.offline`
- App ID: `ca-app-pub-5788795477427268~5648279312`
- Production Rewarded Ad Unit ID: `ca-app-pub-5788795477427268/6159928558`
- Google test Rewarded Ad Unit ID: `/21775744923/example/rewarded`
- Reward configured in AdMob: amount `1`, item `Reward`.

These identifiers are public app configuration, not account credentials. Gradle uses the official Google test ad unit for debug builds and the production unit for release builds.

## Implemented in this branch

- GMA Next-Gen SDK 1.7.0 initialization and rewarded-ad load/show flow.
- A separate cloud-processing screen with explicit upload-consent dialog.
- The backend creates a short-lived session and nonce before an ad is requested.
- Android attaches the nonce to Google's signed SSV callback.
- Android waits for the backend to validate Google's signature before opening the upload stream.
- Backend verifies ECDSA signatures with Google's rotating public keys, checks this ad unit and reward configuration, blocks transaction replay, and grants a one-use 15-minute entitlement in Firestore.
- The backend processes media with Demucs htdemucs on CPU and returns MP4/MP3.
- Cloud results are saved to the device's Downloads/PureVideo folder.
- Local processing remains separate, free, and ad-free.

## Required deployment steps

1. Follow [cloud_service/README.md](../cloud_service/README.md) to create Google Cloud resources and deploy the API to Cloud Run.
2. Set the Android Gradle property `CLOUD_API_BASE_URL` to the deployed HTTPS origin when building the APK. It is blank by default, so the cloud screen remains disabled until a real endpoint is configured.
3. In AdMob, open the Rewarded ad unit's advanced settings and enable Server-side verification.
4. Set the callback URL to `https://YOUR_CLOUD_RUN_HOST/api/admob/ssv`, verify it in AdMob, and save.
5. Build and test the debug APK with Google's test ad unit. Test SSV with AdMob's SSV test tool before using live ads.
6. Only after end-to-end tests pass should the release APK use the production ad unit and deployed endpoint.

## Safety and privacy guarantees

- No local file is uploaded merely by selecting it.
- No file bytes are opened for upload before the user explicitly agrees to cloud processing and upload.
- The SDK's client-side reward callback does not authorize upload. The backend must receive and verify Google's signed SSV callback first.
- If the user cancels, the ad fails, the reward is not verified, or the cloud endpoint is unavailable, the app does not upload the file. Local processing remains available.
- The backend stores temporary media only for processing and removes it after completion/failure. Firestore stores short-lived session state and transaction IDs for replay protection.
- Cloud hosting has real CPU, memory, network and database costs. Rewarded-ad revenue is variable and is not guaranteed to cover them.

## Current release status

The code and CI configuration are in this branch and PR #18. The cloud service is **not deployed**, the AdMob SSV callback URL is **not yet configured**, and no release APK has been built or device-tested from this integration. Do not publish as a working cloud feature until those deployment and verification steps are complete.
