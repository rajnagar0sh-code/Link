# FolioDesk Latest APK & Build Downloads (GitHub Releases)

This repository includes an automated GitHub Actions workflow at:
`.github/workflows/latest-build-release.yml`

## How It Works
1. Push your latest project changes from AI Studio to your linked GitHub repository (`main` or `master` branch), or trigger **Actions -> Publish Latest APK & Source Build -> Run workflow**.
2. GitHub Actions automatically builds the latest debug APK (`0.3.1-dev`, `versionCode 8`) and packages the latest source ZIP.
3. Previous files on the **`latest`** GitHub Release are automatically removed and replaced with the new build (unless you manually run the workflow with `keep_previous_files = true`).

## Permanent Download Links (replace `<YOUR_USERNAME>/<YOUR_REPO>`)
- **Latest Release Page:** `https://github.com/<YOUR_USERNAME>/<YOUR_REPO>/releases/tag/latest`
- **Direct Latest APK:** `https://github.com/<YOUR_USERNAME>/<YOUR_REPO>/releases/download/latest/foliodesk-latest-debug.apk`
- **Direct Latest Source ZIP:** `https://github.com/<YOUR_USERNAME>/<YOUR_REPO>/releases/download/latest/foliodesk-latest-source.zip`
