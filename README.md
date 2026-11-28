# FindMyCat Android

Native Kotlin/Android Views client. Minimum Android 8.0 (API 26).

## Current scope

Ticket 01 implements secure cloud setup, sign-in, saved-session validation,
and authenticated Home with account tracker names and string IDs. Home loads
both devices and positions. There is no sample data or authentication bypass.
Map/live updates and account-device changes belong to the next tickets.

## Configure and use

1. Open the app. Enter your cloud HTTPS origin, such as
   `https://tracker.example.org`. Use a valid server certificate. Paths, query
   strings, fragments and embedded credentials are rejected.
2. Sign in with your service email and password. The app submits form data to
   `/api/session`. It loads `/api/devices` and `/api/positions` only after
   authentication succeeds.
3. On restart, the app validates the saved cookie with `GET /api/session`
   before loading account data. Use Refresh to validate and reload. A failed
   request has a visible error. Retry saved session retries validation.
4. Change endpoint returns to setup. A different origin clears the old account
   and cookies. Native Back cancels setup without changing the saved endpoint.

The service must return a positive numeric account `id`, a session cookie,
device objects with numeric `id`, string `name` and string `uniqueId`, and
position objects with numeric `id` and `deviceId`. Optional position values
can be absent. Leading zeros in `uniqueId` are retained.

## Security

The password is transient. It is not stored or logged. The password field is
excluded from Activity state and autofill, and is cleared on submit/background.
Screenshots are disabled. Android Keystore AES-256-GCM encrypts the private,
atomic session record in `noBackupFilesDir`. That record contains the endpoint,
email, account ID and cookies. Backups and Android 12+ data extraction are
disabled. Storage/parse failures fail closed. Configuration can be entered again.

Production accepts HTTPS only. No build type enables cleartext or bypasses
authentication. All automatic HTTP redirects are disabled, so credentials cannot
follow a redirect to another origin. A service must use its final HTTPS origin.
Cookies are restricted to that origin, cookie path/security rules and the
validated account ID. A new sign-in clears the previous account's cookies.

## Build and test

Use JDK 17, Android SDK platform 35 and build tools 35.0.0. Set `JAVA_HOME`,
`ANDROID_HOME` and a private `GRADLE_USER_HOME`. The checked-in wrapper pins
Gradle 8.7 and its SHA-256. AGP 8.6.1 and Kotlin 1.9.25 are pinned in the build.

    ./gradlew testDebugUnitTest testReleaseUnitTest lintDebug lintRelease build

The build limits Gradle to one worker, 768 MiB JVM heap and 640 MiB test heap.
Do not run parallel Gradle builds in the constrained worker environment.
The debug APK is signed for local installation. The release APK is unsigned;
distribution signing remains a separate delivery step.

Tests use real MockWebServer HTTP exchanges and Robolectric Android runtimes.
Only test code explicitly injects loopback HTTP and an AES key at the OS
keystore boundary. Tests do not replace the cloud client or Activity methods.
They check form encoding, restart, cookie/account/origin isolation, bootstrap
ordering, error paths, tamper rejection, UI flow and password state.

Local checks do not prove production-service access, physical-device Keystore
behavior, Android network-policy enforcement, emulator execution or tracker
hardware behavior. No production host or credentials have been supplied.
