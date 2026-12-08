# Palm rejection: recording touches and training the model

Graphos tells the pen (a cheap rubber stylus or a drawing finger) apart from a resting hand with a
small neural network. The app ships with a model trained on simulated hands. Real recordings
from real phones make it much better. Recording takes a few minutes; training is one command.

## 1. Record (on the phone)

1. Install the beta app, open a drawing session, tap **Settings** (the sliders icon on the right)
   and choose **Record touches to improve palm rejection…** No computer connection is needed.
2. A blue line appears. Trace it with your pen, starting at the green dot, **with your hand
   resting on the screen the way you normally rest it**. Mix it up between lines:
   - rest the hand before you start, or put it down while drawing
   - rest more or less of the hand, at different places, sometimes lift it mid-way
   - sometimes don't rest it at all, sometimes touch the edge with the other hand
3. Tap **Next line** after each one (or **Again** if it went wrong: that line is not saved).
4. After 40 or more lines, tap **Share** and send the file to your computer (email, chat, Drive…).
   It's a text file named `touches-<date>.txt`. Recording again later makes a new file.

More phones and more people help the most: every touchscreen reports touches differently.

Labels are automatic: the contact that followed the blue line is the pen; still or short
contacts elsewhere are palms or stray touches; real strokes drawn away from the line are left
out. So only trace the line, and don't draw anywhere else.

## 2. Train (on the computer)

Put all the `touches-*.txt` files in one folder (subfolders are fine), then from the
`android_client` folder of the repository:

```bash
PALM_RECORDINGS=/path/to/folder ./gradlew :app:testDebugUnitTest --tests '*PalmTest.trainFromRecordings' -i | grep -v Transforming
```

It needs only the JDK that already builds the app (no Python, no GPU); it takes a few minutes.
It prints, for every 5th line held back from training (lines the new model never saw), for example:

```
current shipped model  pen strokes kept  95.3% (43)   palm/stray touches left on screen   7.9% (38)
hand-written rules     pen strokes kept  86.0% (43)   palm/stray touches left on screen  44.7% (38)
new model              pen strokes kept  ...
```

and then writes `android_client/app/src/main/assets/palm_model.txt`, trained on all lines.
If the new model is better, commit that file; the next build includes it. To only measure the
current model on recordings: `PALM_EVAL=/path/to/folder ... --tests '*PalmTest.evaluateOnRecordings'`.

Training uses your recordings plus simulated sessions (weighted so that your recordings count
as much as all the simulated ones together), so cases you didn't record stay covered.

Please don't commit the recordings themselves: they hold every touch of the person who made them.

## How it works (the exact design)

Code: `android_client/app/src/main/java/com/example/graphos/Palm*.kt` (runs on the phone) and
`android_client/app/src/test/java/com/example/graphos/PalmTraining.kt` (training, simulator).

**Inputs.** Each contact (anything touching the screen) is a track of samples: time, position,
`touchMajor`/`touchMinor`, pressure and size from Android. About once per frame (16 ms), every
contact still in question gets 23 features (`PalmFeatures.NAMES`):

| # | feature | # | feature |
|---|---|---|---|
| 0 | log contact length, mm | 12 | how far it moved in the last 150 ms |
| 1 | log contact width, mm | 13 | how many other contacts |
| 2 | elongation (length/width) | 14 | landed before/after the others |
| 3 | Android size axis | 15 | below the others (mm) |
| 4 | pressure | 16 | distance to the nearest other contact |
| 5 | size vs this phone's typical pen stroke | 17 | sideways distance to it |
| 6 | size vs the other contacts | 18 | distance to the screen edge |
| 7 | pressure vs the other contacts | 19 | growth since it landed |
| 8 | age | 20 | size wobble |
| 9 | path length | 21 | lifted already |
| 10 | displacement | 22 | number of samples |
| 11 | recent speed (mm/s) | | |

All distances are in millimetres (from the screen's dpi) or relative to other contacts, never in
pixels or screen positions, so one model fits every screen size. Feature 5 compares with the
pen strokes this phone has drawn so far (a running average), which is how the model adapts to
each touchscreen's way of reporting sizes without any calibration.

**Network.** A multilayer perceptron: inputs standardised (mean/std from training), then
Dense 23→32 ReLU, Dense 32→16 ReLU, Dense 16→1, sigmoid = palm probability. 1,313 weights,
about 1,300 multiply-adds per contact; stored as text in `assets/palm_model.txt`; run with plain
Kotlin on a background thread (no ML library). Trained with Adam (cosine learning-rate decay,
weight decay 1e-4), class-balanced binary cross-entropy, 30 epochs.

**Decisions** (`PalmArbiter`, on the UI thread). Scores are smoothed per contact (0.4 old + 0.6 new).
- One contact draws at a time. If the desktop supports retract (desktop 1.3+), a contact draws
  the moment it lands, with no added delay.
- A drawing contact scoring 0.7 or more is retracted: the phone sends `X <k>` (or `Z` for the last
  stroke), and the desktop removes that stroke.
- An undecided contact scoring 0.4 or less then takes over and replays everything it did since it
  landed, so no ink is lost. If the drawing contact scores 0.55+ while another scores 0.25 or
  less, they swap.
- Finished strokes stay on probation for 450 ms and are retracted at 0.8 or more (a quick palm
  tap).
- With an older desktop (no retract) nothing draws until a contact scores 0.4 or less (a few
  tens of milliseconds).
- Hard rules: a real stylus always wins and fingers are ignored while it's near (and for 600 ms
  after it lifts); touches Android cancels as palms (`FLAG_CANCELED`, Android 13+) are retracted.
- Two fingers landing within 120 ms of each other with zoom on are a zoom gesture, not drawing.

Settings → "Show how each touch is judged" circles every contact with its score (green draws,
red rejected, grey undecided), which helps when testing.
