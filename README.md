# Graphos

Graphos is a tool that allows users to draw and annotate directly on their computer screen from an Android device. This is useful for anyone who needs to make live annotations on a screen, such as educators or content creators, without relying on a dedicated drawing tablet or other expensive hardware.

## Purpose

Graphos addresses the need for flexible, low-cost screen annotation tools that work across various platforms. Whether you are teaching, presenting, or recording content, Graphos provides a way to interact with your computer's screen using your Android device.

## Key Features

* Draw and annotate on your computer screen using an Android device
* Click-through overlay that doesn't block other applications
* Compatible with Windows, macOS, and Linux systems
* Low latency: only pen movements are sent over the network, not images

## How It Works

Graphos uses a client-server setup:

* **Client (Android App)**: tracks touch input and streams pen movements (`D`/`M`/`U`/`C` lines with normalised coordinates) to the desktop over one TCP connection.
* **Server (PC Component)**: announces itself on the local network (UDP broadcast, port 5555), receives the pen movements (TCP, port 5000) and draws them on a transparent, always-on-top overlay.

Both devices must be on the same Wi-Fi network. Hold the phone sideways (landscape) while drawing.

## Download & install

Ready-made builds are on the [Releases](../../releases) page (built automatically by GitHub Actions):

| File | Platform | Notes |
|---|---|---|
| `Graphos-android-*.apk` | Android 6.0+ | Open it on the phone; allow "Install unknown apps" for your browser/file manager when asked. |
| `Graphos-server-windows-x64.zip` | Windows 10/11 | Single `Graphos.exe`, nothing else to install. Allow it through the firewall on *private* networks. Close the console window to quit. |
| `Graphos-server-linux-x64.tar.gz` | Linux (X11) | Needs SFML 2.6: `sudo apt install libsfml-graphics2.6 libsfml-network2.6` (Ubuntu 24.04 / Debian 13). Run `./Graphos` from a terminal; Ctrl+C to quit. Wayland sessions are not supported. |
| `Graphos-server-macos-arm64.tar.gz` / `-x64.tar.gz` | macOS, Apple Silicon / Intel | Unpacks to `Graphos` + `libs/`. The build is not notarised, so first run: `xattr -dr com.apple.quarantine .` in that folder, then `./Graphos`. |

## Building

Every push builds everything in GitHub Actions (`.github/workflows/build.yml`); download the results from the run's **Artifacts** section. Pushing a tag such as `v1.0.0` also creates a Release:

```bash
git tag v1.0.0
git push origin v1.0.0
```

### Building locally

**Server, Linux:**
```bash
sudo apt install libsfml-dev libx11-dev libxext-dev
cd server
g++ -std=c++17 -O2 -o Graphos main.cpp -lsfml-network -lsfml-graphics -lsfml-window -lsfml-system -lX11 -lXext -lpthread
```

**Server, macOS:**
```bash
brew install sfml@2
cd server
clang++ -std=c++17 main.cpp Transparent.mm -o Graphos \
  -I"$(brew --prefix sfml@2)/include" -L"$(brew --prefix sfml@2)/lib" \
  -lsfml-graphics -lsfml-window -lsfml-system -lsfml-network -framework Cocoa \
  -Wl,-rpath,"$(brew --prefix sfml@2)/lib"
```

**Server, Windows:** see the `server-windows` job in the workflow (MinGW + SFML 2.6.2, linked statically).

**Android app** (needs JDK 17 and the Android SDK; Android Studio is optional):
```bash
cd android_client
./gradlew assembleDebug      # -> app/build/outputs/apk/debug/app-debug.apk
```

## Signing the Android app

Release APKs are signed in CI with your own key, which is stored as GitHub secrets (never in the repo).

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
3. **Add four repository secrets** (GitHub → Settings → Secrets and variables → Actions → New repository secret):

   | Name | Value |
   |---|---|
   | `ANDROID_KEYSTORE_BASE64` | contents of `keystore.txt` |
   | `ANDROID_KEYSTORE_PASSWORD` | the password |
   | `ANDROID_KEY_PASSWORD` | the same password |
   | `ANDROID_KEY_ALIAS` | `graphos` |

   Delete `keystore.txt` afterwards.
4. Push. Without the secrets (e.g. pull requests from forks) the workflow builds a debug APK instead.

## Acknowledgments
- https://github.com/texus/TransparentWindows.git

## License

This project is licensed under a MIT license.
See [LICENSE](./LICENSE) for full terms.
