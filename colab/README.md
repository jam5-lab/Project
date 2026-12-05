# PureVideo Colab backend

1. Open `PureVideo_Colab_ngrok.ipynb` in Google Colab.
2. Run the startup cell and paste your ngrok Authtoken when prompted.
3. Open the HTTPS URL printed by ngrok.
4. Upload an audio/video file, or submit a publicly downloadable URL supported by yt-dlp.

## Important source limitations

- YouTube links are intentionally rejected by this version. There is no general, publicly authorized download method that turns other people's YouTube videos into MP4 files for this app. Do not provide YouTube cookies or account credentials.
- Other URL downloads work only when the source makes the media publicly downloadable and does not require bypassing login, DRM, bot checks, or access restrictions.
- If a URL is rejected, download/export the media through a method authorized by its owner or source, then upload the resulting file to PureVideo if you have the right to process it.

The Colab runtime must remain active. The URL changes when a new ngrok tunnel is created. Demucs `htdemucs` extracts the vocal stem; separation is imperfect and environmental sounds may be reduced or removed. The video stream is copied without re-encoding when possible; audio is encoded as AAC. Audio-only output is MP3.
