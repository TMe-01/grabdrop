# GrabDrop (Android) - wave-to-transfer, offline

Open palm -> fist = GRAB (sender). Fist -> open palm = DROP (receiver).

## Get the APK (no Android Studio needed)
1. Create a free GitHub repo, upload ALL files of this folder (including the hidden `.github` folder), branch `main`.
2. Open the repo > **Actions** > "Build APK" (runs automatically on push, or press *Run workflow*).
3. When it turns green, open the run > **Artifacts** > download `GrabDrop-APK` > unzip > `app-debug.apk`.
4. Copy the APK to both phones, allow "Install unknown apps", install, grant all permissions.

## Use
- Sender: "Pick file to send". Receiver: leave in "Receive mode".
- Sender: open hand then close it in front of the front camera. Receiver: close hand then open it.
- Files land in Downloads/GrabDrop.

## Build locally instead
Open in Android Studio, or `./gradlew assembleDebug` (download the model first into app/src/main/assets/hand_landmarker.task, URL is in .github/workflows/build.yml).

## Limits
Camera only works with app in foreground. Receiver rejects files it didn't ask for (must DROP within 8s). Auto-accept connections: add pairing/auth before production.

## PC version (test with ONE phone)
1. Actions > "Build PC app" > Run workflow > download artifact `GrabDrop-PC`, unzip, run `GrabDrop-PC.exe`.
   (Allow Windows Firewall for Private networks when asked.)
2. PC and phone on the same Wi-Fi. On the phone tick **Send to PC**, Pick file.
3. Phone: open hand then close it (GRAB). PC: press Accept, or tick "Use webcam DROP gesture" and do fist -> open palm.
4. If the phone can't find the PC, type the IP shown in the PC window into the phone's IP field.
