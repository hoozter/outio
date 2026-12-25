# Using Outio

## Start and stop casting

1. Connect your Android 10 or later phone and your speaker to the same Wi-Fi network.
2. Open Outio and select a speaker. Use **Rescan** if your speaker is missing.
3. Tap **Cast** and approve Android’s audio-sharing prompt. Start playback in the source app.
4. Adjust the speaker volume in Outio. You can also use the phone volume buttons while Outio is in the foreground.
5. Tap **Stop** in Outio or in its ongoing notification.

Android captures eligible playback from the current user profile. The source app controls whether its playback can be captured. Calls and notification sounds are outside Outio’s media capture.

**Menu → Mute phone while casting** controls whether Outio quiets the phone speaker while the receiver plays. Outio restores its changes when the cast ends.

## Speakers and groups

Outio discovers Sonos, AirPlay, DLNA, and Google Cast receivers on the local network. When a speaker offers more than one method, use the method picker by its name.

Native Sonos lets you cast to an existing group or choose rooms to group when casting starts. Expand a group to view individual speaker controls. Normal Stop preserves the resulting Sonos group. AirPlay and DLNA target one receiver or a group already presented as one receiver. AirPlay receivers that require a password or persistent pairing need additional support. DLNA receivers must support live WAV. Google Cast support is experimental.

Select a speaker or group and open **Sound** to adjust the equalizer. Stereo balance is available for a single selected output, including a Sonos stereo pair. Outio saves sound settings for each output.

## Measure cast delay

Open **Menu → Delay test** and choose a standalone speaker. Place your phone near the named speaker with its microphone uncovered. Select one connection method or **All connection methods**, then tap **Start test**. **Resume test** continues an interrupted comparison.

Outio plays brief tones at a controlled level and restores the speaker’s original volume afterward. It keeps timing results on the phone. The chart shows the median and range from tone generation to sound at the speaker. Video apps can have a different audio-to-video offset.

If discovery or playback fails, send the Android version, receiver model, chosen connection method, and reproduction steps through [GitHub Issues](https://github.com/hoozter/outio/issues) or [email](mailto:hello@hoozter.com).
