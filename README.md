# AddDateToPhotos

Android app that adds the EXIF capture date to photo and video filenames — manually or automatically in the background.

Material 3 UI with light and dark themes (follows the system or can be set manually via the theme button in the header). An interactive UI mockup is available in [`ui-preview.html`](ui-preview.html).

## Screenshots

<table style="table-layout: fixed; width: 1000px;">
<tr>
<td align="center" width="200"><b>Auto — Dark</b></td>
<td align="center" width="200"><b>Manual — Dark</b></td>
<td align="center" width="200"><b>Theme selector</b></td>
<td align="center" width="200"><b>Manual — Light</b></td>
<td align="center" width="200"><b>Auto — Light</b></td>
</tr>
<tr>
<td><img src="screenshots/01-auto-dark.png" width="200" style="width: 200px; height: auto;"></td>
<td><img src="screenshots/07-manual-dark.png" width="200" style="width: 200px; height: auto;"></td>
<td><img src="screenshots/02-theme-selector.png" width="200" style="width: 200px; height: auto;"></td>
<td><img src="screenshots/03-manual-light.png" width="200" style="width: 200px; height: auto;"></td>
<td><img src="screenshots/06-auto-light.png" width="200" style="width: 200px; height: auto;"></td>
</tr>
</table>

## Who is this for?

If your Sony Xperia saves photos as `DSC_0001.jpg`, `DSC_0002.jpg`… — this app is for you.

**The problem:** Sony Xperia cameras (all recent models: 1 IV, 1 V, 1 VI, 10 IV, 10 V, 10 VI…) name files with a simple counter (`DSC_0001`, `DSC_0002`…) stored in `DCIM/100ANDRO` or `DCIM/Camera`. When you copy photos to a PC, Google Photos, or a NAS, they sort alphabetically — `DSC_100.jpg` ends up before `DSC_2.jpg`. The actual capture date lives only in EXIF metadata, invisible to file managers.

**What this app does:** Reads `DateTimeOriginal` from EXIF (JPEG/HEIC) or `MediaMetadataRetriever` (MP4/MOV) and prepends it to the filename: `20261213_154512_DSC_0001.jpg`. Now files sort correctly everywhere — Windows Explorer, macOS Finder, Linux `ls`, Synology, Google Photos, you name it.

**Two modes, your choice:**
- **Manual** — open app, tap *Rename now*, done. No background service, no battery drain, no permanent permissions beyond the one-time folder pick.
- **Auto** — WorkManager checks every 15 minutes (with an 8-second settle delay after a file appears) and renames new shots silently. Enable *only if* you want it hands-free and don't mind disabling battery optimization for the app.

## Features

- **Two modes**
  - **Manual** — one-tap rename of all matching files in the selected folder
  - **Auto** — periodic WorkManager check every 15 minutes, with an 8-second delay after a file is created
- **EXIF DateTimeOriginal** — reads the actual capture date from JPEG/HEIC; video dates (MP4) are read via `MediaMetadataRetriever`
- **11 date formats** — `yyyyMMdd_HHmmss`, `yyyy-MM-dd_HH-mm-ss`, `dd.MM.yyyy`, etc., with a live filename preview
- **Collision-safe** — auto-appends `_001`, `_002`, … when two shots share the same second
- **Scoped Storage compliant** — renames via MediaStore on Android 10+; folder access via the system picker (SAF)
- **Skips already-renamed files** — files that already contain a date in the chosen format are left untouched
- **Clear status reporting** — found / renamed / skipped / no-EXIF / failed counters, and an explicit message if folder access was revoked

## Requirements

- Android 10 (API 29) or higher
- JDK 17+ for building (JDK 21 recommended)
- Android SDK with `compileSdk 34`

## Build

### Option 1: Android Studio (recommended)

1. Open the project folder in Android Studio
2. Wait for Gradle sync
3. Build → Build Bundle(s) / APK(s) → Build APK(s)
4. Install `app-debug.apk` on your phone

### Option 2: Command line

```bash
# Windows
gradlew.bat assembleDebug

# Linux / macOS
./gradlew assembleDebug

# APK at: app/build/outputs/apk/debug/app-debug.apk
```

The Gradle wrapper is included. If `JAVA_HOME` is not set, point it to a JDK 17+ installation first.

### Option 3: Helper script (Linux/macOS/WSL/Git Bash)

```bash
chmod +x build_and_install.sh
./build_and_install.sh
```

Builds the APK and installs it via `adb` when a device is connected.

## Install on phone

1. Enable **Developer Options** → **USB Debugging**
2. Connect the phone via USB
3. `adb install -r app/build/outputs/apk/debug/app-debug.apk`
   — or copy the APK to the phone and tap to install

## Usage

1. Open **AddDateToPhotos**
2. Grant the **Photos & Videos** permission (Android 13+) or **Storage** (older)
3. Tap the folder card and pick the folder with your photos (e.g. `DCIM/Camera`)
4. Choose a date format — the preview shows the resulting filename
5. **Manual mode:** tap **Rename now**
   **Auto mode:** tap **Start auto service** — new shots are renamed within ~15 min + 8 s
6. Example result: `DSC_20261213_154512.jpg`, or `DSC_20261213_154512_001.jpg` on collision

## How it works

1. In auto mode, WorkManager runs `PhotoRenameWorker` every 15 minutes
2. The worker queries MediaStore for recent files in the selected folder
3. For each file it reads the capture date (EXIF for images, `MediaMetadataRetriever` for video)
4. Builds the new name using the selected format, appending `_001`, `_002`, … on collision
5. Updates `MediaStore.MediaColumns.DISPLAY_NAME` via ContentResolver — the gallery reflects the new name automatically

## Troubleshooting

- **Files not renamed** — check that the permission is granted and the folder is still selected; the app is not battery-optimized
- **"Folder access revoked"** — re-select the folder via the folder card
- **Wrong date** — the camera must write EXIF DateTimeOriginal (most do)
- **Auto service stops** — disable battery optimization for the app

## Project structure

```
app/src/main/
├── kotlin/com/example/photodaterenamer/
│   ├── MainActivity.kt        # UI, mode switching, permissions, WorkManager scheduling
│   └── PhotoRenameWorker.kt   # background rename logic
└── res/                       # Material 3 layouts, themes (light + dark), vector icons
```

## License

[MIT](LICENSE)

## Privacy

AddDateToPhotos works entirely offline. It does not collect, transmit, or store any personal data, photos, or metadata outside your device. No analytics, no crash reporting, no network permission in the manifest. The only permission it requests is access to your chosen photo folder (via the system picker), and only to rename files in place.