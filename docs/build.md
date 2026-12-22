# Building Outio

Use JDK 17, Android SDK Platform 36, and Android SDK Build Tools 36.0.0. Open the repository in Android Studio or use its Gradle wrapper.

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintRelease
```

The debug APK is written to app/build/outputs/apk/debug/app-debug.apk. Android 10 is the minimum supported version. A signed release already installed on a device uses a different signing identity from the debug build.

## Release signing

Run ./build-release.sh with ANDROID_HOME and JAVA_HOME set for your toolchain. It writes dist/outio.apk for direct installation and dist/outio.aab for Play Console. The script reads OUTIO_SIGNING_DIR or defaults to ~/.local/share/outio-android/signing. Supply your own app and upload signing keys when building a release. Keep private keys and password files outside the repository.

## Implementation

Outio uses Kotlin, Jetpack Compose, Android MediaProjection, and local streaming. The foreground service owns capture, receiver playback, and cleanup. A bounded WAV server handles Sonos and compatible DLNA and Google Cast receivers. The adapted Sunus AirPlay implementation and its license are identified in the [third-party notices](../THIRD_PARTY_NOTICES.md).

Verify capture, speaker playback, and receiver behavior on physical hardware. The emulator is useful for Android UI and lifecycle checks. This repository’s screenshots show the running app with example receiver names and sample delay results.
