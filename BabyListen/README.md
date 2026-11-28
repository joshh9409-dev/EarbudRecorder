# BabyListen prototype

This is an experimental Android microphone-input test for checking whether a paired Bluetooth earbud exposes its microphone to the phone.

## Build

Open this folder as an Android project in Android Studio, or build from the repository root with:

```sh
gradle -p BabyListen assembleDebug
```

The debug APK is created at `BabyListen/app/build/outputs/apk/debug/app-debug.apk`.

## Important limitations

- This prototype only measures microphone input level. It does not stream audio, save recordings, or upload sound.
- Android and the earbud firmware may not expose the earbud microphone to an ordinary app. The test notification reports whether a Bluetooth SCO input was detected, but that does not guarantee the earbud mic is the active source.
- This is not a certified baby monitor. Do not rely on it as the sole way to monitor a child. Keep earbuds and cables out of a child's reach, and use an appropriate purpose-built monitor.
- Microphone use is started manually and shown by Android's microphone privacy indicator and a persistent notification.
