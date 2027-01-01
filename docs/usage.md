# Using Outio

## Start and stop casting

1. Connect your Android 10 or later phone and your speaker to the same Wi-Fi network.
2. Open Outio and select a speaker. Use **Rescan** if your speaker is missing.
3. Tap **Cast** and approve Android’s audio-sharing prompt. Start playback in the source app.
4. Adjust the speaker volume in Outio. You can also use the phone volume buttons while Outio is in the foreground.
5. Tap **Stop** in Outio or in its ongoing notification.

Android captures eligible playback from the current user profile. The source app controls whether its playback can be captured. Calls and notification sounds are outside Outio’s media capture.

**Menu → Settings → Mute phone while casting** controls whether Outio quiets the phone speaker while the receiver plays. Outio restores its changes when the cast ends.

## Speakers and groups

Outio discovers Sonos, AirPlay, DLNA, and Google Cast receivers on the local network. When a speaker offers more than one method, use the method picker by its name.

Native Sonos lets you cast to an existing group or choose rooms to group when casting starts. Expand a group to view individual speaker controls. AirPlay and DLNA target one receiver or a group already presented as one receiver. AirPlay receivers that require a password or persistent pairing need additional support. DLNA receivers must support live WAV. Compatible Google Cast receivers can also play audio, with delays that can reach several seconds.

Select a speaker or group and open **Sound** to adjust the equalizer. Stereo balance is available for a single selected output, including a Sonos stereo pair. Outio saves sound settings for each output.

## Resume Sonos playback

Starting in Outio 0.2.32, when casting stops, Outio attempts to restore the previous Sonos groups and volume and resume supported playback at the saved position. If playback cannot resume and a bookmark is available, tap **Open bookmark** to see where you left off.

You can turn this off under **Menu → Settings → Restore Sonos when casting stops**. With restore off, stopping leaves the cast’s group in place.

## Measure cast delay

Open **Menu → Delay test** and choose a standalone speaker. Place your phone near the named speaker with its microphone uncovered. Select one connection method or **All connection methods**, then tap **Start test**. **Resume test** continues an interrupted comparison.

Outio plays brief tones at a controlled level and restores the speaker’s original volume afterward. It keeps timing results on the phone. The chart shows the median and range from tone generation to sound at the speaker. When watching on your phone, the delay between the video and the speaker can differ from this measurement.

## Troubleshooting

If speakers are missing and Outio shows a VPN notice, check whether your VPN allows access to local devices, then rescan.

For discovery or playback problems, reproduce the issue and open **Menu → About → Diagnostic report**. The report stays on your phone until you choose to share it. Preview it first. It includes local IP addresses and recent connection events. Use the email action to send it privately to [hello@hoozter.com](mailto:hello@hoozter.com), or use **Share report** to choose another app.

You can also [open a GitHub issue](https://github.com/hoozter/outio/issues) with your speaker model and what happened.
