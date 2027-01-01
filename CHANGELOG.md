# Changelog

## Outio 0.2.33

Google Play release · January 1, 2027 (build 37)

- TalkBack announces speaker selection by name and reads the on/off state of the phone mute and Sonos restore switches.
- Updated edge-to-edge handling for the status bar, navigation bar, and display cutouts on Android 15 and later.
- Updated the build to Android Gradle Plugin 9.0.1 and its newer R8 optimizer.
- The usage guide explains Sonos restore, bookmarks, and how to share a diagnostic report.

## Outio 0.2.32

Google Play release · December 30, 2026 (build 36)

- When a Sonos cast ends, Outio restores the previous groups and volume settings and resumes supported playback at the saved position. If playback cannot resume, open the saved bookmark from the notice or from About. You can turn restoration off in the menu.
- The diagnostic report now shows the support email address and opens a draft with the report included.
- The main dropdown menu has more space for labels, larger tap targets, and icons for its actions.

## Outio 0.2.29

Google Play release · December 29, 2026 (build 33)

- Preview and optionally share a diagnostic report from **About**. It includes the latest speaker scan and recent connection events to help troubleshoot missing speakers and interrupted casts.
- Outio retries Sonos discovery once if the first scan finds no Sonos rooms. When a speaker replies but a follow-up request fails, Outio can show whether it timed out or couldn't read speaker or group information.
- Delay test results now use clearer severity labels for long audio delays.

## Outio 0.2.28

Available on Google Play by December 27, 2026 (build 32)

- Fixed a port conflict that could prevent any cast from starting. Outio now uses an available port for each session.
- Casts stay ready through pauses or while waiting for audio. Native Sonos playback also has more room to recover from a brief stall.
- Google Cast finds the selected receiver again when casting starts and retries once if the receiver accepts the session but does not open the audio stream.
- The Google Cast delay test can measure delays up to 15 seconds. Multi-second results are shown in seconds and clearly marked as unsuitable for video.

## Outio 0.2.23

Changes since the 0.2.14 Google Play release.

### Sound controls

- Open **Sound** on the selected speaker or group to adjust bass, midrange, and treble. Outio remembers equalizer settings for speakers and for group playback.
- Adjust left/right balance for a single stereo output, including a Sonos stereo pair.

### Delay testing and navigation

- The main menu gives you direct access to **Delay test** and **Mute phone while casting**.
- Choose a standalone speaker and test one connection method or all available methods. Results are saved per speaker, and interrupted comparisons can be resumed.

### Casting and performance

- Improved AirPlay startup and volume handling on Sonos. Outio checks that playback has started and can try another advertised AirPlay mode if the first one fails.
- Regular casts use the consistent receiver label **Outio · Playing audio**.
- The app download is smaller. Outio reduces speaker polling in the background so it can spend less time reading idle speakers.
- Adjusted the main and Delay test screens to keep controls clear of Android’s navigation bars and display cutouts.
