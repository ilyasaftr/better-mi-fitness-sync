<p align="center">
  <img src="branding/banner.png" alt="Better Mi Fitness Sync" width="100%" />
</p>

<h1 align="center">Better Mi Fitness Sync</h1>

**Better Mi Fitness Sync** syncs your Mi Fitness data from Xiaomi Mi Band, Mi Watch, and Redmi Watch to **Health Connect** on Android or **Apple Health** on iOS: steps, heart rate, sleep, workouts, and more.

## 📥 Download

[![Download Android APK](https://img.shields.io/github/v/release/ilyasaftr/better-mi-fitness-sync?label=Download%20APK&logo=android&color=3DDC84)](https://github.com/ilyasaftr/better-mi-fitness-sync/releases/latest/download/BetterMiFitnessSync.apk)
[![Download iOS IPA](https://img.shields.io/github/v/release/ilyasaftr/better-mi-fitness-sync?label=Download%20IPA&logo=apple&color=000000)](https://github.com/ilyasaftr/better-mi-fitness-sync/releases/latest/download/BetterMiFitnessSync.ipa)
[![Get it on Obtainium](https://img.shields.io/badge/Obtainium-Add%20app-blue)](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/ilyasaftr/better-mi-fitness-sync)
[![Get it on Uptodown](https://img.shields.io/badge/Uptodown-Get%20app-00a6c8)](https://better-mi-fitness-sync.en.uptodown.com/android)
[![All releases](https://img.shields.io/github/v/release/ilyasaftr/better-mi-fitness-sync?label=All%20releases&logo=github)](https://github.com/ilyasaftr/better-mi-fitness-sync/releases/latest)

| | Latest build |
|--|--|
| **Android** | [BetterMiFitnessSync.apk](https://github.com/ilyasaftr/better-mi-fitness-sync/releases/latest/download/BetterMiFitnessSync.apk) |
| **iOS** | [BetterMiFitnessSync.ipa](https://github.com/ilyasaftr/better-mi-fitness-sync/releases/latest/download/BetterMiFitnessSync.ipa) |

## 🤖 Install on Android

1. Download the APK above.
2. Install it (allow **Install unknown apps** if asked).
3. Open the app, grant **Health Connect** access, sign in with your Mi account, then sync.

Needs [Health Connect](https://play.google.com/store/apps/details?id=com.google.android.apps.healthdata) (or the built-in version on newer phones).

## 🍎 Install on iOS

1. Download the IPA above.
2. Re-sign and install on your iPhone. You need a certificate with **HealthKit** enabled, since Apple Health sync is the core feature of the app. A free Apple ID cannot use HealthKit.
   - **Paid Apple Developer account:** enable HealthKit for the app ID in the Apple Developer portal, then sign and install the IPA with your own certificate using [AltStore](https://altstore.io/), [SideStore](https://sidestore.io/), or Xcode. Signing lasts one year.
   - **No developer account:** get a certificate from [RustSign](https://rustsign.com/), starting from £4.56 one-time for one year. Their certificates include HealthKit. Setup is on the phone, no computer needed:
     1. Buy a plan on [rustsign.com](https://rustsign.com/) and join their Discord.
     2. Open a ticket, paste your receipt number, and enter your UDID. Their bot delivers your certificate in the ticket.
     3. Tap one of the signing app links in the ticket (Feather, LCSign, or Mango). The app installs signed with your certificate, and the certificate is already imported, so there is nothing to set up.
     4. In the signing app, sign and install the Better Mi Fitness Sync IPA.
     5. Enable Developer Mode if iOS asks (Settings > Privacy & Security > Developer Mode). This is a one-time setting.
3. Allow **Health** access, sign in with your Mi account, then sync.

## ✨ Features

- **Metrics:** steps, distance, calories, heart rate (including resting heart rate and HRV), sleep with stages, SpO₂, weight, and workouts with GPS routes when available
- **Destinations:** Health Connect on Android, Apple Health on iOS
- **Auto-sync:** optional scheduled sync in the background; the sync range is configurable for manual sync
- **Languages:** 65 languages, follows your phone's language

## 🔒 Privacy

- Your Mi account password is stored only on your phone, in encrypted storage. Your Mi session tokens are stored only on your phone, in the app's data store, without app-level encryption. They are never sent anywhere except to Mi Fitness itself.
- Health data normally moves from Mi Fitness to your phone's health app. The latest weight and supported composition values can also sync back to Mi Fitness. No data is sent to any other server, and there is no analytics or tracking in the app.

## ❤️ Sponsors

<p align="center">
  <a href="https://rustsign.com/"><img src="branding/rustsign.png" alt="RustSign" width="80" height="80" /></a>
  <br />
  <a href="https://rustsign.com/"><b>RustSign</b></a>
  <br />
  Certificate sponsor for testing the iOS build on a real device.
</p>

This project is tested with BrowserStack.
