# Fork of Terrain Diffusion Mod [[Modrinth]](https://modrinth.com/mod/terrain-diffusion)

This is fork of [Terrain Diffusion MC](https://github.com/xandergos/terrain-diffusion-mc), a multiplatform Minecraft mod integrating [Terrain Diffusion](https://github.com/xandergos/terrain-diffusion).

## Changes in this fork

1. Adds support for generation of 50 vanilla overworld biomes in Minecraft version 1.21.1 by default (excluding rivers and mushroom fields), as well as compatibility for **datapacks** that modify biomes and/or add entirely new ones to the overworld. This is accomplished by rewriting the `TerrainDiffusionBiomeSource` class to add a full set of translation rules + biome location tooling.
2. Updates the ONNX runtime to version 1.32.0, which leads to ~3-4x boosts on terrain inference times, increases CoreML node coverage 90.8–94.2%, and removes the subgraph usage causing `Context leak detected, CoreAnalytics returned false` log spam on macOS.
3. Adds support for locating biomes and structures (using only coarse inference to generate new tiles).
4. Adds a new transformation to the base pipeline-output elevation to increase the prominence of high-frequency terrain relief (mountains, valleys) versus the coarse elevation base it sits on: the elevation `m` output by the pipeline is converted to a mixture of `m` and the relief residual (`m` - `m_coarse`, where `m_coarse` is the coarse elevation bilinearly interpolated over the native pixel range). With this transformation, most mountains no longer lie upon 250+-block massifs which obscure their visibility and decrease playability by forcing players to traverse large vertical distances *before* even reaching mountainous terrain.
   1. As part of this transformation, when elevation noise was added to steep slopes at `scale >= 2` in `addElevationNoise`, the output elevation is now floored at 0m to prevent that elevation noise from making low terrain into an inland pond.

## Building from Source

An internet connection is required during the build to fetch the pinned model manifest metadata from Hugging Face.

The `-windows` build requires `libs/onnxruntime-dml.jar`, which is provided as part of the repo. See [Building onnxruntime with DirectML](#building-onnxruntime-with-directml) to build from source.

### Build task layout

Use `Windows` in commands when you want the DirectML build. The old `Dml` task names still work as aliases, but the readable names are preferred.

| What you want                                      | Command                          |
| -------------------------------------------------- | -------------------------------- |
| Fabric + NeoForge, Windows/DirectML                | `./gradlew buildWindows`         |
| Fabric + NeoForge, CUDA                            | `./gradlew buildCuda`            |
| Fabric + NeoForge, CPU/CoreML                      | `./gradlew buildCpu`             |
| Every loader and every variant                     | `./gradlew buildRelease`         |
| Every loader/variant, copied into `build/release/` | `./gradlew collectReleaseJars`   |
| Fabric only, Windows/DirectML                      | `./gradlew buildFabricWindows`   |
| Fabric only, CUDA                                  | `./gradlew buildFabricCuda`      |
| Fabric only, CPU/CoreML                            | `./gradlew buildFabricCpu`       |
| Every Fabric variant                               | `./gradlew buildFabricAll`       |
| NeoForge only, Windows/DirectML                    | `./gradlew buildNeoForgeWindows` |
| NeoForge only, CUDA                                | `./gradlew buildNeoForgeCuda`    |
| NeoForge only, CPU/CoreML                          | `./gradlew buildNeoForgeCpu`     |
| Every NeoForge variant                             | `./gradlew buildNeoForgeAll`     |

Equivalent direct Gradle property calls still work:

```
./gradlew build -PuseDml=true
./gradlew build -PuseCuda=true
./gradlew build -PuseCpu=true
./gradlew :fabric:build -PuseDml=true
./gradlew :neoforge:build -PuseDml=true
```

Compatibility aliases kept for existing scripts:

```
./gradlew buildDml
./gradlew buildFabricDml
./gradlew buildNeoForgeDml
./gradlew buildAll
```

Final jars are written under each loader module:

```
fabric/build/libs/
neoforge/build/libs/
```

For release packaging, use `./gradlew collectReleaseJars`. It copies the distributable jars into:

```
build/release/fabric/
build/release/neoforge/
```

### Building onnxruntime with DirectML

**Requirements**

- [Windows 10 SDK (10.0.17134.0)](https://developer.microsoft.com/en-us/windows/downloads/sdk-archive/index-legacy) — for Windows 10 version 1803 or newer
- Visual Studio 2017 toolchain — install *Desktop development with C++* from the VS Installer
- Visual Studio 2022 toolchain — same as above
- Python 3.10+: [https://python.org/](https://python.org/)
- CMake 3.28 or higher

Keep both VS toolchains up to date. Full details at the [ONNX Runtime build docs](https://onnxruntime.ai/docs/build/inferencing.html) and the [DirectML EP requirements](https://onnxruntime.ai/docs/execution-providers/DirectML-ExecutionProvider.html#build).

**Steps**

Run all commands from the **Developer Command Prompt for VS 2022**.

```
git clone --recursive https://github.com/Microsoft/onnxruntime.git
cd onnxruntime
.\build.bat --config RelWithDebInfo --build_shared_lib --parallel --compile_no_warning_as_error --skip_submodule_sync --use_dml --build_java --build
```

The built jar appears in `java/build/`. Rename it to `onnxruntime-dml.jar` and place it in `libs/` in this repository.
