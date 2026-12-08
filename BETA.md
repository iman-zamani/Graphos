# Graphos 1.3 beta

Thanks for testing! This beta adds:

- **Pen tablet mode:** use the phone as a drawing tablet in Krita, Photoshop, GIMP and other
  drawing apps, with pressure and tilt from a stylus that has them.
- **Palm rejection:** rest your hand on the screen while you draw, also with a cheap rubber pen.
- **USB mode:** connect by cable for the lowest latency.

Beta versions are on the [Releases](https://github.com/iman-zamani/Graphos/releases) page,
marked **Pre-release** (e.g. `v1.3.0-beta.1`). The normal download links keep giving the stable
version, so nobody gets the beta by accident.

## Install

- **Phone:** install `Graphos-android.apk` from the pre-release. It is a separate app called
  **Graphos Beta** next to the stable one; pair it with your computer once.
- **Computer:** install the desktop app from the same pre-release, over the stable one. It works
  with both phone apps. To go back, install the latest stable release again.

## What to try

**Pen tablet mode.** In a session, tap the mode button (right toolbar) → **Pen tablet**. Open a
drawing app on the computer and draw.
- Krita on Windows: Settings → Configure Krita → Tablet settings → **Windows 8+ Pointer Input**.
- Photoshop on Windows uses Windows Ink already; GIMP 3 does too.
- Linux: the first time, the phone tells you if the computer needs a permission for the virtual
  pen. Install `60-graphos-uinput.rules` from the Linux download (its first lines say how), then
  restart Graphos.
- macOS: experimental. Please tell us whether pressure works in Krita and Photoshop.
- Fingers and rubber pens have no pressure sensor: Settings (sliders icon) sets their pressure,
  or makes it lighter when you draw fast.
- Toolbar: pen / eraser, undo, redo, smaller / bigger brush (the `[` and `]` keys). The screen
  preview and zoom help you put the pen exactly where you want.

**Palm rejection** (on by default, also in draw-on-screen mode). Rest your hand while drawing:
before you start, while drawing, lifting it halfway. Settings → **Show how each touch is judged**
draws a circle on every touch: green draws, red is rejected, grey is undecided.

**Help train palm rejection.** Settings → **Record touches to improve palm rejection…**: trace
the lines with your pen as you normally would, then **Share** the file with us (40+ lines is
great). More phones = better results. Details: [tools/palm/README.md](tools/palm/README.md).

**USB mode.** On the phone, turn on Developer options (Settings → About phone → tap *Build
number* 7 times), then **USB debugging**. On the computer, install Android's
[platform-tools](https://developer.android.com/tools/releases/platform-tools) (adb) and tick
**Connect phones by USB cable** in Graphos. Plug in the phone, allow debugging, and the computer
shows up in the app as "USB cable".

## Report problems

Open an issue and start the title with **[beta]**. Please include your phone model, the computer's
OS, which mode you were in, and what you expected. For palm rejection, a recording (see above)
of the case that went wrong helps the most.

## For maintainers: branches

- `main` = the stable version. Only fixes for it; stable tags (`v1.2.2`) come from here.
- `beta` = the next version. New features land here; tag `v1.3.0-beta.N` to publish a
  pre-release for testers.
- Fixes on `main` go to `beta` too: `git checkout beta && git merge main`.
- When the beta is ready: `git checkout main && git merge beta`, tag `v1.3.0`, push.
