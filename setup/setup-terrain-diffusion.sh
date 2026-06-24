#!/bin/bash
# Linux: run this script (or double-click in your file manager) to open the wizard.
cd "$(dirname "$0")" || exit 1
if command -v python3 >/dev/null 2>&1; then
  exec python3 terrain_diffusion_setup.py --gui
fi
echo "Python 3 is required. Install it with your package manager (e.g. sudo apt install python3) and try again."
read -r -p "Press Enter to close…" _
