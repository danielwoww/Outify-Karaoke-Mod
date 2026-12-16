<div align="center">
  <h1>Outify Karaoke Mod</h1>
  <p>
    <strong>Live Karaoke for your Spotify music, on your phone</strong><br />
    A fork of <a href="https://github.com/iTomKo/Outify">Outify</a>, the open source Material 3 Spotify client built on <a href="https://github.com/librespot-org/librespot">librespot</a>
  </p>

  [![Latest release](https://img.shields.io/github/v/release/danielwoww/Outify-Karaoke-Mod?style=for-the-badge&label=release)](https://github.com/danielwoww/Outify-Karaoke-Mod/releases/latest)
  [![Downloads](https://img.shields.io/github/downloads/danielwoww/Outify-Karaoke-Mod/total?style=for-the-badge)](https://github.com/danielwoww/Outify-Karaoke-Mod/releases)
  [![License](https://img.shields.io/github/license/danielwoww/Outify-Karaoke-Mod?style=for-the-badge)](./LICENSE)

  [Download](https://github.com/danielwoww/Outify-Karaoke-Mod/releases/latest) · [Report a problem](https://github.com/danielwoww/Outify-Karaoke-Mod/issues/new/choose) · [Technical details](./docs/TECHNICAL.md)
</div>

<p align="center">
  <img src="docs/images/karaoke-player.jpg" alt="The player with karaoke on: a slider for how much of the vocals to remove, and a button to remove the backing vocals too" width="300">
</p>

> [!NOTE]
> Don't expect perfect quality. An AI model takes the vocals out of the finished song while it plays. Some songs work very
> well, some don't.
>
> This is an early hobby project, tested on 2 devices.

## Features

- **Takes out the lead singer** while a song plays, with synced lyrics to sing along to. It happens on your phone,
  without a server. Starting a song or seeking takes a moment longer than usual.
- **A slider** for how much of the vocals to remove, from the original song to none at all.
- **Backing vocals** can stay, or go too.
- **Everything else from Outify**: search, playlists, albums, your library, queue and radio, Spotify Connect, Jams.

## What you need

- **Spotify Premium**
- Android 8 or newer
- A phone with a fast GPU and plenty of memory: karaoke uses up to about 1 GB while music plays. Slower phones fall back to
  a simpler mode, or say they're too slow.

| Tested on | Chip | Speed (above 1x keeps up) |
|---|---|---|
| realme RMX5061 | MediaTek Dimensity (MT6989) | 5.4x |
| Xiaomi Mi 11 | Snapdragon 888 | 2.9x |

Karaoke works on music played by your phone, not when Outify Karaoke Mod controls another device.

## Install

Download the APK from the [latest release](https://github.com/danielwoww/Outify-Karaoke-Mod/releases/latest). `arm64-v8a` fits most
phones. It installs next to Outify and the
[Nightcore Mod](https://github.com/danielwoww/Outify-Nightcore-Mod), and you log in with your Spotify account.

## How it was built

Outify plays Spotify through librespot, so the decoded music passes through the app itself. This mod adds a stop on the way
to the speaker:

1. **Read ahead.** The app decodes up to 12 seconds ahead of what you hear, which leaves time to work on the music.
2. **Find the voices.** The music is turned into a spectrum, about 6 seconds at a time. The first model, *Kim Vocal 2*,
   picks out everything that's sung.
3. **Split them.** The second model, *UVR-MDX-NET Karaoke 2*, divides those voices into lead and backing vocals. Giving it
   only the voices works better than giving it the whole song: about 1.5 dB closer to the real music, on test clips with
   hardly any backing vocals.
4. **Mix while playing.** The app keeps three versions of each moment: the song, the song without lead vocal, and the music
   alone. The slider and the button only change how those are mixed, so you hear the difference at once.
5. **Stay in sync.** The lyrics, title and progress bar follow what you hear, not what's being decoded.

The two models were made for desktop programs. For this app they were converted to
[LiteRT](https://github.com/google-ai-edge/LiteRT), so they run on the phone's GPU, and stored at half their size (60 MB
together) without a measurable loss on real songs. The app's audio code is tested against
[audio-separator](https://github.com/nomadkaraoke/python-audio-separator), a well-known desktop tool, and gives practically
the same result.

More detail is in [docs/TECHNICAL.md](./docs/TECHNICAL.md).

## Building it yourself

See [docs/TECHNICAL.md](./docs/TECHNICAL.md), and [tools/karaoke-models](./tools/karaoke-models/README.md) for the models.

## Credits

- [Outify](https://github.com/iTomKo/Outify) by TomKo, the app this is built on. Please report problems with Outify Karaoke Mod
  [here](https://github.com/danielwoww/Outify-Karaoke-Mod/issues/new/choose), not to Outify.
- [librespot](https://github.com/librespot-org/librespot) for Spotify streaming
- **Kim Vocal 2** by [Kimberley Jensen](https://github.com/KimberleyJensen), the model that finds the voices
- **UVR-MDX-NET Karaoke 2** by [Ultimate Vocal Remover](https://github.com/Anjok07/ultimatevocalremovergui) and its
  developers, the model that tells lead from backing vocals
- [audio-separator](https://github.com/nomadkaraoke/python-audio-separator), whose audio code this follows
- Outify's translators on [Weblate](https://translate.codeberg.org/engage/outify/)

## Licence and disclaimer

[GPL-3.0](./LICENSE), like Outify. The models have their own terms: see
[THIRD_PARTY.md](./app/src/main/assets/THIRD_PARTY.md). Not affiliated with Spotify, Google, librespot, Outify or UVR. Using
this app **can** be against Spotify's Terms of Service. Use at your own risk.
