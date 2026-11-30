# Neon Chat (Android)

Fast, modern, and encrypted Jetpack Compose communication app with real-time WebSocket transport, full WebRTC live voice & video calling, compressed photo & video sharing, voice notes, and unified single-thread messaging.

## 📥 Direct APK Download (v2.0 Latest Build)

Download the latest version 2.0 Android APK directly:

- **Neon Chat APK (v2.0):** [**Download NeonChat.apk**](./download/NeonChat.apk?raw=1) (~59 MB)
- **Join / Unified APK (v2.0):** [**Download Join.apk**](./download/Join.apk?raw=1) (~59 MB)

---

### Key Features in this Build

1. **WebRTC Live Voice & Video Calling**
   - High-definition P2P voice and video calls powered by hardware echo cancellation and noise suppression.
   - Real-time call signaling over WebSocket (`call_invite`, `call_offer`, `call_answer`, `call_ice_candidate`, `call_end`).
   - Picture-in-Picture (PiP) local camera preview, remote full-screen video, speakerphone toggle, camera flip, and microphone mute.

2. **Unified Single-Thread Chat Architecture**
   - All messages, calls, voice notes, and media with the same contact sync seamlessly into a single thread without duplicate chat entries.
   - Recent Calls list accurately records only actual voice/video calls.

3. **Rich Media & Audio Sharing**
   - Send and receive photos, videos, and songs directly within chat bubbles with instant smooth playback.
   - Voice note recording and playback with inline progress.

4. **Instant WebSocket Sync & Receipts**
   - Instant messaging delivery with real-time delivery and seen indicators.
   - Clean account reconnection and session switching without connection stalls.

5. **Custom Adaptive App Icon**
   - Stylized dark forest green rounded-square icon with layered white chat bubbles, interior dots, and "Neon" typography formatted for circular safe zones.

---

## 🚀 GitHub Repository & Releases

- **Download Directory:** The compiled binary is stored at [`download/NeonChat.apk`](./download/NeonChat.apk?raw=1) with browser installation page at [`download/index.html`](./download/index.html).
- **Automated CI/CD:** Push triggers [`.github/workflows/build-apk.yml`](./.github/workflows/build-apk.yml) which executes `gradle :app:exportApkToDownload` and publishes release artifacts.
- **Exporting to GitHub:** In Google AI Studio, use the **Settings menu** (or GitHub sync icon) in the header to push this project directly to your GitHub repository.
