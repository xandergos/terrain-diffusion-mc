# Terrain Diffusion for Minecraft

[Modrinth](https://modrinth.com/mod/terrain-diffusion) · [Releases](https://github.com/xandergos/terrain-diffusion-mc/releases) · [Building from Source](#building-from-source) · [Issues](https://github.com/xandergos/terrain-diffusion-mc/issues)

This mod uses [Terrain Diffusion](https://github.com/xandergos/terrain-diffusion) to generate landscapes in Minecraft Java Edition on **Fabric** and **NeoForge**. Explore mountain ranges, follow braided rivers through lakes to the coast, or scout a seed in the built-in terrain explorer.

> The research behind this mod was accepted at **SIGGRAPH 2026**.

## Which version should I use?

**Choose one JAR for your Minecraft version and mod loader.** All four builds of the 2.5.0 release candidate use **WebGPU with automatic CPU fallback**. The same JAR works across supported operating systems and GPU brands.

| Minecraft | Java | Fabric Loader | Fabric API | NeoForge |
| --- | --- | --- | --- | --- |
| 1.21.1 | 21 | `0.16.9` | `0.109.0+1.21.1` | `21.1.80` |
| 26.1.2 | 25 | `0.18.6` | `0.145.4+26.1.2` | `26.1.2.7-beta` |

The table lists the versions used to build the mod. For example, if you play Minecraft 1.21.1 on Fabric, download `TerrainDiffusion-1.21.1-Fabric-<version>.jar` whether you use an AMD, Intel, NVIDIA or Apple GPU.

### GPU acceleration and CPU fallback

The mod currently uses ONNX Runtime’s **native WebGPU** provider for terrain inference. With the default `inference.device=auto` setting, it tries WebGPU first. If no compatible GPU is available, it uses the CPU. If a model fails on the GPU, it retries that stage on the CPU. CPU generation can take considerably longer.

| Operating system | Architectures included in each JAR |
| --- | --- |
| Windows | x64 |
| Linux | x64, ARM64 |
| macOS | Apple Silicon (ARM64) |

GPU acceleration depends on your graphics driver and the features your GPU exposes to WebGPU. The CPU fallback also requires a compatible native runtime. Intel Macs and native Windows ARM64 are currently outside the packaged targets.

You do not need to install CUDA, cuDNN or a separate GPU runtime. To see which device the mod actually used, look in `logs/latest.log` for messages such as `ONNX decoder ready on WebGPU` or `ONNX decoder ready on CPU`.

## Installation and first launch

1. Install [Fabric Loader](https://fabricmc.net/) and [Fabric API](https://modrinth.com/mod/fabric-api), or install [NeoForge](https://neoforged.net/) for your Minecraft version.
2. Download the matching mod JAR from [Releases](https://github.com/xandergos/terrain-diffusion-mc/releases) or [Modrinth](https://modrinth.com/mod/terrain-diffusion). Remove older Terrain Diffusion JARs and put the new file in your instance’s `mods/` folder.
3. Open **Create New World → World**, select **Terrain Diffusion**, then click **Customize** to choose your [per-world settings](#per-world-settings).
4. Create the world. The first time the server opens a Terrain Diffusion world, it downloads about **2.28 GB** of [official model files](https://huggingface.co/xandergos/terrain-diffusion-30m-onnx). Allow extra disk space for caches. Finding a land spawn can take a little longer if the origin is in the ocean.

In singleplayer, the built-in server runs on your computer. When you join a dedicated server, the server handles inference and model downloads.

### Per-world settings

| Setting | Default | Effect |
| --- | --- | --- |
| World scale | `2` | Choose an integer from `1` to `6`. Each block represents `30 ÷ scale` meters of terrain. |
| World floor | `Y = -64` | Choose `Y = -192` for 128 extra blocks underground. |
| Caves | Enabled | Disable cave generation for a solid underground. |

Scale 2 gives you 15 meters per block. At scale 6, the same landscape spans three times as many blocks in each horizontal direction. Mountains also grow taller, which can increase memory use and chunk generation time. Your choices are saved with the world.

### Dedicated servers

For a **new world**, set `level-type` in `server.properties` before starting the server. This example uses scale 2, the standard floor and caves.

```properties
level-type=terrain-diffusion-mc\:terrain_diffusion_scale_2
```

Replace `2` with the desired scale. Insert `deep_` before `scale` for a floor at Y = -192 and append `_solid` to disable caves. For example, `terrain-diffusion-mc\:terrain_diffusion_deep_scale_6_solid` combines all three options.

## Exploring the world

Run `/td-explore` in-game and open the link in chat. The overview starts at the X and Z coordinates where you ran the command.

1. Click the overview on the left to inspect an area. Use the climate filters to narrow your search.
2. In the **Detail Map**, choose **Relief** for raw elevation or **Biomes** for the biome legend, rivers and lakes.
3. Click the detail map to get a `/tp X Y Z` command. Click the command to copy it.

Views from 256 to 1,024 blocks use the same detailed terrain as chunk generation. The 4,096 and 8,192 block views are regional estimates. Zoom in to check a river or shoreline.

The explorer listens on `127.0.0.1:19801` by default. On a dedicated server, the command requires operator permissions and the link points to the server machine.

## Configuration

The mod creates [`config/terrain-diffusion-mc.properties`](common/src/main/resources/terrain-diffusion-mc.properties) on first launch. Edit it on the machine generating the world, then restart Minecraft or the server.

```properties
# auto tries WebGPU first. Use cpu to skip GPU discovery.
inference.device=auto
inference.gpu_index=0

# 0 selects up to 8 CPU threads automatically. Batch size ranges from 1 to 4.
inference.threads=0
inference.batch_size=4

# Release idle model sessions after 45 seconds. Set to 0 to keep them loaded.
inference.idle_seconds=45

# Memory and per-world disk cache budgets in MiB
cache.tensor_mib=48
cache.terrain_mib=24
cache.disk_mib=512
cache.prefetch=true

# Local explorer and land spawn search
explorer.port=19801
spawn_search.initial_size=16
spawn_search.max_size=128
```

### Model storage and offline use

Both Minecraft versions, both loaders and development instances share `~/.terrain-diffusion/models/sha256/` under the same OS account. The mod checks file sizes and SHA-256 hashes, reuses valid files from older installations and resumes interrupted downloads.

To supply your own local copy, set `TERRAIN_DIFFUSION_MODEL_DIR` to a directory containing all five files listed in the [model manifest](common/src/main/resources/model-assets-manifest.json). The JVM argument `-DterrainDiffusion.modelDir=/absolute/path/to/models` takes precedence. Add `-DterrainDiffusion.offline=true` to prevent model downloads.

## Common issues

**Terrain generation runs on the CPU.** Check the device messages in `logs/latest.log`. Keep `inference.device=auto`, update your graphics driver and check `inference.gpu_index` if you have multiple GPUs. The first adapter is index `0`.

**The game runs out of memory.** For GPU memory pressure, try `inference.batch_size=2` or `1`. For `Java heap space` errors, check the Java heap allocated by your launcher or server. Large world scales and long view distances increase memory use.

**Model verification fails.** Check free disk space, write permissions and the first error in the log. If you configured an offline directory, check that it contains all five files directly and that they match the pinned revision.

If the problem persists, [open an issue](https://github.com/xandergos/terrain-diffusion-mc/issues/new) with your Minecraft version, loader, mod version, OS, GPU, relevant log excerpt and steps to reproduce. For terrain issues, include the seed, scale and coordinates.

## Building from Source

Use **JDK 21 for Minecraft 1.21.1** and **JDK 25 for Minecraft 26.1.2**. Each version has its own Gradle wrapper. The first build needs internet access to fetch dependencies. The [shared build script](gradle/terrain.gradle) verifies and packages ONNX Runtime and the native WebGPU provider. You can build all four JARs without downloading the model weights.

### Build all four JARs

Start at the repository root. Replace the example paths with your JDK installation directories.

**Linux or macOS with Bash**

```bash
export JAVA21_HOME="/path/to/jdk-21"
export JAVA25_HOME="/path/to/jdk-25"
chmod +x build-all.sh versions/1.21.1/gradlew versions/26.1.2/gradlew
./build-all.sh
```

On macOS you can use `/usr/libexec/java_home -v 21` and `/usr/libexec/java_home -v 25` to find the JDK paths.

**Windows with PowerShell**

```powershell
$env:JAVA21_HOME = 'C:\Program Files\Java\jdk-21'
$env:JAVA25_HOME = 'C:\Program Files\Java\jdk-25'
.\build-all.cmd
```

### Build one Minecraft version

Only the matching JDK is required. From the repository root, choose one of the following commands after setting the corresponding JDK variable above.

**Linux or macOS with Bash**

```bash
# Minecraft 1.21.1
JAVA_HOME="$JAVA21_HOME" ./versions/1.21.1/gradlew -p versions/1.21.1 :fabric:remapJar :neoforge:jar

# Minecraft 26.1.2
JAVA_HOME="$JAVA25_HOME" ./versions/26.1.2/gradlew -p versions/26.1.2 :fabric:jar :neoforge:jar
```

**Windows with PowerShell**

```powershell
# Minecraft 1.21.1
$env:JAVA_HOME = $env:JAVA21_HOME
.\versions\1.21.1\gradlew.bat -p .\versions\1.21.1 :fabric:remapJar :neoforge:jar

# Minecraft 26.1.2
$env:JAVA_HOME = $env:JAVA25_HOME
.\versions\26.1.2\gradlew.bat -p .\versions\26.1.2 :fabric:jar :neoforge:jar
```

For a single loader, keep only its Gradle task. Fabric uses `:fabric:remapJar` on 1.21.1 and `:fabric:jar` on 26.1.2. NeoForge uses `:neoforge:jar` on both versions. Find the installable JARs in the following directories.

| Minecraft | Fabric | NeoForge |
| --- | --- | --- |
| 1.21.1 | `versions/1.21.1/fabric/build/libs/` | `versions/1.21.1/neoforge/build/libs/` |
| 26.1.2 | `versions/26.1.2/fabric/build/libs/` | `versions/26.1.2/neoforge/build/libs/` |

## Notes for mod developers

Start with [BiomeClassifier.java](common/src/main/java/com/github/xandergos/terraindiffusionmc/pipeline/BiomeClassifier.java) to change how elevation, climate and slope map to Minecraft biomes. You can tune those rules without retraining the terrain model. Compare the same seed and coordinates in the explorer and in a new world.

The [common module](common/src/main) contains world generation, inference and the explorer. The [loader modules](loaders/) provide the entry points. The [version directories](versions/) contain the Minecraft API adapters and Gradle projects.

 · [Mod license](LICENSE) ·