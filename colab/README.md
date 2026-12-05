# PureVideo Colab backend

1. Open `PureVideo_Colab_ngrok.ipynb` in Google Colab.
2. Run the startup cell and paste your ngrok Authtoken when prompted.
3. Open the HTTPS URL printed by ngrok.
4. Upload an audio/video file or submit a publicly downloadable URL.

The Colab runtime must remain active. The URL changes when a new ngrok tunnel is created. Demucs `htdemucs` extracts the vocal stem; separation is imperfect and environmental sounds may be reduced or removed. URL downloads depend on the source site's access rules and supported formats; DRM/login restrictions are not bypassed. The video stream is copied without re-encoding when possible; audio is encoded as AAC. Audio-only output is MP3.
