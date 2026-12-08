# LessTube — Spotube audio source plugin

Lossless first, YouTube when lossless can't. An **audio source** plugin for
[Spotube](https://github.com/team-spotube/spotube) **6.1.0 or newer**.

For each track Spotube asks it to play:

1. **Lossless** (from kipavy's
   [Lossless Sources](https://github.com/kipavy/spotube-plugin-lossless-sources)):
   Monochrome, then any working hifi-api (Tidal) instance, matched by ISRC, title,
   artist and length. Each request may take 8 s, the whole stage 10 s.
2. **YouTube**, only if lossless found nothing playable: Spotube's own NewPipe
   engine, reached through the host's NewPipe API (`newpipe` capability). Matching
   is ported from Spotube's built-in YouTube source; if nothing matches well it
   plays YouTube's best guess. 20 s guard against hangs.

If neither finds the track, nothing plays; the plugin never crashes the host.

> Set **Settings → Playback → streaming format → FLAC**, or Spotube may pick a
> lossy stream even when a lossless one is offered.

## Install

Download `lesstube.smplug` from
[Releases](../../releases), then in Spotube: Settings → Plugins → install from
file. Accept the network, storage and NewPipe permissions, and select
**LessTube** as the audio plugin.

## Build

JDK 21, then:

```bash
./gradlew :lossless_sources:jvmTest
./gradlew :lossless_sources:packageProductionPlugin
# -> lossless_sources/build/distributions/plugin-production.smplug
```

## Logs

Every decision is logged with its timing under the tags `Fallback`,
`LosslessSources` and `NewPipeYouTube`, e.g.

```
[Fallback] 'Song' [lossless 3120ms]: lossless no match, falling back to YouTube
[Fallback] 'Song' [lossless 3120ms] [youtube 1840ms]: YouTube fallback, 1 candidate(s)
```

## Credits and license

AGPL-3.0-or-later (see [LICENSE](LICENSE) and [NOTICE](NOTICE)).
Built on [kipavy/spotube-plugin-lossless-sources](https://github.com/kipavy/spotube-plugin-lossless-sources)
(MIT) and Spotube's NewPipe audio source
([team-spotube/spotube](https://github.com/team-spotube/spotube), AGPL-3.0).
The lossless source list is kipavy's, kept current by their hourly probe.
