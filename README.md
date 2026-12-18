# TUA

TUA is the workbench on a Raspberry Pi that signs into a Teltonika router, installs firmware, and applies a config. Phones on the same Wi-Fi open it in a browser at `https://<pi>:8741`, or with the Android app.

## Android

The phone app is a window onto the Pi. Firmware and config stay on the Pi. The phone and the Pi have to be on the same Wi-Fi.

Copy `android/TUA.apk` onto the phone and open it. Android asks you to allow install from that source. The first launch looks for TUA on the Wi-Fi. Tap the one you want. If nothing is listed, type the address you already use in a browser, such as `192.168.1.20` or `https://10.175.19.87:8741`.

That address is remembered. Press Back on the workbench when you want a different Pi.

The phone has to be able to open that address itself. If the phone’s browser cannot load it, the app cannot either: the phone is not on a network that reaches the Pi.

The Pi serves HTTPS on port 8741 with its own certificate so the label camera can open. The app accepts that certificate for the Pi you chose. Scan the label uses the phone camera. Allow the camera when Android asks.

Raspberry Pi OS can also announce the app, which is how the phone finds it on a large network:

```bash
sudo apt install -y avahi-daemon
sudo cp install/avahi/tua.service /etc/avahi/services/tua.service
sudo systemctl try-reload-or-restart avahi-daemon
```

Without that announcement, the phone still tries each address on a normal home Wi-Fi.

To build the apk yourself, from `android/` with JDK 17 and the Android SDK:

```bash
./gradlew assembleDebug
```

On Windows, run `gradlew.bat assembleDebug` from that folder instead.

The apk is `android/app/build/outputs/apk/debug/app-debug.apk`. `android/TUA.apk` is that same file, ready to copy onto a phone.
