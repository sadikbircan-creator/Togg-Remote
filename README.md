# Togg Remote

Unofficial, open-source Android companion app for TOGG vehicles. The initial target is **TOGG T10X (2026)**.

> This project is independent and is not affiliated with, endorsed by, or sponsored by TOGG or Trumore. TOGG and Trumore are trademarks of their respective owners.

## Project status

The Android application foundation and GitHub Actions APK build pipeline are in place. The current 0.1.0 screen is a development shell: Trumore sign-in, live vehicle data, and remote climate commands are **not connected yet**. Climate controls remain disabled until the vehicle API integration is implemented and tested.

## Planned features

- Secure Trumore account sign-in
- Automatic vehicle discovery and T10X selection
- Battery state of charge and estimated range
- Remote climate start/stop and target temperature (subject to vehicle/API support)
- Turkish interface
- APK builds published through GitHub Actions and GitHub Releases

## Build an APK

1. Open the **Actions** tab.
2. Select **Android APK**.
3. Run the workflow with **Run workflow**, or push a change to the Android project on main.
4. Open the completed run and download the **Togg-Remote-debug** artifact.

The artifact is a debug APK intended for testing. It is not a signed production release.

## Technical approach

The project uses native Android/Kotlin with Jetpack Compose. The existing [Trumore Connect Home Assistant integration](https://github.com/eruman34/ha-trumore-connect) is being used as a reference for the unofficial Trumore cloud authentication, vehicle telemetry, and remote-climate protocol. Its MIT license is retained in this repository.

No Home Assistant server is required by the planned Android app. The phone will communicate with Trumore cloud services directly.

## Security and compatibility

- Never publish Trumore passwords, access tokens, refresh tokens, VINs, or personal vehicle data in issues, logs, screenshots, or commits.
- Credentials and tokens must be protected with Android's secure storage mechanisms; they must not be stored as plaintext.
- The Trumore interfaces used by the reference integration are private and undocumented. TOGG may change or restrict them at any time.
- T10X / TruOS 2.2.0 compatibility and remote climate operation must be verified on a real vehicle before being described as working.
- Remote climate operation may be delayed or unavailable while the vehicle is deeply asleep.

## License

MIT. See [LICENSE](LICENSE). This license does not grant rights to TOGG or Trumore names, logos, or trademarks.
