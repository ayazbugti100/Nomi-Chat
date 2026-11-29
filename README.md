# Neon Chat (Android)

Fast, smart, and secure Jetpack Compose messaging app backed by a permanent WebSocket real-time transport, offline auto-queue/reconnect, compressed gallery media, and Gemini AI smart replies.

## Direct APK Download (Chrome)

<p>
  <a href="./download/NeonChat.apk?raw=1" style="color: #1a73e8; font-weight: 600; text-decoration: underline;">
    Download NeonChat.apk directly
  </a>
</p>

- **APK file:** [`download/NeonChat.apk`](./download/NeonChat.apk?raw=1)
- **HTML download page:** [`download/index.html`](./download/index.html)

## Automated GitHub Actions APK Build & Release

Every push to `main` or `master` runs [`.github/workflows/build-apk.yml`](./.github/workflows/build-apk.yml), which:
1. Prepares `.env` from `.env.example`.
2. Builds the Android APK (`gradle :app:exportApkToDownload`) into `download/NeonChat.apk`.
3. Uploads `NeonChat.apk` as a build artifact and attaches it to the `latest` GitHub Release (`releases/latest/download/NeonChat.apk`).
