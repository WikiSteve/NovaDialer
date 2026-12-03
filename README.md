<div align="center">

# NovaDialer

**Unified SIM (GSM / VoLTE / VoWiFi / CDMA) + SIP VoIP Dialer for Android**

[![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026--35)-3DDC84?logo=android&logoColor=white)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.0%20%2B%20Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Privacy](https://img.shields.io/badge/Telemetry-Zero%20%7C%20No%20GMS-0B57D0)](#privacy--security)
[![Languages](https://img.shields.io/badge/Languages-19%20Locales%20(incl.%20RTL)-success)](#supported-languages)

*One clean Material You dialer for both your cellular SIM cards and your SIP / PBX accounts — with strict fail-closed routing, Pixel-style in-call UI, OLED Pitch Black theme, and zero telemetry.*

</div>

---

## Why NovaDialer?

Most Android users who rely on both cellular SIMs and SIP/VoIP (office PBX, Asterisk/FreePBX, cloud VoIP providers) have to juggle two separate dialers with mismatched UIs and fragmented call histories.

**NovaDialer** merges both worlds into a single modern Jetpack Compose app:

- **One Dialpad, All Lines:** Switch seamlessly between renamed SIM cards (*Personal*, *Work*, etc.) and multiple SIP accounts directly from the dialpad pill.
- **Strict Fail-Closed Routing (`CallRouter`):** Never silently falls back from SIP to SIM or from one SIM to another. If a SIP account is offline/disabled or a SIM is removed, the call is strictly blocked with a clear explanation instead of dialing the wrong line.
- **Configurable Emergency Routing:** By default, emergency numbers (`112`, `911`, etc.) always route over cellular. Need `112`/`911` for a local PBX extension? Turn it off with explicit confirmation — NovaDialer then bypasses Android Telecom on SIP calls so the OS cannot hijack local PBX calls.
- **Google Pixel-Style In-Call Screen:** Unified Material You call UI for both cellular (`InCallService`) and SIP (`LinphoneEngine`), with proximity sensor blanking, DTMF keypad, audio route switcher, hold/swap/conference merge, **Custom Ringback tones**, and **Nothing Glyph** support.
- **Unified Recents + Fast T9:** Merges system cellular call logs and local SIP call logs chronologically with `All / SIM / SIP` filters and pre-indexed multilingual T9 search.
- **OLED Pitch Black (`#000000`) + Material You:** True pitch-black surfaces with dynamic wallpaper accents.
- **Tailscale VPN Mesh Integration:** Automatically detects active Tailscale VPN (`100.64.0.0/10` CGNAT & `*.ts.net` MagicDNS), disables public STUN for direct WireGuard SIP/RTP audio, auto-refreshes SIP registrations on VPN connect, includes a `Tailscale PBX` preset and status card with 1-tap Tailscale launch.
- **Contact Card & Batch Call Log Cleanup:** Tapping a contact opens a rich Contact Card (pick any SIM/SIP line, SMS, Dialpad, Copy, Favorite, recent history); long-pressing in Recents enables multi-select batch deletion for both SIM and SIP logs.
- **16 Built-In Global VoIP Presets:** Local PBX / LAN, Tailscale PBX, Linphone.org, VoIP.ms, Telnyx, Twilio, OnSIP, Callcentric, sipgate, FRITZ!Box, OVHcloud, Zadarma, SIPNET, Mango Office, Brastel 050, plus Custom SIP.

---

## Privacy & Security

- **100% Telemetry Free:** Zero analytics, zero crash-reporting SDKs, zero ads.
- **Zero GMS / Firebase:** `com.google.firebase` and `com.google.android.gms` are excluded at Gradle level; Linphone's optional Firebase service is stripped at manifest merge; `dependenciesInfo` is disabled in APK metadata.
- **Local Encrypted Credentials:** SIP passwords are encrypted on-device with **AndroidKeyStore (AES-256-GCM)** and `android:allowBackup="false"`.
- **Direct Connections:** Cellular calls stay inside Android Telecom; SIP traffic goes directly to your configured SIP server.

---

## Supported Languages (19 Locales, Full RTL Support)

English · Русский · Українська · Беларуская · 日本語 · Español · Deutsch · Lietuvių · Latviešu · Eesti · Suomi · 简体中文 (CN / SG) · 繁體中文 (TW / HK) · עברית (RTL) · فارسی (RTL) · ئۇيغۇرچە (RTL) · العربية (RTL)

---

## Architecture Overview

```text
app/src/main/java/org/novadialer/phone/
├── routing/   CallRouter (pure JVM fail-closed router) & AndroidEmergencyDetector
├── telecom/   NovaInCallService, CellularCallManager (3-layer SIP isolation), VoipConnectionService
├── sip/       LinphoneEngine (liblinphone GPLv3, NAT/rport/STUN, zero GMS)
├── service/   UnifiedCallCoordinator, SipForegroundService, CustomRingbackManager, NothingGlyphManager
├── data/      SimRepository (custom SIM names), SipAccountRepository (AES-256-GCM), UnifiedCallLogRepository
└── ui/        MainActivity, DialpadSheet, LinesAndSettingsSheet, Pixel InCallActivity, Material You + OLED Theme
```

---

## Building from Source

Requirements: **JDK 17**, **Android SDK (API 35)**, **Gradle 8.9**.

```bash
# Run unit, 10k-iteration fuzz, concurrency & 19-locale verification tests
gradle testDebugUnitTest

# Build Debug APK
gradle assembleDebug

# Build R8-minified Release APK
gradle assembleRelease
```

---

## Credits & Open-Source Stack

- Built with **Kotlin**, **Jetpack Compose (Material 3)**, **AndroidX**, and **Android Telecom**.
- SIP/RTP powered by **Linphone SDK (`liblinphone`, GPLv3)**.
- Combines design and telephony ideas from open-source **Fossify Phone** and **LibreDial**.
