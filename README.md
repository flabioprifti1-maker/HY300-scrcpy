# HY300 scrcpy

Android-to-Android scrcpy client for a 32-bit (armeabi-v7a) Android 11 projector (HY300 / Allwinner H713).
Mirrors a phone over Wireless ADB or USB OTG ADB. Fully D-pad navigable.

## Build with GitHub Actions (no Android Studio)
1. Download `scrcpy-server-v5.0.1` from https://github.com/Genymobile/scrcpy/releases
2. Rename it to exactly `scrcpy-server` (no extension) and put it at
   `app/src/main/assets/scrcpy-server`
   (if you skip this, the workflow tries to download it for you).
3. Create a GitHub repo, push this folder (workflow lives in `.github/workflows/build.yml`).
4. Open the repo > Actions > latest run > Artifacts > `HY300-scrcpy-APK` > unzip > `app-debug.apk`.
5. Sideload onto the projector.

## Use
Phone: enable Developer options > Wireless debugging (or USB debugging).
Wi-Fi: Wireless debugging > "Pair device with pairing code", fill/auto-detect IP + pairing port + code, press Pair;
then enter the connection port from the main Wireless-debugging screen and press Connect. Only Connect is needed next time.
USB: plug phone in via OTG, press "Connect USB OTG device", accept the prompt on the phone.
Press START MIRRORING. Press Back twice within 1.5 s to disconnect (phone resolution is reset automatically).
If anything goes wrong, use "Reset Phone Resolution (wm size reset)".
