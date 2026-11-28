# BabyListen

BabyListen (currently labelled **BudListen** in the Android launcher) records audio locally from the microphone selected by Android, including a connected Bluetooth headset when the phone and headset expose a compatible input route.

## Features

- Start recording and stop/save an AAC recording in an M4A file.
- Choose a standard, high, or maximum requested recording sample rate.
- See the selected microphone route and a live elapsed recording time when Android reports it.
- Browse saved recordings, view their lengths, play/pause, seek, adjust playback enhancement, and delete files.
- Keep unfinished recordings hidden until the recorder has successfully finalised the file.

## Build

Open this folder as an Android project in Android Studio, or build from the repository root with:

```sh
gradle -p BabyListen assembleDebug
```

The debug APK is created at `BabyListen/app/build/outputs/apk/debug/app-debug.apk`.

## Storage and privacy

Recordings are stored in the app's private files directory under `files/recordings`. They are not uploaded or streamed by this app. Uninstalling the app removes its private recordings. Microphone recording is started manually and uses Android's microphone foreground-service notification and privacy indicator.

## Bluetooth limitations

The app requests the Bluetooth communication route and, where available, a preferred Bluetooth microphone input. Android and earbud firmware decide which routes are actually available. A Bluetooth route reported by Android is useful evidence, but only a real recording and listening test can confirm that the intended earbud microphone captured the sound.

## Safety

This is an experimental audio recorder, not a certified baby monitor. Do not rely on it as the sole way to monitor a child. Keep earbuds and cables out of a child's reach and use an appropriate purpose-built monitor where needed.
