# Building Graphos

## How it works

* **Discovery:** the desktop app broadcasts `GRAPHOS 2 <id> <port> <name>` on UDP port 5555 every second, separately out of every network interface (so a VPN or virtual adapter can't swallow it). The phone also asks with `GRAPHOS? 2` on UDP 5556 and the desktop answers directly.
* **Session:** one TCP connection on port 5557. The phone sends short text commands (pen points in 0–1 coordinates, styles, undo, mouse); the desktop sends JPEG screen frames (~8 per second, only when something changed). The full protocol is in [`server/src/net.h`](server/src/net.h).
* **Pairing:** an unknown phone has to be approved in the desktop window; it then gets a secret token, so only paired phones can draw or move the mouse.
* **Drawing:** both sides smooth the pen points with the same quadratic curves, so the computer shows exactly the shape drawn on the phone. When the phone leaves (or its connection drops for more than 3 s), the drawing is cleared.
* **VPNs:** the phone binds its sockets to the Wi-Fi network for computers on the local subnet; the desktop listens on all interfaces.

## Releases (GitHub Actions)

Every push builds everything in `.github/workflows/build.yml`; download results from the run's **Artifacts**. Pushing a tag creates a Release with all installers:

```bash
git tag v1.0.0
git push origin v1.0.0
```

## Desktop app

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

# Windows, cross-compiled from Linux (+ installer)
sudo apt install g++-mingw-w64-x86-64-posix nsis
cmake -S server -B build-win -G Ninja -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_TOOLCHAIN_FILE="$PWD/server/cmake/mingw-w64-x86_64.cmake"
cmake --build build-win
makensis -DEXE="$PWD/build-win/Graphos.exe" server/packaging/windows/installer.nsi
```

Platform code lives in `server/src/platform_{windows,macos,linux}`; everything else is shared.

## Android app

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

macOS keeps Screen Recording and Accessibility permission per app *signature*. Without a certificate, CI signs the app ad-hoc with a designated requirement based on the bundle ID (`io.github.iman-zamani.graphos`), so permissions carry over to new versions. macOS still asks you to confirm the first launch ("Open Anyway").

To sign with a certificate instead, add `MACOS_CERTIFICATE_P12_BASE64` (the certificate exported as .p12, base64), `MACOS_CERTIFICATE_PASSWORD` and `MACOS_SIGN_IDENTITY` (its name, e.g. `Developer ID Application: Your Name (TEAMID)`). With a paid Apple Developer ID, also add `APPLE_ID`, `APPLE_TEAM_ID` and `APPLE_APP_PASSWORD` (an app-specific password): the workflow then notarizes the DMG and it opens with no warning at all.

## Acknowledgments

[SFML](https://www.sfml-dev.org/), [Dear ImGui](https://github.com/ocornut/imgui), [ImGui-SFML](https://github.com/SFML/imgui-sfml), [stb](https://github.com/nothings/stb), [Material Symbols](https://fonts.google.com/icons) (Apache 2.0), [TransparentWindows](https://github.com/texus/TransparentWindows). README screenshots of the Android app are rendered from the real layouts with [Paparazzi](https://github.com/cashapp/paparazzi).
