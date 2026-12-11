# FFmpeg in Boophis

Boophis's audio fallback (`ffmpeg-decoder/`, used for AC3, EAC3, DTS and TrueHD when the phone has no
decoder of its own) contains parts of **FFmpeg 6.0.1**, statically linked into `libffmpegJNI.so`.

- License: GNU Lesser General Public License, version 2.1 or later (`COPYING.LGPLv2.1`, and FFmpeg's
  own `LICENSE.md`). FFmpeg was configured without `--enable-gpl`, `--enable-nonfree` and
  `--enable-version3`; the build script fails if the result isn't "LGPL version 2.1 or later".
- Decoders: flac, alac, pcm_mulaw, pcm_alaw, mp3, aac, ac3, eac3, dca, mlp, truehd. Nothing else.
- Exact source: `ffmpeg-6.0.1.tar.xz`, sha256
  `9b16b8731d78e596b4be0d720428ca42df642bb2d78342881ff7f5bc29fc9623`, from
  <https://ffmpeg.org/releases/ffmpeg-6.0.1.tar.xz> (signed with FFmpeg's release key). The same
  tarball is published next to each Boophis release that ships the decoder.
- Build: `tools/build-ffmpeg-decoder.sh` downloads that tarball and Media3 1.9.4, builds FFmpeg with
  Media3's unmodified `build_ffmpeg.sh`, links `libffmpegJNI.so` for every ABI and writes
  `ffmpeg-decoder/BUILD-INFO.txt` (versions, configure line, output hashes). The output is
  byte-for-byte reproducible with the pinned NDK.
- Relinking: the JNI wrapper's source (`ffmpeg-decoder/jni/`) and the rest of Boophis are in this
  repository, so you can rebuild the library against a modified FFmpeg and rebuild the APK.
