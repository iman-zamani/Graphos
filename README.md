<p align="center">
  <img src="docs/icon.png" width="96" alt="">
</p>

<h1 align="center">Graphos</h1>

<p align="center">
  <b>Turn your Android phone into a drawing pad for your computer screen.</b><br>
  Annotate slides, videos and video calls live, or use the phone as a touchpad. No drawing tablet needed.
</p>

<p align="center">
  <a href="https://github.com/iman-zamani/Graphos/releases/latest"><b>Download</b></a> for Windows · macOS · Linux · Android
</p>

<p align="center">
  <img src="docs/demo.gif" alt="Drawing on the phone appears live on the laptop screen">
</p>

## What you can do

- **Draw on top of anything.** Pen, straight-line pen, highlighter and eraser in 10 colours, over every window, including full-screen slides and Zoom or Teams calls (your audience sees it too).
- **See where you're drawing.** The phone shows a live copy of your screen behind the canvas. Turn the knob from faint to a full mirror, or switch it off.
- **Zoom in for precision.** Turn on zoom and pinch with two fingers to write neatly even on a small phone; one finger keeps drawing.
- **Control the mouse.** Tap anywhere with the pointer tool to click it, or switch the phone into a touchpad with the usual gestures: two fingers to scroll, pinch to zoom, three or four fingers to switch Spaces, desktops and apps. The click buttons are optional.
- **Lock it while you present.** The lock stops Back, Home and Disconnect from ending the session by accident.
- **No setup.** The phone finds your computer on the Wi-Fi. Approve it once; it reconnects by itself. Drawings disappear when the phone disconnects.

<p align="center">
  <img src="docs/screens.png" alt="The phone app (computer list, drawing, touchpad) and the desktop window">
</p>

<p align="center">
  <img src="docs/zoom.png" width="560" alt="Zoomed in 4x on the phone: a crisp stroke, and a mini-map showing where you are">
</p>

## Get started

1. **On your computer**, install Graphos:
   [Windows](https://github.com/iman-zamani/Graphos/releases/latest/download/Graphos-windows-x64-setup.exe) ·
   [Mac (Apple Silicon)](https://github.com/iman-zamani/Graphos/releases/latest/download/Graphos-macos-arm64.dmg) ·
   [Mac (Intel)](https://github.com/iman-zamani/Graphos/releases/latest/download/Graphos-macos-x64.dmg) ·
   [Linux](https://github.com/iman-zamani/Graphos/releases/latest/download/Graphos-linux-x64.tar.gz)
2. **On your phone**, install the [Android app](https://github.com/iman-zamani/Graphos/releases/latest/download/Graphos-android.apk) (allow "install unknown apps" when asked).
3. **Open both** on the same Wi-Fi, tap your computer on the phone, and click **Allow** on the computer. Hold the phone sideways and draw.

<details>
<summary><b>The phone doesn't find my computer</b></summary>

- Both devices must be on the same Wi-Fi. Guest and public networks often stop devices from seeing each other.
- **Windows:** if the Graphos window shows **Allow Graphos**, click it (it adds a firewall rule; the installer already does this).
- Still not listed? Tap **Enter address** on the phone and type the address shown in the Graphos window.
- A VPN on the phone or the computer is fine: Graphos keeps its traffic on the local Wi-Fi.
</details>

<details>
<summary><b>macOS says it can't verify Graphos</b></summary>

Graphos isn't signed with a paid Apple certificate. Open it once via **System Settings → Privacy & Security → Open Anyway**. Then use the **Grant…** buttons in the Graphos window: *Screen Recording* (screen preview on the phone) and *Accessibility* (mouse control and touchpad gestures).
</details>

<details>
<summary><b>macOS: Graphos is switched on in Screen Recording, but the phone shows no screen</b></summary>

macOS applies Screen Recording only after Graphos restarts: click **Restart Graphos** in its window. If it still shows as missing, the permission belongs to an older copy of Graphos: click **Reset permissions**, switch Graphos on again in System Settings, and restart Graphos.
</details>

<details>
<summary><b>Windows says "Windows protected your PC"</b></summary>

Click **More info → Run anyway**. The installer isn't code-signed.
</details>

<details>
<summary><b>Linux</b></summary>

Unpack and run `./Graphos`. Needs an X11 session (Wayland isn't supported yet).
</details>

---

<sub>MIT License · Building from source, how it works, and release signing: [BUILDING.md](BUILDING.md)</sub>
