# PureVideo Cloud API

A CPU-only Demucs htdemucs processing service. The Android app must obtain explicit upload consent and a verified rewarded-ad session before sending a file.

## Endpoints

- `GET /health`: readiness check.
- `POST /api/cloud/session`: creates a 15-minute one-use session and returns an opaque SSV nonce.
- `GET /api/admob/ssv`: AdMob callback. Verifies the untouched signed query using Google's rotating ECDSA public keys, checks this exact ad unit/reward, and rejects transaction replay.
- `GET /api/cloud/session/{session_id}`: reports whether Google SSV has confirmed the reward.
- `POST /api/cloud/process`: accepts a multipart file only after the session is server-verified; consumes the entitlement atomically and returns MP4/MP3.

Firestore is required for durable session state and transaction replay protection. Set Application Default Credentials for a service account with Firestore access. Do not replace Firestore with process memory in production: Cloud Run may route requests to different instances.

## Deploy to Cloud Run

1. Create a Google Cloud project, enable billing, Cloud Run, Artifact Registry and Firestore.
2. Create a Firestore database in Native mode.
3. Create a runtime service account with Firestore read/write access.
4. Build and deploy this directory as a Cloud Run service with 4 vCPU, at least 8 GiB memory, request timeout 3600 seconds, and max instances initially limited to 1. Demucs downloads model weights on first use; expect a large image and cold start.
5. Set the AdMob rewarded ad unit's Server-side verification callback URL to:
   `https://YOUR_CLOUD_RUN_HOST/api/admob/ssv`
6. Verify and save the callback URL in AdMob.
7. Set Android Gradle property `CLOUD_API_BASE_URL` to the deployed HTTPS origin and rebuild.

Cloud processing is not free to operate: CPU, memory, network egress, storage and Firestore can incur charges. Rewarded-ad revenue is not guaranteed to cover costs. Configure budget alerts and quotas before making the endpoint public.

## Security

- The app's client reward callback is never trusted by this API.
- Only a valid Google ECDSA SSV callback for the configured ad unit, reward item and amount unlocks one upload.
- Sessions expire after 15 minutes and each reward is single-use.
- Files are size-limited and removed after response completion or failure.
- Do not store user media or expose this service without a published privacy notice and operational monitoring.
