# FindMyCat Android

Native Kotlin/Android Views client. Minimum Android 8.0 (API 26).

## Features

Secure cloud setup, sign-in, saved-session validation, live map and tracker
drawer, device creation/editing/removal, nearby Bluetooth discovery and signal
strength, explicit tracker association, and configured Ping/Lost requests.
There is no sample data or authentication bypass. This is a native Kotlin/Views
port of the iOS app, not a web wrapper.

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
5. Home fits valid known positions once. Later live updates, refresh and Activity
   recreation retain the camera. Select a row or emoji marker to select its
   device ID. Expand or collapse the drawer without covering the whole map.
   My location requests foreground approximate location. Denial leaves cloud
   functions available. Reverse geocoding runs separately from row content.
6. Live updates use the authenticated `/api/socket` connection. Every successful
   connection reloads authoritative devices and positions before showing Live.
   A broken connection retains known data as stale. Consecutive failures retry
   at 1, 2, 4, 8 and 16 seconds, then stop with a Refresh action. Malformed
   updates cannot partially change state or clear a stale warning. Background
   stops the socket, retry, location listener and Home update timer.
7. Add tracker opens nearby discovery. You can also enter the backend tracker ID
   manually when radio access is unavailable. A Bluetooth radio address is not
   the backend ID. Enter the ID from your tracker/backend configuration.
8. Select a tracker to Edit, Remove, Find, Ping, or request Lost mode. Removal
   asks for confirmation. Failed saves keep the form available. A cloud-accepted
   change is distinguished from a subsequent reload failure.
9. Find associates a nearby radio with an account device and shows real dBm
   readings. Existing iOS devices need this explicit association because their
   Apple peripheral hash is not an Android identifier. Associations are scoped
   to the cloud deployment and account. Re-associate if a radio address changes.
   If a pending radio stays hidden after another client removes or renames its
   backend tracker ID, use Reset Bluetooth associations on Home. Confirmation
   clears this account's saved and pending radio associations only. Cloud
   trackers and other accounts stay unchanged. Use Find to associate them again.
10. Remote command settings accepts your Hologram organization and API key.
    Keep the HTTPS service origin unless your deployment requires another.
    Remote configuration is encrypted and scoped to the cloud account. Ping and
    Lost use the existing Hologram UDP request contract. A successful request
    is not proof of delivery to the tracker.

## Map and software notices

Tiles use HTTPS from `tile.openstreetmap.org`. Requests identify FindMyCat and
its project URL. Only viewport tiles are requested, with at most two concurrent
requests. A separate OkHttp HTTP cache retains up to 64 MiB of response bodies
and metadata. Decoded capacity follows the current renderer frame, including
overdraw; it is not a fixed small cache that can evict its own working set. The HTTP cache
honors server Cache-Control, Expires, Age and validators. If a successful tile
response has no freshness metadata, the app supplies a seven-day max-age.
It preserves no-cache and no-store directives. Expired responses use ETag or
Last-Modified conditional requests when available. A 304 response keeps the
cached pixels and updates HTTP metadata. The app checks the cache on foreground
return and at most once per minute for each visible tile. A failed refresh
keeps the current Home's retained pixels; a cold cache can leave the map blank.
Background cancels tile requests. Android can remove cached files under storage
pressure. There is no offline area download. OSM is a best-effort shared service,
not an availability promise.
The map clips polar coordinates to Mercator's display limit. Rows and geocoding
keep the original valid geographic coordinates.

Home shows OpenStreetMap attribution and its copyright link. Notices opens
packaged software/map notices and complete LGPL/GPL/Apache texts. Source URLs
and rebuild/relink instructions are in `app/src/main/assets/THIRD_PARTY_NOTICES.txt`.
Mapsforge and its transitive module notices are retained. This is not a legal
review. Keep these materials with distributed builds. Publication must identify
the exact application source commit. Android provides the emoji font.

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
They check form encoding, restart, cookie/account/origin isolation, bootstrap,
keyed combined updates, malformed updates, recovery, cancellation, native
Home/map state, local raster tile requests, expiry, conditional requests,
304 pixels, HTTP-cache reopen, cancellation, optional data, UI flow
and password state. Home runtime tests and Gradle test tasks have time bounds.

Bluetooth workflow tests use a scripted radio and controlled time. Native BLE
callbacks and real tracker firmware still require physical-device checks.
Remote command tests use a real local HTTP service, not a production API key.

## Deliberate platform limits

- Precise UWB distance/direction is unavailable. The iOS accessory handshake
  uses Apple Nearby Interaction; no Android/FiRa session contract was supplied.
  Find states this limit and does not turn RSSI into invented distance.
- Sound is unavailable. The iOS button does not have an implemented outgoing
  command. No undocumented buzzer payload is sent.
- No background tracking service, account registration, or offline area map
  download is included. Denied Bluetooth/location permissions leave cloud
  account functions usable.

Local checks do not prove production-service access, physical-device Keystore
behavior, Android network-policy enforcement, emulator execution or tracker
hardware behavior. No production host or credentials have been supplied.
Robolectric map-state checks are not proof of physical map/emoji rendering,
gestures, native location delivery or geocoder service availability.
