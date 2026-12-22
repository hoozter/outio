# Third-party notices

## Sunus

Parts of Outio's AirPlay implementation were adapted from [Sunus at commit a1958ba](https://github.com/tomkainz/sunus/tree/a1958ba3211c6f65dd6453ab1170574d39fbdf23), copyright 2026 tomkainz. The [original MIT license and copyright notice](app/src/main/assets/licenses/Sunus-MIT.txt) ship with both Android release packages. The adapted source files also identify the upstream project.

## Android and Google libraries

Outio builds with the [Gradle Wrapper](https://docs.gradle.org/current/userguide/gradle_wrapper.html), [Kotlin](https://github.com/JetBrains/kotlin/blob/master/license/LICENSE.txt), [Kotlin coroutines](https://github.com/Kotlin/kotlinx.coroutines/blob/master/LICENSE.txt), and [AndroidX libraries](https://github.com/androidx/androidx/blob/androidx-main/LICENSE.txt), including Compose Material 3. See the [app build configuration](app/build.gradle.kts) for direct dependency versions. The [Apache 2.0 license](app/src/main/assets/licenses/Apache-2.0.txt) ships with the app for Apache-licensed dependencies, including AndroidX, Kotlin, Guava ListenableFuture, and javax.inject.

The Android app also uses the [Google Cast Android Sender SDK](https://developers.google.com/cast/docs/android_sender/integrate), which is subject to the [Google Cast SDK terms](https://developers.google.com/cast/docs/terms). Google’s SDK retains its own terms. Its dependencies include Google’s open-source Data Transport and Firebase Encoders libraries.

## References

[Android playback capture](https://developer.android.com/media/platform/av-capture), [Sonos playback documentation](https://docs.sonos.com/docs/playback-on-sonos), [PipeWire’s RAOP documentation](https://docs.pipewire.org/page_module_raop_sink.html), [UPnP MediaRenderer specifications](https://openconnectivity.org/wp-content/uploads/2015/11/UPnP-av-MediaRenderer-Device.pdf), and the [Android audio latency measurement guide](https://source.android.com/docs/core/audio/latency/measure) informed Outio’s design. Urmia Works’ Cast to Sonos served as a product reference.

Outio is an independent app. Sonos, AirPlay, and Google Cast identify compatible products and technologies.
