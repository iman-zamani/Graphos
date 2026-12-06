# Graphos

Draw on your computer's screen from your Android phone, see your screen on the phone while you draw, or use the phone as a touchpad. Useful for teaching, presenting and recording, without a drawing tablet.

## Features

**Phone app**
* Finds computers running Graphos on your Wi-Fi automatically; pick one from the list (or type its address).
* Pen, highlighter and eraser, 10 colours, adjustable sizes, undo and clear.
* A faint, adjustable preview of the computer's screen behind your drawing, so you can see exactly where you draw. The canvas has the same shape as the computer screen, so positions match 1:1. Turn the preview off with the eye button; hold the button to change its opacity.
* **Mouse pointer tool** (next to the brushes): your finger is the mouse at that spot on the screen. Tap = click, hold then drag = drag, two-finger tap = right click.
* **Touchpad mode**: the phone becomes a laptop touchpad. Move with one finger, tap to click, two fingers to scroll, two-finger tap for right click, hold then move to drag; plus left/right buttons.
* Reconnects by itself if Wi-Fi blips, and restores the drawing on the computer.

**Desktop app** (Windows, macOS, Linux)
* A small window to approve phones (pairing), see who's connected, and switch screen sharing and mouse control on or off.
* Drawings appear on a transparent, click-through overlay above every window (including full-screen slide shows), with smooth antialiased curves and a see-through highlighter.
* The overlay is hidden from its own screen capture on Windows and macOS, so the preview on the phone shows only your screen.
* One self-contained program: nothing else to install.

## Download & install

Get the files from the [Releases](../../releases) page.

| Platform | File | How |
|---|---|---|
| **Android** 6.0+ | `Graphos-android-*.apk` | Open it on the phone; allow "Install unknown apps" for your browser when asked. |
| **Windows** 10/11 | `Graphos-windows-x64-setup.exe` | Run the installer. It adds Start-menu/desktop shortcuts and a firewall rule so the phone can connect. If SmartScreen warns ("Windows protected your PC"), click **More info → Run anyway** (the app isn't code-signed). A portable `.exe` is also provided. |
| **macOS** 12.3+ | `Graphos-macos-arm64.dmg` (Apple Silicon) or `-x64.dmg` (Intel) | Open the DMG and drag Graphos to Applications. First launch: if macOS says it can't verify the app, go to **System Settings → Privacy & Security → Open Anyway** (or run `xattr -dr com.apple.quarantine /Applications/Graphos.app`). Then use the **Grant…** buttons in the Graphos window for Screen Recording and Accessibility. |
| **Linux** (X11) | `Graphos-linux-x64.tar.gz` | Unpack and run `./Graphos`. Needs an X11 session (Wayland sessions aren't supported yet). With a compositor (GNOME, KDE, …) the overlay is fully transparent; without one, the highlighter shows solid. |

## Using it

1. Start Graphos on the computer.
2. Open Graphos on the phone (same Wi-Fi) and tap your computer in the list.
3. The first time, click **Allow** in the Graphos window on the computer. The phone is remembered after that.
4. Hold the phone sideways and draw.

Both devices must be on the same network. Some public/guest Wi-Fi networks block devices from talking to each other.

## How it works

* **Discovery:** the desktop app broadcasts `GRAPHOS 2 <id> <port> <name>` on UDP port 5555 every second.
* **Session:** one TCP connection on port 5557 with short text commands (pen points in 0–1 coordinates, styles, undo, mouse) from the phone, and JPEG screen frames (~8 per second, only when something changed) back. The full protocol is documented in [`server/src/net.h`](server/src/net.h).
* **Pairing:** an unknown phone has to be approved in the desktop window; it then gets a secret token, so only paired phones can draw or move the mouse.
* Both sides smooth the pen points with the same quadratic curves, so the screen shows exactly the shape drawn on the phone.

## Building

Every push builds everything in GitHub Actions (`.github/workflows/build.yml`); download results from the run's **Artifacts**. Pushing a tag such as `v2.0.0` creates a Release with all installers:

```bash
git tag v2.0.0
git push origin v2.0.0
```

### Desktop app

Needs CMake ≥ 3.22 and a C++17 compiler. SFML 2.6, Dear ImGui and ImGui-SFML are downloaded and linked statically by CMake.

```bash
# Linux
sudo apt install cmake ninja-build libx11-dev libxext-dev libxtst-dev libxrandr-dev \
  libxcursor-dev libxi-dev libudev-dev libgl1-mesa-dev libfreetype-dev
cmake -S server -B build -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build build && ./build/Graphos

# macOS (Xcode command line tools)
cmake -S server -B build -DCMAKE_BUILD_TYPE=Release
cmake --build build && open build/Graphos.app

# Windows, cross-compiled from Linux
sudo apt install g++-mingw-w64-x86-64-posix nsis
cmake -S server -B build-win -G Ninja -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_TOOLCHAIN_FILE="$PWD/server/cmake/mingw-w64-x86_64.cmake"
cmake --build build-win
```

Platform code lives in `server/src/platform_{windows,macos,linux}`; everything else is shared.

### Android app

Needs JDK 17 and the Android SDK (Android Studio is optional):

```bash
cd android_client
./gradlew assembleDebug      # -> app/build/outputs/apk/debug/app-debug.apk
```

`LinkEndToEndTest` runs the phone's connection code against a real desktop app (skipped unless `GRAPHOS_E2E=1`; see the test for details).

## Signing

### Android (required for installable release APKs)

1. **Create a key** (once). `keytool` comes with any JDK:
   ```bash
   keytool -genkeypair -v -keystore graphos-release.jks -alias graphos \
     -keyalg RSA -keysize 4096 -validity 10000
   ```
   Use the same password for the keystore and the key. **Back up the `.jks` file and password**: without them you can never publish an update that installs over the existing app.
2. **Encode it as text:**
   * Linux: `base64 -w0 graphos-release.jks > keystore.txt`
   * macOS: `base64 -i graphos-release.jks -o keystore.txt`
   * Windows (PowerShell): `[Convert]::ToBase64String([IO.File]::ReadAllBytes("graphos-release.jks")) | Set-Content keystore.txt`
3. **Add repository secrets** (GitHub → Settings → Secrets and variables → Actions):

   | Name | Value |
   |---|---|
   | `ANDROID_KEYSTORE_BASE64` | contents of `keystore.txt` |
   | `ANDROID_KEYSTORE_PASSWORD` | the password |
   | `ANDROID_KEY_PASSWORD` | the same password |
   | `ANDROID_KEY_ALIAS` | `graphos` |

   Delete `keystore.txt` afterwards. Without these secrets the workflow builds a debug APK instead.

### macOS (optional)

Without an Apple Developer account the app is ad-hoc signed: it works, but macOS asks you to confirm the first launch (see above), and after each update you may need to switch Screen Recording / Accessibility off and on again for Graphos. With a paid Apple Developer ID, add these secrets and the workflow signs and notarizes the DMG so it opens with no warning:
`MACOS_CERTIFICATE_P12_BASE64` (your "Developer ID Application" certificate exported as .p12, base64), `MACOS_CERTIFICATE_PASSWORD`, `MACOS_SIGN_IDENTITY` (e.g. `Developer ID Application: Your Name (TEAMID)`), `APPLE_ID`, `APPLE_TEAM_ID`, `APPLE_APP_PASSWORD` (an app-specific password).

## Acknowledgments
- [SFML](https://www.sfml-dev.org/), [Dear ImGui](https://github.com/ocornut/imgui), [ImGui-SFML](https://github.com/SFML/imgui-sfml), [stb](https://github.com/nothings/stb)
- [Material Symbols](https://fonts.google.com/icons) (Apache 2.0)
- https://github.com/texus/TransparentWindows.git

## License

This project is licensed under a MIT license.
See [LICENSE](./LICENSE) for full terms.
