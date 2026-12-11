# Notice

Boophis is free software: GPL-3.0-or-later (see `LICENSE`), with an additional permission under
GPL-3.0 section 7 for the Google Android Auto SDK:

> If you modify Boophis, or any covered work, by linking or combining it with the Google Android Auto
> SDK (the legacy projection library `aauto.aar`: `com.google.android.apps.auto.sdk`,
> `com.google.android.gms.car`), or a modified version of that library, containing parts covered by
> the terms of Google's license for that library, the licensors of Boophis grant you additional
> permission to convey the resulting work. Corresponding Source for a non-source form of such a
> combination need not include the source code of the Android Auto SDK.
>
> This permission covers only code whose copyright is held by the Boophis authors, not third-party
> components. If you modify Boophis, you may extend this permission to your version, but you are not
> obliged to; if you don't, delete this permission from your version.

Every third-party component in the app is under a license that allows this combination on its own
(Apache-2.0, MIT, LGPL-2.1-or-later, OFL-1.1; see below).

## Proprietary component

- **Google Android Auto SDK** (`aauto.aar`, legacy projection API: `com.google.android.apps.auto.sdk`,
  `com.google.android.gms.car`) is proprietary, © Google. Only `car-projection/` uses it,
  so that Boophis can appear in real cars when sideloaded. It is not in this repository;
  `tools/add-aauto.sh <path>` copies in a local `aauto.aar`. Without it, Boophis builds and runs on
  the phone but has no Android Auto entry.

## Development tooling

- `scripts/identity_scan.py`, `scripts/dev_setup.py` and `.githooks/` come from IrisEcho (same
  author) and keep their AGPL-3.0-or-later license. They are developer tools and not part of the app.

## Libraries (all FOSS)

- AndroidX (Jetpack Compose, Room, Car App Library, Lifecycle, Activity, Core): Apache-2.0
- AndroidX Media3 / ExoPlayer, including the Media3 FFmpeg extension in `ffmpeg-decoder/`: Apache-2.0
- FFmpeg 6.0.1 (audio decoders only, in `libffmpegJNI.so`): LGPL-2.1-or-later. No GPL or nonfree
  parts. Exact source and how to rebuild: `licenses/ffmpeg/README.md`.
- Coil: Apache-2.0
- Kotlin, kotlinx.coroutines: Apache-2.0

## Fonts

- Bricolage Grotesque (titles), © The Bricolage Grotesque Project Authors: SIL Open Font License 1.1,
  see `licenses/fonts/BricolageGrotesque-OFL.txt`.
- Atkinson Hyperlegible Next (text), © The Atkinson Hyperlegible Next Project Authors: SIL Open Font
  License 1.1, see `licenses/fonts/AtkinsonHyperlegibleNext-OFL.txt`.
