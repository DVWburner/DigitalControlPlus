# Changelog

All notable changes to **Digital Control+** (`gen5w.digitalcontrol`) are documented in this file.

## [1.1.6] - 2026-12-02

### Added
- **Default Community Remote Server (`https://remote.ioniqthemes.com`):**
  - Pre-configured `https://remote.ioniqthemes.com` as the out-of-the-box remote server in the Gen5W car app (`EditionConfig` / `TrustVault`) so new installs get remote Wi-Fi access immediately after Bluetooth pairing, while still allowing users to switch to any self-hosted server or disable Wi-Fi explicitly.
- **Passive `IVRListener` Tailgate Telemetry (`DirectCarServiceBridge`):**
  - Monitors live `PTGOpnClsState` and `PTGAntiPinchSnsr` callbacks on `com.hkmc.vr` with zero extra CAN TX.

### Changed
- **Android Companion App Connection Status Colors (`PhoneMainActivity`, `PhoneRemoteClient`):**
  - **Green** now indicates the car is connected via either Bluetooth or Wi-Fi (both the top status box and Wi-Fi pill).
  - **Blue** on the Wi-Fi pill / status box now indicates the phone can reach the remote server while the car is not currently checked in.
  - **Dark** on the Wi-Fi pill / status box now indicates the phone itself cannot reach the remote server (or Wi-Fi mode is turned off).
- **Back Hatch Controls (Car App, Android Phone App, iOS Phone App):**
  - Removed the **Close Hatch** button from all apps (confirmed on hardware that vehicles without capacitive pinch strips, `PTGAntiPinchSnsr != 1`, block AVN-originated CAN close at the PTG ECU).
  - Added an explicit confirmation warning on **Open Hatch** across the Car, Android, and iOS apps notifying the user that the app cannot close the hatch afterward and it must be closed using the tailgate button, dash button, or key fob.
- **Manual-Only USB Diagnostics Export (`PowerDiagRecorder`):**
  - Disabled automatic USB stick auto-dumping on insertion while keeping the manual **Export Diagnostics to USB** button in the in-car app.

## [1.1.4] - 2026-12-02

### Added
- **Automatic Remote Server Mode & Bluetooth Sync** (Android, iOS, & Gen5W Car App):
  - Removed upfront Bearer Token / account login prompts in favor of automatic server discovery via `/api/v1/health`.
  - Connects automatically to Open Community servers with zero prompts, and prompts for a Server Password only when a Private server requires one (`requiresPassword: true`).
  - Bidirectional Bluetooth server sync automatically mirrors the configured remote server URL and password between the paired phone and head unit.
  - Added `401` retry backoff and immediate `404 CAR_NOT_REGISTERED` self-healing re-registration.
- **Root-Level Head-Unit Power & Sleep Flight Recorder (`PowerDiagRecorder`)**:
  - Records continuous chronological Binder, MICOM `AccStatus`, `IGN`, `IG3`, wakelock, and network diagnostics to `/data/nemesis/digital-control/power-flight-recorder.log` alongside milestone system snapshots.
  - Supports automatic export to inserted USB drives (`<USB>/DigitalControlLogs/`), manual in-car USB export, and Bluetooth download from the Android phone app.

### Fixed
- **Post-Bluelink-Climate Head-Unit Sleep / 12V Battery Drain (`DirectCarServiceBridge`)**:
  - Fixed cached stale `IHEVService` `VCU_RDY = 1` remaining latched after key-off (`IGN = 0`, `AccStatus = ADM(2) / DELAYMODE(6)`), which previously skipped IG3 teardown, kept `datcVr = 1` (`IDATCService.setVRActivity(true)`), and kept firing periodic `IClusterService.requestBatteryInfoReq()` CAN frames.
  - Guaranteed `stopBluelinkRemoteClimate()` runs the full OEM IG3 & TMU release sequence (`setTmuRdy(0)` → `reqEVIG3Change(false)` → `sendIG3RlyMode(0)` → `requestTMUIG3DrvState(0)` + post-IG3 `setTmuRdy(0)` follow-up sweeps to clear `setTmuRdy(1)` asserted by stock `TAppEV3`).
  - Handled `getIG3RlyMode()` returning `8` (and any positive non-zero mode) on E-GMP vehicles.
- **Remote Relay Active-Network Detection (`CarRemoteRelayWorker`)**:
  - Restored active-network polling over `rmnet*` / `bnep*` / `bt-pan*` / `usb*` / `eth*` and connected `ConnectivityManager` routes while still ignoring local-only Wireless AA/CarPlay SoftAP `wlan0` (`192.168.0.1`) when no upstream internet route is active.
- **USB Diagnostic Auto-Export (`PowerDiagRecorder`)**:
  - Scoped NEMESIS installer-stick suppression to the first 75 seconds of cold boot so re-inserting the same USB stick after testing exports logs automatically.

## [1.1.0] - 2026-11-23

### Changed
- **100% Standalone NEMESIS Package (Zero HMG-API Dependency):**
  - Migrated `gen5w.digitalcontrol` to run its root `ControlDaemon` directly via NEMESIS `svcmgr` with direct Binder/AIDL vehicle controls and telemetry (`IBCMService`, `IDATCService`, `IHEVService`, `IVRService`, `ITM_HSCANService`, `IUSMService`, `IClusterService`).
  - Removed all `hmgapi.*` code and runtime dependencies while preserving seamless in-place migration from prior HMG-API-wrapped installs.

## [1.0.0] - 2026-11-23

### Added
- Initial public release of **Digital Control+** for NEMESIS-equipped Gen5W head units, Android companion app, and iOS SwiftUI companion app with end-to-end encrypted Bluetooth & remote relay support.
