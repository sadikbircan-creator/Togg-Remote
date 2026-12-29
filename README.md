# Togg Remote

Unofficial, open-source native Android companion app for TOGG vehicles. Initial target: **2026 TOGG T10X / TruOS 2.2.0**.

> This project is independent and is not affiliated with, endorsed by, or sponsored by TOGG or Trumore. TOGG and Trumore are trademarks of their respective owners.

## Project status — 0.4.2 development build

The Android app now contains the first end-to-end implementation of the cloud connection layer:

- Trumore Keycloak sign-in using the reference project's authorization-code + PKCE flow.
- Access-token refresh and encrypted token storage backed by Android Keystore.
- Vehicle discovery from the Trumore cloud API.
- Vehicle information parsing for battery percentage, estimated range, and software version.
- Experimental remote-climate status and start/stop calls through the Trumore gRPC/HTTP2 gateway, including complete command-stream handling, a 16–28 °C target range, and persisted command cooldowns.
- Turkish Jetpack Compose interface, including a target-temperature selector.

**This is not yet a verified working release.** The private Trumore endpoints and gRPC protocol have been ported from an independent Home Assistant integration. The new Android implementation has not yet been validated with the owner's real T10X. The reference integration reports that climate start may take several minutes to appear in vehicle status and that a failed or uncertain command may require an approximately 10-minute pause before another attempt. The Android app now persists this cooldown across process restarts. The target range is 16–28 °C; while the vehicle reports the climate as active, the temperature control is locked and the selected target is only sent with a later start command. API response formats, login flow, climate command acceptance, and behavior on a sleeping vehicle still require real-vehicle testing. The direct gRPC client does not implement a vehicle wake-up mechanism, so a deeply sleeping vehicle may not respond. Climate controls are explicitly marked experimental in the app; do not assume a command succeeded unless the app reports a completed response and the vehicle state confirms it.

## Build an APK

1. Open the **Actions** tab.
2. Select **Android APK**.
3. Run the workflow with **Run workflow**, or push a change to the Android project on `main`.
4. Open the completed run and download the **Togg-Remote-debug** artifact.

The artifact is a debug APK for testing, not a signed production release. GitHub Actions workflow history: [Android APK](https://github.com/sadikbircan-creator/Togg-Remote/actions/workflows/android-apk.yml).

## Technical approach

The project uses native Android/Kotlin, Jetpack Compose, OkHttp, and gRPC over HTTP/2. The existing [Trumore Connect Home Assistant integration](https://github.com/eruman34/ha-trumore-connect) is used as a reference for the unofficial authentication, vehicle telemetry, and remote-climate protocol. Its MIT license is retained in this repository.

The Android app communicates directly with Trumore cloud services. **No Home Assistant instance, home server, or always-on PC is required.**

## Security and compatibility

- The Trumore password is used only during sign-in and is not saved by the app.
- Access and refresh tokens are encrypted with an AES-GCM key held in Android Keystore.
- Never publish Trumore passwords, tokens, VINs, or personal vehicle data in issues, logs, screenshots, or commits.
- The Trumore interfaces used by the reference integration are private and undocumented. TOGG may change or restrict them at any time.
- T10X / TruOS 2.2.0 compatibility and remote climate operation must be verified on a real vehicle before being described as working.
- A deeply sleeping vehicle may not accept direct gRPC commands. This app does not implement the official Trumore app's possible wake-up path, and commands are not automatically retried. For a planned pre-departure climate run while parked, use the vehicle's built-in trip/departure schedule if available.

## License

MIT. See [LICENSE](LICENSE). This license does not grant rights to TOGG or Trumore names, logos, or trademarks.
