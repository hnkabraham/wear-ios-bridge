# iPhone Bridge for Wear OS

An iOS app and Wear OS companion that keep an already-configured Wear OS watch useful with an iPhone. The bridge uses Bluetooth Low Energy for private app data and Apple's ANCS service for iPhone notifications.

## Status

This repository is a complete core beta, not a claim that iOS can perform factory provisioning for modern Wear OS watches.

- iOS and Wear OS applications are implemented end to end.
- The app protocol uses P-256 ECDH, HKDF-SHA256, AES-256-GCM, and MTU-safe binary framing.
- Notification, health, contact, call-state, Apple Music, icon, reconnect, and persistence paths are wired to real behavior.
- The Wear OS connection runs in a foreground connected-device service when its UI is closed.
- Physical-device validation remains mandatory before distribution. Follow [PAIRING_TEST_PLAN.md](PAIRING_TEST_PLAN.md).

## Platform Boundary

The watch must already be through its factory setup and able to install the companion APK. Google's current [Pixel Watch setup guide](https://support.google.com/googlepixelwatch/answer/12651780) requires a compatible Android phone, and Samsung says [Wear OS Galaxy watches cannot be set up from iOS](https://www.samsung.com/us/support/answer/ANS10003406/).

This project does not emulate Google Play services, an OEM setup companion, or Android account provisioning on iOS. After the bootstrap, routine bridge use is designed to be iPhone-only.

## Supported Features

| Feature | Behavior |
|---|---|
| Secure app bridge | Watch scans for the iPhone's `FFF0` service and establishes an encrypted session |
| iPhone notifications | Watch bonds with the iPhone and subscribes to Apple Notification Center Service |
| Notification actions | Positive and negative ANCS actions are shown when iOS provides them |
| Notification history | Watch mirrors received ANCS metadata to the iOS SwiftData store |
| App icons | System icons are local; optional App Store lookup is off by default |
| Health | Daily step/calorie/distance deltas and heart rate use durable sync IDs and advance only after Apple Health acknowledgement |
| Contacts | Full and incremental contact sync with a bounded 20-contact transport batch |
| Calls | Read-only CallKit state is forwarded; caller identity is normally unavailable to third-party apps |
| Media | Apple Music metadata and public Music controls are synced; arbitrary third-party audio apps are not readable |
| Background operation | CoreBluetooth restoration on iOS and connected-device/health foreground service roles on Wear OS |

## Architecture

```mermaid
flowchart LR
    subgraph iPhone
        IOS["SwiftUI app"]
        BLEP["CoreBluetooth peripheral\nFFF0 / FFF1 / FFF2"]
        HK["HealthKit"]
        DB["SwiftData"]
        MUSIC["System Music Player"]
    end

    subgraph Watch
        SVC["BridgeService"]
        BLEC["BLE central"]
        ANCS["ANCS client"]
        HEALTH["Health Services"]
        STORE["Local contact store"]
    end

    IOS --> BLEP
    BLEP <-->|"encrypted framed messages"| BLEC
    BLEC --> SVC
    ANCS <-->|"bonded Apple service"| iPhone
    HEALTH --> SVC
    SVC --> STORE
    IOS --> HK
    IOS --> DB
    IOS --> MUSIC
```

### BLE Protocol

- Service: `0000FFF0-0000-1000-8000-00805F9B34FB`
- Handshake characteristic: `FFF1`
- Data characteristic: `FFF2`
- Transport trust: Android system bond plus encryption-required GATT access before the app handshake
- Key agreement: P-256 ECDH
- Key derivation: HKDF-SHA256 with protocol-specific salt and info
- Payload encryption: AES-256-GCM with a random 96-bit nonce
- Framing: `WOB1` binary header, 64-bit message ID, 16-bit sequence and frame count
- Structured health data: Protocol Buffers
- Control and presentation messages: encrypted JSON

## Requirements

### iOS

- iOS 17 or later
- Xcode with the iOS 17 SDK or later
- Apple Developer team with HealthKit enabled for device builds
- Physical iPhone for Bluetooth, ANCS, CallKit, and HealthKit validation

### Wear OS

- Wear OS / Android API 30 or later
- Bluetooth LE
- Health Services support for health syncing
- Activity Recognition and body-sensor access; background body-sensor access is requested separately on Wear OS 4/5
- Android SDK 34 and Java 17 for local builds
- A watch that has completed its OEM setup

## Build

### iOS

```bash
xcodebuild \
  -project WearOSoniOS.xcodeproj \
  -scheme WearOSoniOS \
  -destination 'generic/platform=iOS Simulator' \
  CODE_SIGNING_ALLOWED=NO \
  build
```

Open `WearOSoniOS.xcodeproj` in Xcode for a signed physical-device build. Select your team and confirm that the HealthKit capability is present.

### Wear OS

```bash
cd WearOSCompanion
./gradlew testDebugUnitTest assembleDebug
```

The debug APK is written to:

```text
WearOSCompanion/app/build/outputs/apk/debug/app-debug.apk
```

Install it through Android Studio or ADB while the watch is still reachable from an Android development environment.

## Pairing

1. Complete the watch's normal OEM setup and install the Wear OS companion.
2. Launch iPhone Bridge on the iPhone and allow Bluetooth.
3. Launch iPhone Bridge on the watch and tap Reconnect.
4. Confirm the Bluetooth pairing request on both devices.
5. Wait for `Connected securely` on the watch and the live watch dashboard on iPhone.
6. On iPhone, open Settings > Bluetooth > watch info and enable Share System Notifications.
7. Confirm that the watch reports notification sharing enabled.
8. Grant Apple Health, Contacts, and Apple Music access only for features you intend to use.

## Privacy

- There is no project backend, account system, analytics SDK, advertising SDK, or tracking.
- Health, contact, call, and notification data remain between the paired devices and local platform stores.
- Third-party icon lookup is disabled by default. Enabling App Store Icon Lookup sends an app bundle identifier to Apple's public lookup endpoint.
- Wear OS backup is disabled so the local contact subset is not copied into device backup.
- The iOS privacy manifest declares local preferences access and no tracking.

## Public API Limits

- ANCS is read by the watch, not by the iOS app. The user must enable Share System Notifications.
- CallKit exposes call state but generally not the PSTN caller number/name to an unrelated third-party app. The app cannot answer or reject calls.
- [`MPNowPlayingInfoCenter`](https://developer.apple.com/documentation/mediaplayer/mpnowplayinginfocenter) is for media played by the current app. This project instead uses Apple's public [`systemMusicPlayer`](https://developer.apple.com/documentation/mediaplayer/mpmusicplayercontroller/systemmusicplayer), so media integration is limited to the Music app.
- iOS schedules background tasks opportunistically. Continuous app messaging relies primarily on CoreBluetooth restoration.
- Android 14 requires explicit foreground-service types; the watch service starts as `connectedDevice` and adds `health` only after sensor permission is granted. See [Android's foreground-service guidance](https://developer.android.com/about/versions/14/changes/fgs-types-required) and [Wear OS Health Services permissions](https://developer.android.com/health-and-fitness/health-services/permissions).

## Verification

- Swift source-tree type checking: clean
- Swift binary framing smoke test: [main.swift](Tests/BLEFramerSmokeTests/main.swift), covering 0 to 100 KB, MTUs from 20 to 512 bytes, reverse-order reassembly, and rejection of frames beyond the per-message and in-flight bounds
- Swift key exchange smoke test: [main.swift](Tests/KeyExchangeSmokeTests/main.swift), checking the public key format and session key against a vector produced by the Wear OS code
- Kotlin/JUnit framing test: [BleFrameAssemblerTest.kt](WearOSCompanion/app/src/test/java/com/wearosios/companion/ble/BleFrameAssemblerTest.kt)
- Kotlin/JUnit daily health total test: [DailyMetricSyncTest.kt](WearOSCompanion/app/src/test/java/com/wearosios/companion/health/DailyMetricSyncTest.kt)
- End-to-end hardware matrix: [PAIRING_TEST_PLAN.md](PAIRING_TEST_PLAN.md)

Run the standalone Swift framing check with:

```bash
xcrun swiftc -module-cache-path /tmp/WearOSModuleCache \
  WearOSoniOS/Managers/BLEFramer.swift Tests/BLEFramerSmokeTests/main.swift \
  -o /tmp/WearOSBLEFramerTests
/tmp/WearOSBLEFramerTests
```

And the key exchange check with:

```bash
xcrun swiftc -module-cache-path /tmp/WearOSModuleCache \
  WearOSoniOS/Managers/EncryptionManager.swift WearOSoniOS/Utilities/AppLogger.swift \
  Tests/KeyExchangeSmokeTests/main.swift \
  -o /tmp/WearOSKeyExchangeTests
/tmp/WearOSKeyExchangeTests
```

Do not call a release production-ready until the physical pairing matrix, 24-hour reconnect run, notification action checks, HealthKit deduplication checks, and store signing builds pass.

## Contributing

Issues and pull requests are welcome, especially results from the hardware matrix in [PAIRING_TEST_PLAN.md](PAIRING_TEST_PLAN.md) on watches other than the ones already tested. Please don't file reports that name or compare specific competing apps by name — keep discussion focused on this project's own protocol and behavior.

## License

MIT — see [LICENSE](LICENSE).
