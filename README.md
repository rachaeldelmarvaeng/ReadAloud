# Read Aloud

An Android app that reads study PDFs aloud, one sentence at a time, with the current sentence highlighted.

- Open a PDF with the **Open PDF** button, or choose **Open with → Read Aloud** / **Share → Read Aloud** from the Files app.
- Play and pause, change the speed, voice and text size, jump between sentences and pages, or tap a sentence to read from there.
- Your place in each file is saved on the phone. PDFs never leave the device.
- Speech uses the phone's own text-to-speech voices (Settings → Accessibility → Text-to-speech output to add more).

## Install

Every push to `main` builds the app on GitHub. On your phone, open the **latest** release and download `ReadAloud.apk`, then open it to install or update.

## How it is built

- `app/src/main/assets/www/` holds the reader page (HTML, plus a local copy of pdf.js 3.11.174).
- `MainActivity.kt` shows that page in a WebView and connects it to Android's text-to-speech, the file picker, and "Open with".
- The signing key in `keystore/` is fixed so new builds install as updates. Personal use only.
