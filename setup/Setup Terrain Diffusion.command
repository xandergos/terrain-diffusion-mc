#!/bin/bash
# macOS: double-click this file to open the Terrain Diffusion setup wizard.
cd "$(dirname "$0")" || exit 1
if command -v python3 >/dev/null 2>&1; then
  exec python3 terrain_diffusion_setup.py --gui
fi
echo "Python 3 is required. Install it from https://www.python.org/downloads/ and try again."
read -r -p "Press Enter to close…" _
