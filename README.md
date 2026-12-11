# <img src="branding/app-icon.svg" alt="" width="40" height="40" align="absmiddle" /> Better Mi Fitness Sync

Sync your **Mi Fitness** data to **Health Connect** (Android) or **Apple Health** (iOS): steps, heart rate, sleep, workouts, and more.

## Download

[![Download Android APK](https://img.shields.io/github/v/release/ilyasaftr/better-mi-fitness-sync?label=Download%20APK&logo=android&color=3DDC84)](https://github.com/ilyasaftr/better-mi-fitness-sync/releases/latest/download/BetterMiFitnessSync.apk)
[![Download iOS IPA](https://img.shields.io/github/v/release/ilyasaftr/better-mi-fitness-sync?label=Download%20IPA&logo=apple&color=000000)](https://github.com/ilyasaftr/better-mi-fitness-sync/releases/latest/download/BetterMiFitnessSync.ipa)
[![All releases](https://img.shields.io/github/v/release/ilyasaftr/better-mi-fitness-sync?label=All%20releases&logo=github)](https://github.com/ilyasaftr/better-mi-fitness-sync/releases/latest)

| | Latest build |
|--|--|
| **Android** | [BetterMiFitnessSync.apk](https://github.com/ilyasaftr/better-mi-fitness-sync/releases/latest/download/BetterMiFitnessSync.apk) |
| **iOS** | [BetterMiFitnessSync.ipa](https://github.com/ilyasaftr/better-mi-fitness-sync/releases/latest/download/BetterMiFitnessSync.ipa) |

## Install on Android

1. Download the APK above.
2. Install it (allow **Install unknown apps** if asked).
3. Open the app, grant **Health Connect** access, sign in with your Mi account, then sync.

Needs [Health Connect](https://play.google.com/store/apps/details?id=com.google.android.apps.healthdata) (or the built-in version on newer phones).

## Install on iOS

1. Download the IPA above.
2. Re-sign and install on your iPhone. You need a signing certificate with **HealthKit** enabled, since Apple Health sync is the core feature of the app. A free Apple ID is not enough, because free accounts cannot use HealthKit.
   - If you have a paid Apple Developer account, sign the IPA with your own certificate (e.g. with [Sideloadly](https://sideloadly.io/) or Xcode) and enable HealthKit for the app ID.
   - If you do not have a paid Apple Developer account, you can get a certificate from [RustSign](https://rustsign.com/), starting from £3.99 one-time for a one year certificate. Their certificates include HealthKit, and this is the certificate I use to test the iOS build on a real device. The setup is done on the phone, no computer needed:
     1. Buy a certificate plan on [rustsign.com](https://rustsign.com/) and join their Discord.
     2. Open a ticket, paste your receipt number, and enter your device UDID. Their bot registers your device and delivers your certificate files in the ticket.
     3. In the same ticket, tap one of the installer buttons (Feather, LCSign, or Mango) to install the signing app, already signed with your certificate.
     4. Open the signing app, import your certificate files (.p12 and .mobileprovision) from the zip in your ticket, then sign the Better Mi Fitness Sync IPA and install it.
3. Allow **Health** access, sign in with your Mi account, then sync.

## What it does

- Signs in to your Mi Fitness account
- Syncs steps, heart rate, sleep, SpO₂, weight, workouts (including GPS routes when available), and other metrics
- Writes data to Health Connect or Apple Health
- Optional auto-sync on a schedule
- Keeps login and health data on your device only

## Privacy

- Your Mi login stays on the phone.
- Health data goes from Mi Fitness → your phone’s health app.
- Everything stays on your phone.

## Sponsors

<a href="https://rustsign.com/"><img src="branding/rustsign.png" alt="RustSign" width="40" height="40" align="absmiddle" /></a> Thanks to [RustSign](https://rustsign.com/) for sponsoring the certificate used to test the iOS build on a real device.
