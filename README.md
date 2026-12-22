# Ingot Companion

[![CI](https://github.com/0deans/ingot-companion/actions/workflows/ci.yml/badge.svg)](https://github.com/0deans/ingot-companion/actions/workflows/ci.yml)
[![Latest Release](https://img.shields.io/github/v/release/0deans/ingot-companion?color=34d399&labelColor=16211a)](https://github.com/0deans/ingot-companion/releases/latest)
[![License: GPL-3.0](https://img.shields.io/badge/license-GPL--3.0-f5c469?labelColor=16211a)](LICENSE)

Server-side companion plugin and mod for [Ingot](https://github.com/0deans/ingot). Feeds Ingot's live world map directly from server memory without saving or modifying the world.

## Supported Servers

| Artifact | Server Families | Minecraft | Java Bytecode |
| --- | --- | --- | --- |
| `ingot-companion-paper.jar` | Paper, Purpur, Folia | `1.20.1+` | Java 17 |
| `ingot-companion-fabric.jar` | Fabric, Quilt | `26.1+` | Java 25 |

Fabric/Quilt targets `26.1+` because Minecraft is unobfuscated from `26.1` onward, allowing the mod to compile directly against Mojang's names without remapping or Loom. Paper/Purpur/Folia uses Paper's region schedulers so one JAR runs across all three.

Ingot downloads these JARs on demand from GitHub Releases, verifies `SHA256SUMS.txt` and archive metadata, and caches them locally.

## How It Works

- Tracks chunk loads, block changes (event-driven + periodic player-area sweep on Paper; `LevelChunk.setBlockState` mixin on Fabric), and unloads.
- Encodes the surface down to the first opaque block (walking below the bedrock roof in the Nether) into Ingot's **IGC v1** big-endian binary format (`"IGC" + version byte`, palette, 256 columns of coalesced block runs).
- Writes atomically via a unique temp file (with a `REPLACE_EXISTING` fallback if atomic moves are unsupported) to `.ingot/live/<namespace>/<dimension>/<rx>.<rz>/<cx>.<cz>.bin`.
- Uses a bounded LRU `Tracker` (`16,384` chunks per dimension, `2s` minimum write interval, CRC32C hash dedup) to keep CPU, disk I/O, and memory usage flat.
- Never bundles upstream Paper, Mojang, or Mixin classes; each JAR includes `META-INF/LICENSE`.

## Project Layout

```text
common/   # Shared IGC v1 encoder, bounded LRU tracker, atomic writer, and JUnit 5 tests
paper/    # Paper / Purpur / Folia plugin (region schedulers)
fabric/   # Fabric / Quilt server mod (mixins against MC 26.1+)
gradle/   # Version catalog and Gradle wrapper
```

## Building & Testing

Requires **JDK 25+** (Gradle compiles `common` and `paper` with `--release 17`, and `fabric` with `--release 25`).

```bash
./gradlew check distJars
```

On Windows:

```powershell
.\gradlew.bat check distJars
```

The first build downloads Paper API, Sponge Mixin, and the official Minecraft `26.1` server jar (verified against Mojang's SHA-1). Reproducible artifacts are written to `dist/`:

- `dist/ingot-companion-paper.jar`
- `dist/ingot-companion-fabric.jar`
- `dist/SHA256SUMS.txt`

Override the build version with `COMPANION_VERSION=1.2.0` (a leading `v` is stripped) or `-PcompanionVersion=1.2.0`.

## Releasing

1. Update `version` in `gradle.properties` (keeps local builds aligned with tags).
2. Push a version tag:

```bash
git tag v1.2.0
git push origin v1.2.0
```

The `Release` workflow runs tests, builds reproducible JARs, verifies checksums/metadata/contents, and publishes `ingot-companion-paper.jar`, `ingot-companion-fabric.jar`, and `SHA256SUMS.txt` to the GitHub Release. It can also be run manually via `workflow_dispatch`.

## Related

- Main launcher & server host: [0deans/ingot](https://github.com/0deans/ingot)
- Website: [ingot.0dean.me](https://ingot.0dean.me)

## License

Released under the [GNU General Public License v3.0](LICENSE).

Independent open-source software. Not affiliated with or approved by Mojang or Microsoft.
