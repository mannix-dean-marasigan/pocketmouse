# Phouse — your phone is a Bluetooth mouse

Turn any Android phone into a **Bluetooth mouse, keyboard and media remote**.
**Nothing to install on the computer.** It pairs like a normal Bluetooth mouse with
Windows, Mac, Linux, Chromebooks and smart TVs.

**[⬇ Download Phouse.apk](https://github.com/mannix-dean-marasigan/phouse/releases/latest/download/Phouse.apk)** · [Website](https://mannix-dean-marasigan.github.io/phouse/)

## Setup (1 minute)

1. Install `Phouse.apk` on your phone. If Android asks, allow installing from your browser or file app.
2. Open Phouse → **Connect** → **Pair a new computer**.
3. On the computer, open **Bluetooth settings → Add device**, pick your phone, and confirm the code.

Next time, just open Phouse. It reconnects to the last computer automatically.

## Modes

| Mode | How it works |
|------|--------------|
| **Air** | Point the phone like a laser pointer (gyroscope). Works held flat or upright. |
| **Tilt** | Tilt to glide the cursor, like the original Phouse. **Calibrate** sets the resting angle. |
| **Pad** | Laptop touchpad. Tap to click, two-finger tap to right-click, two-finger drag to scroll. |

You also get hold-able Left / Middle / Right buttons, a scroll strip, **Hold** (drag lock),
**Keys** (type with your phone keyboard, plus Esc/Tab/Win/arrows) and **Media** (play/pause, tracks, volume).
Speed, dead zone, smoothing, acceleration and invert are all adjustable.

## Requirements

- Android 9 or newer with Bluetooth. A few phone makers disable the "HID device" feature; the app tells you if yours does.
- A computer, tablet or TV with Bluetooth.
- iPhone isn't supported: iOS doesn't let apps act as a Bluetooth mouse.

## Build it yourself

Pushing a tag like `v1.0.0` makes GitHub Actions build the APK and attach it to a release.
Locally: open the folder in Android Studio and press Run.

Credits: inspired by [Phouse](https://github.com/jmagine/Phouse) by Jason Ma (MIT).
