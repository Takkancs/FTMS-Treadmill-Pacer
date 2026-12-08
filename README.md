# FTMS Treadmill Pacer (Android)

A native Android Bluetooth Low Energy (BLE) treadmill interval controller built with Kotlin. Connects to any treadmill supporting the standard **Bluetooth Fitness Machine Service (FTMS `0x1826`)**—such as Domyos (RUN500, RUN100E), KingSmith, Horizon, Schwinn, and Mobvoi—and runs inside an Android `connectedDevice` Foreground Service so workouts, speed/incline transitions, voice cues, and alerts keep working reliably in the background while using other apps (like YouTube).

## Features

- **Background-Safe BLE Engine:** Runs a serialized GATT command queue with automatic write-timeout recovery and auto-reconnect inside an Android Foreground Service with a partial CPU wake lock.
- **Custom Workout Creator & Step Editor:** Build your own workouts from scratch, name them, set custom durations (minutes & seconds), speeds, and inclines, reorder steps, duplicate or edit built-in presets, and save everything locally on your device.
- **5-Second Pre-Change Alerts:** Spoken Text-to-Speech (TTS) announcements, dual-tone audio beeps, vibration patterns, and high-priority heads-up notifications before speed or incline jumps.
- **Live Controls & Safety Caps:** Real-time `-0.5 / +0.5 km/h` and `-1.0% / +1.0%` nudges (with optional offset lock across steps), configurable max speed/incline limits, automatic `16.0 km/h` fallback if a console rejects `0x03` invalid parameters, and a one-tap **Emergency Stop**.
- **Built-In Demo Mode:** Test all workouts, timers, and alerts without connecting to hardware.

## Building the APK via GitHub Actions

1. Push this repository to GitHub.
2. Open the **Actions** tab and wait for **Build FTMS Treadmill Pacer APK** to finish.
3. Download **FTMS-Treadmill-Pacer-APK** from **Artifacts**, unzip it, and install `app-debug.apk` on Android 8.0+ (API 26+).
4. Grant **Nearby devices** and **Notifications** permissions, then set the app's battery usage to **Unrestricted** in Android App Info.

### Publishing Public APK Releases

Tag any commit with `v*` (for example `v1.0.0`) to automatically attach `FTMS-Treadmill-Pacer.apk` to a public GitHub Release:

```bash
git tag v1.0.0
git push origin v1.0.0
```
