# BG Data Blocker v2 (Android)

Personal Android local VPN firewall that restricts background internet for all apps while you are inside an app, and automatically pauses when you are on the Home Screen or when the screen is off/locked.

## What's New in v2
- **Auto-Pause on Screen Off / Lock Screen:** Closes the local VPN the instant your screen turns off so ongoing commands, replies, and downloads never lose internet.
- **Auto-Pause on Home Screen:** Detects your launcher automatically and pauses blocking whenever you are not inside any app.
- **Safe Resume on Unlock:** Checks the active foreground app first before re-enabling background blocking so your open app never drops its connection.
- **Custom Adaptive App Icon:** Cleanly cropped and resized for all Android densities.

## Build APK via GitHub Actions
1. Push the contents of this folder to the `main` branch on GitHub.
2. Open the **Actions** tab and wait for **Build APK** to finish with a green tick.
3. Download **bg-data-blocker-apk** from **Artifacts**, extract it, and install `app-debug.apk`.
