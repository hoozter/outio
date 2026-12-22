<img src="assets/logo-purple.svg" alt="Outio" width="172">

**Play your Android audio on the speakers you already have.**

Outio sends eligible media audio from your phone to compatible speakers on the same Wi-Fi network. Pick a speaker or Sonos group, tap **Cast**, and approve Android’s audio-sharing prompt. Outio can mute the phone during playback and lets you adjust the speaker volume from the app.

<p>
  <img src="docs/screenshots/speaker-group.png" alt="Outio showing a selected speaker group and room volume controls" width="260">
  <img src="docs/screenshots/cast-delay.png" alt="Outio's Cast delay comparison with a measured range for each connection method" width="260">
</p>

## Get Outio

Outio runs on Android 10 and later. Find signed APKs under [Releases](https://github.com/hoozter/outio/releases). Connect your phone and receiver to the same Wi-Fi network before casting.

Outio supports native Sonos groups and compatible AirPlay and DLNA receivers. Google Cast support is experimental. Android lets source apps decide whether their audio can be captured, so some apps and streams cannot be sent through Outio. Audio delay varies by receiver and method.

## Documentation

- [Using Outio](docs/usage.md) covers setup, speaker groups, and the cast-delay test.
- [Building Outio](docs/build.md) covers the Android toolchain, tests, and release builds.
- [Third-party notices](THIRD_PARTY_NOTICES.md) credit the code and references behind Outio.
- [License](LICENSE) covers Outio’s original source code. [Artwork terms](assets/README.md) cover the name, wordmarks, and icons.
- [Privacy policy](https://hoozter.com/outio-privacy) explains audio access and local data.

## Feedback

This is an early release. If something goes wrong, [open an issue](https://github.com/hoozter/outio/issues) or email [hello@hoozter.com](mailto:hello@hoozter.com). Include your Android version, speaker model, connection method, and the steps that reproduce the problem.

Outio is made by [Hoozter](https://hoozter.com/).
