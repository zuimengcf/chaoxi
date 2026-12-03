# Android audio codecs

This isolated benchmark bundles codec sources only to encode separation outputs; it does not add a CPU inference or QNN fallback path.

## LAME
- Upstream project: https://lame.sourceforge.io/
- Official source release: LAME 4.0, `lame-4.0.tar.gz`, https://sourceforge.net/projects/lame/files/lame/4.0/lame-4.0.tar.gz/download
- License: LGPL, as stated by the upstream project at https://lame.sourceforge.io/ and included in `lame-4.0/LICENSE` / `COPYING`.
- The build compiles the encoder core sources and JNI bridge into the arm64-v8a `libaudio_codecs.so`; no command-line encoder is included.

## libFLAC
- Upstream project: https://xiph.org/flac/
- Official source release: FLAC 1.5.0, `flac-1.5.0.tar.xz`, https://downloads.xiph.org/releases/flac/flac-1.5.0.tar.xz
- The libFLAC library uses Xiph.org's BSD-like license; see https://xiph.org/flac/license.html and the included `flac-1.5.0/COPYING.Xiph`.
- The build disables Ogg, tools, examples, tests, docs, and shared-library generation; only the static libFLAC encoder is linked into the arm64-v8a `libaudio_codecs.so`.

The Android app offers WAV (PCM16), MP3 (LAME, 64-320 kbps), 24-bit FLAC (libFLAC), M4A/AAC and Ogg/Opus (both via the system MediaCodec encoder). All formats are encoded directly from the separation PCM stream, not renamed WAV files.
