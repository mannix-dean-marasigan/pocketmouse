# PocketMouse — your phone is a Bluetooth mouse

Turn any Android phone into a **Bluetooth mouse, keyboard and media remote**.
**Nothing to install on the computer.** It pairs like a normal Bluetooth mouse with
Windows, Mac, Linux, Chromebooks and smart TVs.

**[⬇ Download PocketMouse.apk](https://github.com/mannix-dean-marasigan/pocketmouse/releases/latest/download/PocketMouse.apk)** · [Website](https://mannix-dean-marasigan.github.io/pocketmouse/)

## Setup (1 minute)

1. Install `PocketMouse.apk` on your phone. If Android asks, allow installing from your browser or file app.
2. Open PocketMouse → **Connect** → **Pair a new computer**.
3. On the computer, open **Bluetooth settings → Add device**, pick your phone, and confirm the code.

Next time, just open PocketMouse. It reconnects to the last computer automatically.

## iPhone (Wi-Fi mode)

iOS doesn't let apps act as a Bluetooth mouse, so iPhones connect over Wi-Fi instead:

1. On the Windows PC, download and open **[PocketMouseDesktop.exe](https://github.com/mannix-dean-marasigan/pocketmouse/releases/latest/download/PocketMouseDesktop.exe)**.
   If SmartScreen warns, click *More info → Run anyway*, then *Allow* on the firewall prompt.
2. Scan the QR code in the PocketMouse window with the iPhone camera (same Wi-Fi).
3. First time only: Safari warns about the certificate. Tap *Show Details → visit this website*, then *Tap to start*.

Mac/Linux: `pip install cryptography qrcode pynput` then `python desktop/pocketmouse.py`.
Wi-Fi mode also works with Android phones.

## Modes

| Mode | How it works |
|------|--------------|
| **Desk** | Lay the phone flat and slide it like a real mouse. The back camera + flashlight work as an optical sensor; the top of the screen is Left / wheel / Right. Needs a textured surface (mouse pad, wood, fabric). Android app only. |
| **Air** | Wave the phone to steer the cursor (gyroscope). Shake filter and automatic drift fix. |
| **Laser** | The cursor goes exactly where the top of the phone points. One-time setup: point at two spots. **Re-aim**: point at the cursor and tap. If the cursor doesn't move in Laser mode after updating from v1.5 or older, remove PocketMouse from the computer's Bluetooth list and pair again once. |
| **Tilt** | Tilt to glide the cursor, like the original Phouse. **Calibrate** sets the resting angle. |
| **Pad** | Laptop touchpad. Tap to click, two-finger tap to right-click, two-finger drag to scroll. |

You also get hold-able Left / Middle / Right buttons, a scroll strip, **Hold** (drag lock),
**Keys** (type with your phone keyboard, plus Esc/Tab/Win/arrows) and **Media** (play/pause, tracks, volume).
Speed, dead zone, smoothing, acceleration and invert are all adjustable.

## Requirements

- Android 9 or newer with Bluetooth. A few phone makers disable the "HID device" feature; the app tells you if yours does.
- A computer, tablet or TV with Bluetooth.
- iPhone: use Wi-Fi mode (above) with the desktop app.

## Build it yourself

Pushing a tag like `v1.0.0` makes GitHub Actions build the APK and attach it to a release.
Locally: open the folder in Android Studio and press Run.

Credits: inspired by [Phouse](https://github.com/jmagine/Phouse) by Jason Ma (MIT).
