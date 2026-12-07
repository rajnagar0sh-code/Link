# FolioDesk Latest APK & Build Downloads

Because Google AI Studio's code file explorer flags large (~59 MB) binary `.apk` files in red and blocks downloading them directly from workspace folders, the compiled APK is delivered through two reliable channels:

## Option 1 — Download Directly in Google AI Studio (Instant)
1. Click the **Settings / Export** menu in the top bar of Google AI Studio.
2. Select **Build / Download APK** (or **Export**) to download the compiled debug APK (`0.3.2.1-dev`, `versionCode 10`) directly to your device.

## Option 2 — Automatic GitHub Rolling Release (`latest`)
This repository includes `.github/workflows/latest-build-release.yml`:
1. Click the **GitHub / Push** button in Google AI Studio to push these latest changes to your linked GitHub repository (any branch triggers the workflow).
2. GitHub Actions automatically builds `foliodesk-0.3.2.1-dev-vc10-debug.apk`, mirrors it as `foliodesk-latest-debug.apk`, packages `foliodesk-latest-source.zip`, and removes the previous release's files (unless manually dispatched with `keep_previous_files = true`).
3. Download directly from your GitHub repository (replace `<YOUR_USERNAME>/<YOUR_REPO>`):
   - **Latest Release Page:** `https://github.com/<YOUR_USERNAME>/<YOUR_REPO>/releases/tag/latest`
   - **Direct Latest APK:** `https://github.com/<YOUR_USERNAME>/<YOUR_REPO>/releases/download/latest/foliodesk-latest-debug.apk`
   - **Direct Latest Source ZIP:** `https://github.com/<YOUR_USERNAME>/<YOUR_REPO>/releases/download/latest/foliodesk-latest-source.zip`
   - **GitHub Actions Artifacts (backup):** `https://github.com/<YOUR_USERNAME>/<YOUR_REPO>/actions/workflows/latest-build-release.yml`
