# GPS Map Camera (Kotlin / Android Studio)

This version uses **OpenStreetMap tiles through osmdroid** instead of Google Maps SDK. It does not require a Google Maps API key or Google Cloud billing.

## Open and build
1. Extract this folder and open it in Android Studio.
2. Install/use **JDK 17** and Android SDK Platform 35 (Android Studio can install these from SDK Manager).
3. Let Gradle sync. The project-level plugin is Android Gradle Plugin 8.7.3 and the wrapper is configured for Gradle 8.9.
4. Build with **Build > Make Project** or run `./gradlew assembleDebug` (Windows: `gradlew.bat assembleDebug`).
5. The APK, if the build succeeds, will be at `app/build/outputs/apk/debug/app-debug.apk`.

No `local.properties` API key entry is needed. Android Studio normally creates `local.properties` automatically to point to your local Android SDK. Do not commit that machine-specific file.

## Features
- Take a photo with the device's camera or select one from the gallery.
- View an OpenStreetMap map, tap to choose a location, or search an address (OpenStreetMap Nominatim).
- Choose the address lookup source in **Options → Location → Search with**: `OSM / Esri` (default, unchanged) or `Google` (Places API New, with Geocoding API as fallback). Map tiles stay Esri satellite / OSM street either way.
- Use the device's current GPS location (grant location permission when prompted).
- Stamp location/address, coordinates, plus code, and selected date/time onto the photo.
- Save the stamped JPEG to `Pictures/GPSMapCamera`.

## Pick a location with Google Maps (no API key, no billing)
1. In the stamp options tap **Search in Google Maps** (opens the Google Maps app).
2. Search a place, tap **Share**, then choose **GPS Map Camera**.
3. The app reads the shared link, sets the location and address, and returns to the options screen.
Alternative: copy the link in Google Maps, then tap **Paste copied Google Maps link**.

## Optional: Google location search (Places + Geocoding)

The stamp options **Location** tab now has a **Search with** switch:

| Tab | What the search pill does |
|---|---|
| `OSM / Esri` (default) | The original lookup: Nominatim → Photon → Android Geocoder. Nothing changed. |
| `Google` | Places API (New) `places:searchText` first (businesses, landmarks, addresses), then the Geocoding API as a fallback if Places is unavailable. |

The map itself is untouched: it still uses the Esri satellite / OSM street tiles, and
**Search in Google Maps** + **Paste Copied Map Link** keep working exactly as before (no API key needed).

### Where the key comes from

`app/build.gradle.kts` bakes the key into `BuildConfig.GOOGLE_MAPS_API_KEY` at build time. Resolution order:

1. Environment variable `GOOGLE_MAPS_API_KEY` (already set on this machine; `MAPS_API_KEY`, `GOOGLE_API_KEY`, `GOOGLE_PLACES_API_KEY` also accepted)
2. Gradle property: `./gradlew assembleDebug -PgoogleMapsApiKey=...`
3. `local.properties` (never committed): `GOOGLE_MAPS_API_KEY=...`

After adding/changing the variable, restart Android Studio or run `./gradlew --stop` first — an already
running Gradle daemon keeps the environment it was started with, so the key would otherwise stay empty.

For the GitHub Actions build, add the repository secret `GOOGLE_MAPS_API_KEY`; the workflow already forwards
it to Gradle.

### Building on GitHub Actions

1. Open the repo → **Settings** → **Secrets and variables** → **Actions** → **Secrets** tab → **New repository secret**.
2. Name it `GOOGLE_MAPS_API_KEY` and paste the key as the value. (A *variable* of the same name does not work —
   the workflow reads `secrets.*`.)
3. Run the workflow again: **Actions** → **Build GPS Map Camera APK** → **Run workflow**, or push a commit.

The workflow's `Provide Google Maps API key` step writes the secret into `local.properties` (the Gradle script
already reads that file, so the key no longer depends on a Gradle daemon inheriting the environment) and
**fails the build with a red annotation** when the secret is empty. A successful run logs
`Google search key loaded (length 39).` during configuration.

Artifacts from older runs never pick up a key added later — always download the artifact of the newest run.
Each GitHub runner also creates its own debug signing key, so if Android refuses to update the old app,
uninstall `GPS Map Camera` first. The current build is version **1.1** (versionCode 2); check
Settings → Apps → GPS Map Camera to be sure the new APK is the one installed.

### Google Cloud requirements

- Enable **Places API (New)** and/or **Geocoding API** for the project that owns the key (billing enabled).
- The app calls these APIs over HTTPS from the phone, so the key must be allowed to make server-side calls.
  A key with the "Android apps" application restriction (package name + SHA-1) is rejected for these calls —
  use a key without that application restriction for this feature.
- If a search fails, the toast shows Google's own error text (HTTP status / `REQUEST_DENIED` reason), which
  tells you which API is missing or blocked.

No Google Maps SDK is used, so no Maps SDK billing or map API key metadata is required.

## Notes
- **Map "Access blocked" fix:** OpenStreetMap blocks tile requests that use a default or `com.example.*` user agent. The app now sends a proper `USER_AGENT` (see `MainActivity.companion`) and defaults to Esri satellite tiles, with a Street/Satellite toggle on the map. If you publish the app, change `USER_AGENT` to your real app name and contact URL/email.
- Google Maps SDK itself cannot be used without a Google Maps API key. This project avoids that requirement by using OpenStreetMap instead.
- Map tiles and address search need an internet connection. In the default search mode, address search and reverse lookup use OpenStreetMap Nominatim, with Photon and Android's Geocoder as fallbacks, so they work on devices without Google services. The optional Google search mode uses Google's Places/Geocoding APIs instead (see above). Coordinates and plus codes are generated locally.
- OpenStreetMap data attribution is included. Respect the OpenStreetMap tile usage policy; for high-volume production use, configure an appropriate tile provider.
- This source project has not been built in this environment because Android SDK/Gradle tooling is not installed here. Please run a build in Android Studio or CI and share any new error text if one appears.
