# Terrain Diffusion — Setup Wizard

A one-click installer for players who don't want to deal with Fabric, mod jars,
or config files by hand. It auto-detects your computer, picks the right mod
build, installs the Fabric loader (using Minecraft's own bundled Java — you don't
need to install Java yourself), downloads the Fabric API and the mod, and creates
a ready-to-play launcher profile.

## Easiest way (graphical wizard)

Double-click the launcher for your operating system:

| OS | File |
|----|------|
| Windows | **Setup Terrain Diffusion.bat** |
| macOS | **Setup Terrain Diffusion.command** |
| Linux | **setup-terrain-diffusion.sh** |

It opens a small window in your browser. Pick your Minecraft version (the rest is
pre-filled with the right choices for your computer) and press **Install**. When
it's done, open the Minecraft Launcher and play the **Terrain Diffusion** profile.

> Requires Python 3, which ships with macOS and most Linux systems. On Windows,
> install it once from [python.org](https://www.python.org/downloads/) (tick
> "Add Python to PATH").

## Command line (advanced)

```bash
python3 terrain_diffusion_setup.py            # interactive text walkthrough
python3 terrain_diffusion_setup.py --gui      # graphical wizard
python3 terrain_diffusion_setup.py --help     # all options
```

Fully scriptable, e.g.:

```bash
python3 terrain_diffusion_setup.py --yes --mc-version 1.21.11 --build cpu --ram 6
```

## What it does

1. Detects your OS/CPU and recommends a build (Windows DirectML / NVIDIA CUDA /
   CPU + Apple CoreML).
2. Reads the latest GitHub **release** to find the available Minecraft versions
   and builds (so it keeps working as new versions ship).
3. Installs the matching Fabric loader, Fabric API, and mod jar, and writes a
   launcher profile with enough memory.
4. Optionally pre-downloads the ~2.5 GB terrain models so your first world
   doesn't appear to freeze while they download.

Nothing is hard-coded to a single release — it adapts to whatever the repository
publishes.
