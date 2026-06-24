@echo off
REM Windows: double-click this file to open the Terrain Diffusion setup wizard.
cd /d "%~dp0"
where py >nul 2>nul && (py terrain_diffusion_setup.py --gui & goto :eof)
where python >nul 2>nul && (python terrain_diffusion_setup.py --gui & goto :eof)
echo Python 3 is required. Install it from https://www.python.org/downloads/ and try again.
pause
