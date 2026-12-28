# DVD Player for ChromeOS

DVD Player is a native Android app designed for Chromebooks. It plays DVD-Video from a USB optical drive, including DVD menus, audio, and video. Its desktop-first interface is inspired by VLC media player.

<p align="center">
  <img src="store-assets/icon-512-playstore.png" alt="DVD Player app icon" width="144">
</p>

## Interface

The app uses a dark, resizable player window with a large video area and compact mouse-and-keyboard controls. It is designed for a Chromebook display, keyboard, and pointer rather than a phone-sized touch layout.

- **Top bar:** Open DVD, Eject, and Settings. Copy Log and Save Log appear when debug details are enabled.
- **Playback bar:** chapter back/forward, short seek, play/pause, stop, DVD Menu, volume, mute, and fullscreen.
- **DVD menus:** pointer selection works on the video. An optional DVD PAD opens a remote from the right side, with directional buttons around a centered Enter button.
- **Fullscreen:** controls float over the video, hide after three seconds, and return when the pointer reaches the bottom edge or moves over the controls. Fullscreen playback keeps the display awake.
- **Settings:** choose hardware-preferred decoding with VLC fallback or software decoding, show or hide diagnostic details, and show or hide the DVD PAD toggle.

The visual reference for the desktop control layout is [VLC media player](https://upload.wikimedia.org/wikipedia/commons/0/09/VLC_media_player.PNG).

## Keyboard shortcuts

| Key | Action |
| --- | --- |
| `Ctrl+O` | Open DVD |
| `Space` | Play or pause |
| `S` | Stop |
| `N` / `P` | Next / previous chapter |
| `M` | Mute or unmute |
| `Ctrl+Up` / `Ctrl+Down` | Raise / lower volume |
| `Left` / `Right` / `Up` / `Down` | Navigate DVD menu |
| `Enter` | Select the DVD menu item |
| `Shift+Left` / `Shift+Right` | Seek 3 seconds |
| `Alt+Left` / `Alt+Right` | Seek 10 seconds |
| `A` | Cycle aspect ratio |
| `C` | Cycle crop ratio |
| `B` / `V` | Cycle audio / subtitle track |
| `F` / `F11` / `Alt+Enter` | Toggle fullscreen |
| `+` / `-` / `=` | Speed up / slow down / reset playback speed |
| `Esc` | Leave fullscreen |

## USB playback design

ChromeOS must share the USB optical drive with Android. The first access also requires Android's USB permission. Open DVD selects the only visible mass-storage device automatically and shows a picker if there are multiple candidates. When the app is running, it can monitor an attached optical drive and start playback after a disc is inserted. Eject stops playback, clears the last frame, and sends the drive's SCSI eject command.

Playback uses Android USB Host APIs to claim the drive's mass-storage interface and issue SCSI commands. A native JNI layer exposes the disc as a seekable raw-sector stream; VLC requests reads and seeks as playback and menu navigation need them. The app does not copy the full movie to Chromebook storage before playback. It stages DVD navigation metadata in its private cache and keeps the video sectors on the disc.

The app uses the Android LibVLC package and its public custom-media callback/player APIs. VLC's upstream DVD demux and navigation handle DVD menus and playback. VLC's bundled libdvdcss handles CSS-protected sectors; the app also uses direct SCSI CSS key recovery as an optimization when a drive supports it. No VLC fork or VLC source patch is used. Hardware-preferred decoding is the default, with VLC fallback; software decoding can be selected in Settings.

The native DVD helper builds for `arm64-v8a` and `x86_64`. Actual playback depends on the Chromebook exposing the optical drive through USB sharing and the drive supporting the required USB mass-storage commands.

## Build on Windows

Clone the repository with its pinned upstream DVD source submodules:

```powershell
git clone --recurse-submodules https://github.com/GameEnder/Chrome-DVD-Android.git
cd Chrome-DVD-Android
```

If the repository was cloned without `--recurse-submodules`, initialize the sources before building:

```powershell
git submodule update --init --recursive
```

### Requirements

- JDK 17
- Android SDK with Android Platform 36
- Android NDK `27.2.12479018`
- Android SDK CMake 3.22.1 or compatible
- Python 3 and pip
- The checked-in Gradle wrapper

Install the Python tools used to cross-compile the upstream DVD helper, then build its Android libraries:

```powershell
python -m pip install --target .build-tools meson ninja
.\scripts\build-dvdnav.ps1
```

Build a debug APK:

```powershell
.\gradlew.bat :app:assembleDebug
```

The APK is written under `app/build/outputs/apk/debug/`.

To create a release Android App Bundle, provide the existing upload-key credentials through environment variables and run:

```powershell
.\gradlew.bat :app:bundleRelease
```

The required variables are `DVD_UPLOAD_KEYSTORE`, `DVD_UPLOAD_STORE_PASSWORD`, `DVD_UPLOAD_KEY_ALIAS`, and `DVD_UPLOAD_KEY_PASSWORD`. If they are not set, the release bundle is unsigned and cannot be uploaded to Google Play. Keep the keystore and passwords out of source control, and use the same upload key for future updates to an existing Play app.

Open the repository root in Android Studio to browse and edit the project. The project uses Android Gradle Plugin 8.7.3, Kotlin 2.0.21, compile SDK 36, and minimum SDK 26.

## Diagnostics and privacy

Enable **Show status, debug tools, and disc details** in Settings to show Copy Log, Save Log, status information, and disc-file details. Diagnostic exports redact local paths, document URIs, email addresses, and DVD filenames. They retain technical information such as Android API level, ABI, SCSI results, VLC events, and read/seek counters to help troubleshoot playback.

## Upstream references

- [Android USB host documentation](https://developer.android.com/develop/connectivity/usb/host)
- [LibVLC 3 media API](https://videolan.videolan.me/vlc-3.0/group__libvlc__media.html), including custom read/seek callbacks
- [libdvdnav source](https://code.videolan.org/videolan/libdvdnav)
- [libdvdread source](https://code.videolan.org/videolan/libdvdread)
- [libdvdcss project information](https://www.videolan.org/developers/libdvdcss.html)

## License and third-party notices

Project-specific code in this repository is licensed under the GNU GPL, version 3 or (at your option) any later version; see [LICENSE](LICENSE). This choice follows VideoLAN's [VLC for Android licensing notes](https://github.com/videolan/vlc-android#license) and is compatible with the [Apache 2.0 license used by AndroidX](https://android.googlesource.com/platform/frameworks/support/+/androidx-main/LICENSE.txt). The vendored libdvdnav/libdvdread and CSS-derived code retain their upstream GPL notices in `third_party/libdvdnav/COPYING`, `third_party/libdvdread/COPYING`, and `app/src/main/cpp/COPYING.libdvdcss`. LibVLC, AndroidX, Kotlin, and other dependencies retain their own license terms. Review and preserve the applicable notices when redistributing the app.
