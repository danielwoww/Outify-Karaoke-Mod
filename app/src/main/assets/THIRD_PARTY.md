# What Outify Karaoke Mod is built on

Outify Karaoke Mod is a fork of [Outify](https://github.com/iTomKo/Outify) by TomKo, and is GPL-3.0 like Outify. Its source is at
https://github.com/danielwoww/Outify-Karaoke-Mod.

## Karaoke models

Both were converted to LiteRT with 16-bit weights, by `tools/karaoke-models/convert_mdx.py`. They are separate works that
come with the app; the app's GPL-3.0 does not cover them.

**Kim Vocal 2** (`Kim_Vocal_2.onnx`) by Kimberley Jensen. Finds the voices. The author allows any use of it:
https://github.com/KimberleyJensen/kmdx-net_music-source-separation/issues/3#issuecomment-5959739555

**UVR-MDX-NET Karaoke 2** (`UVR_MDXNET_KARA_2.onnx`) by Ultimate Vocal Remover (UVR) and its developers. Tells the lead
vocal from the backing vocals. UVR asks apps that use its models to honour the MIT licence by crediting UVR and its
developers: https://github.com/Anjok07/ultimatevocalremovergui#license. UVR records no separate licence for this model.

Copyright (c) 2022 Ultimate Vocal Remover

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.

## Libraries

- [librespot](https://github.com/librespot-org/librespot): MIT, Copyright (c) 2015 Paul Lietar
- [LiteRT](https://github.com/google-ai-edge/LiteRT): Apache-2.0, Google
- AndroidX, Jetpack Compose, Media3 and Material Components: Apache-2.0, Google
- The audio code follows [audio-separator](https://github.com/nomadkaraoke/python-audio-separator): MIT, Andrew Beveridge
