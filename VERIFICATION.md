# Verification and delivery

## Verified source

Application and test candidate: `cef1f56956ccbb647b5cbb7ec357dee9498632c2`.
Candidate tree: `774b6c8aed777ca8ced91522f64b2bc8245c9290`.
This report is a later documentation-only change. It does not change the verified application, tests, or build configuration.

The iOS reference remained unchanged at `5c7c1bfbe03e727449bf5e94876f447e21fd92bb`.

## Executed checks

The final run used JDK 17, platform/build tools 35, the checked-in Gradle wrapper, one build worker, and isolated test-class JVMs:

    ./gradlew --rerun-tasks testDebugUnitTest testReleaseUnitTest lintDebug lintRelease build --info

Result: `BUILD SUCCESSFUL in 14m 42s`. All 107 actionable tasks executed.

- Debug: 143 tests in 21 suites; zero failures, errors, or skipped tests.
- Release: 143 tests in 21 suites; zero failures, errors, or skipped tests.
- Each variant includes all six native `ViewportRasterTest` cases: large, small/resize, and failed refresh on API 26 and API 28. The XML testcase names include the `[26]` variants.
- Both lint reports contain zero errors/fatal issues and 29 warnings. Warnings concern English text/resources, programmatic View constructors, unused resources, and an API-gated manifest attribute. They are not suppressed as part of this delivery.
- The Android build-tools `apksigner verify --verbose` command verifies the debug APK using signature scheme v2.
- `aapt2 dump badging` identifies `com.findmycat.app`, version `0.1`, minimum API 26 and target API 35, with the launchable `MainActivity` and FindMyCat icon.

Tests exercise real local HTTP/WebSocket exchanges, public Activity controls and lifecycle transitions, native map raster pixels, cache behavior, encrypted persistence, account isolation, device mutations, operation recovery, configured command requests, and a scripted Bluetooth boundary. They do not use a production service or tracker.

## Build artifacts

Debug APK, signed for local installation:

    app/build/outputs/apk/debug/app-debug.apk
    SHA-256: 73264fa3da6774e1bf92e2335c56edcad8201e984a67dc41ab3f791dbdae7675

Unsigned release APK, requiring distribution signing before installation:

    app/build/outputs/apk/release/app-release-unsigned.apk
    SHA-256: 0ab1011719a7b6a78ac784b7845a129eeea9f0547ea1cfedec0a28a0292b31c3

Build outputs are ignored by Git. On the delivery host, the APKs and test/lint reports are retained in the primary Android checkout. The raw final command log and test summary are retained under the request workspace `/root/.deku/findmycat-android-port_ios_app-I2MIQ4GSQN6SYB5GEUAL2F5ZV5/evidence/` as `direct-final-resource-check.log` and `direct-final-test-summary.json`.

## Review and recovery

Independent specification and standards reviews identified account-association and lifecycle defects. Corrections include durable accepted-operation bookkeeping, pending association recovery, account-snapshot reconciliation, retained operation notices, expired-session recovery, and an explicit confirmed reset for abandoned radio associations. Follow-up static reviews closed those findings. The final automated checks above exercise the integrated corrections.

Earlier full test attempts did not complete. A native-map fixture cleanup detaches temporary Canvas objects and recycles screenshot Bitmaps. The complete suite then passed. No production deadlock or host out-of-memory root cause is claimed from the earlier incomplete runs.

Deku was used for discovery, planning, and the initial delivery workflow. After its execution was interrupted, work continued directly under the user's explicit instruction. The unfinished pipeline was not falsely advanced to completion. Earlier records and review evidence remain in the request workspace.

## Remaining verification limits

- No physical Android device, tracker, accelerated emulator, or production-service acceptance run was available. Native BLE callbacks, firmware behavior, physical Keystore behavior, native gestures/location/geocoder behavior, and production connectivity need device/service checks.
- Precise UWB distance/direction is unavailable without an Android-compatible accessory session contract. Find uses actual Bluetooth signal strength and does not invent distances.
- Sound is unavailable because the inspected iOS source does not provide an implemented outgoing sound-control contract.
- A successful Ping/Lost API request is not proof that a tracker received it.
- The debug artifact is not a production-signed release. No store publication was performed.

Use the README for configuration and build instructions. Full ASD-STE100 compliance has not been checked.
