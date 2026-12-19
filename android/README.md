# cairn for Android

This is the first Android implementation of cairn's deletion-propagation
workflow. It is a native Kotlin app and keeps Android-specific code separate
from the iOS app.

## Build and run

Open the `android/` directory in Android Studio (or build it with Gradle):

```sh
gradle -p android :app:assembleDebug
```

The build requires JDK 17+, Gradle 8.9+, and Android SDK platform 35.

## Install on Windows

### Prepare the build environment

1. Install Android Studio. In **Tools > SDK Manager**, install **Android SDK Platform 35** and **Android SDK Platform-Tools**.
2. Make sure JDK 17 or newer is selected for Gradle. Android Studio's bundled JDK can be selected in **Settings > Build, Execution, Deployment > Build Tools > Gradle**.
3. Install Gradle 8.9 or newer and add its `bin` directory to your `PATH`. This repository does not include the Gradle wrapper (`gradlew`), so the `gradle` command must be available globally. See the [Gradle installation guide](https://gradle.org/install/).
4. Open a new PowerShell window and verify the tools are available:

  ```powershell
  java -version
  gradle --version
  adb version
  ```

### Build the debug APK

From the repository root, run:

```powershell
gradle -p .\android :app:assembleDebug
```

The APK is created at `android\app\build\outputs\apk\debug\app-debug.apk`.

### Install on a device

Enable **Developer options** and **USB debugging** on an Android device, connect it to the PC, and accept the debugging prompt on the device. Then run these commands from the repository root:

```powershell
adb devices
adb install -r .\android\app\build\outputs\apk\debug\app-debug.apk
```

Alternatively, open the `android/` directory in Android Studio, select a device or emulator, and press **Run** to build and install the app.

On first launch, grant full access to photos and videos. Configure the Immich server URL and an API key with `asset.read`, `asset.delete`, `tag.create`, and `tag.asset` permissions. The app requires Android 8.0 (API 26) or newer.

## Build with GitHub Actions

The `Android debug APK` workflow builds the app on GitHub when Android files are pushed to `main` or included in a pull request. It can also be started manually from the repository's **Actions** tab. After a successful run, download `cairn-android-debug-apk` from the run's **Artifacts** section. The artifact is retained for 7 days and can be installed with the `adb install` command above.

Limited photo-picker access is intentionally rejected because an incomplete
library could create false deletion candidates; grant full access to photos
and videos when prompted. On Android 10 and newer, also allow access to photo
location metadata. Android may redact that metadata when apps read media; the
permission lets cairn request the original bytes for exact checksum matching.
cairn does not read or store location metadata.

The API key needs Immich's `asset.read`, `asset.delete`, `tag.create`, and
`tag.asset` permissions.

## Current behavior

- Connects to an Immich server with an API key and encrypts the key using the
  Android Keystore.
- Requests original MediaStore bytes on Android 10+ to prevent location
  metadata redaction from changing the checksum; it does not inspect or store
  location data.
- Lets you select specific MediaStore albums/folders (or scan all of them) and
  hashes only the photos and videos in that selection with SHA1, matching
  Immich's content identity. The default is all albums; selecting none scans
  nothing.
- Shows which selected phone items have a matching checksum in Immich and
  lists the items that are not found there.
- Retains the first checksum for each still-present MediaStore ID so edits to a
  photo do not make its original Immich asset look like a phone deletion.
- Uses the first complete scan only as a baseline.
- Tracks missing checksums, waits 14 days, then shows matching Immich assets
  for review. It never removes files from the phone.
- Enforces the empty-library and 1% mass-delete safety checks.
- Tags each confirmed run and moves assets to Immich Trash (`force: false`).
- Keeps observed and quarantine state separate for each server URL and Immich
  user and album selection. Changing the selected albums starts a separate
  first-scan baseline for that selection.

This initial version scans only when the user opens the app and taps the scan
button. Background scheduling, restore/run history, exclusions, settings, and
the iOS persistent-change optimizations are not part of this first Android
milestone. A scan fails visibly if any media item cannot be read; it does not
silently treat unreadable items as deletions.

For plain HTTP, the app only accepts local hosts/private addresses; use HTTPS
for a publicly reachable Immich server. The API key is sent to the server URL
entered by the user.

## Capture scan diagnostics

The app writes scan progress to Android's log under the `CairnScan` tag. To
capture a fresh scan on Windows with ADB:

```powershell
adb logcat -c
# Run "Scan phone library" in cairn and wait for it to finish.
adb logcat -d -s CairnScan:I > "$env:USERPROFILE\Desktop\cairn-scan.log"
```

The diagnostic lines include filenames and SHA1 checksums for local media that
did not match Immich. Review or redact those details before sharing the log.
They do not include the Immich API key or server URL.
