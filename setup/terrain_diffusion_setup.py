#!/usr/bin/env python3
"""
Terrain Diffusion — one-click setup wizard.

Installs everything a player needs to run the Terrain Diffusion mod, with no prior
modding knowledge:

  * picks the right mod build for your computer (Windows / CUDA / CPU+CoreML),
  * installs the Fabric loader for your Minecraft version (using Minecraft's own
    bundled Java, so you don't have to install Java yourself),
  * downloads the matching Fabric API and the mod jar into your mods folder,
  * creates a ready-to-play launcher profile with enough memory,
  * optionally pre-downloads the ~2.5 GB terrain models so the first world doesn't
    appear to "freeze" while they download.

Run it with no arguments for a friendly interactive walkthrough:

    python3 terrain_diffusion_setup.py

Everything can also be scripted with flags (see --help).
"""

from __future__ import annotations

import argparse
import json
import os
import platform
import re
import shutil
import subprocess
import sys
import urllib.request
import urllib.error
from pathlib import Path

GITHUB_REPO = "xandergos/terrain-diffusion-mc"
FABRIC_META = "https://meta.fabricmc.net/v2"
FABRIC_INSTALLER_MAVEN = "https://maven.fabricmc.net/net/fabricmc/fabric-installer"
MODRINTH_API = "https://api.modrinth.com/v2"
USER_AGENT = f"{GITHUB_REPO} setup-wizard"

# --------------------------------------------------------------------------- UI

class C:
    G = "\033[32m"; Y = "\033[33m"; B = "\033[36m"; R = "\033[31m"; D = "\033[2m"; X = "\033[0m"; BOLD = "\033[1m"

def _supports_color() -> bool:
    return sys.stdout.isatty() and os.environ.get("NO_COLOR") is None

if not _supports_color():
    for _a in ("G", "Y", "B", "R", "D", "X", "BOLD"):
        setattr(C, _a, "")

def step(msg: str) -> None: print(f"{C.B}{C.BOLD}==>{C.X} {C.BOLD}{msg}{C.X}")
def ok(msg: str) -> None: print(f"  {C.G}✓{C.X} {msg}")
def warn(msg: str) -> None: print(f"  {C.Y}!{C.X} {msg}")
def fail(msg: str) -> None: print(f"  {C.R}✗{C.X} {msg}")
def info(msg: str) -> None: print(f"  {C.D}{msg}{C.X}")

def die(msg: str) -> "NoReturn":
    fail(msg)
    sys.exit(1)

def ask(prompt: str, default: str, non_interactive: bool) -> str:
    if non_interactive:
        print(f"{prompt} {C.D}[{default}]{C.X} {default}")
        return default
    try:
        reply = input(f"{prompt} {C.D}[{default}]{C.X} ").strip()
    except EOFError:
        reply = ""
    return reply or default

def ask_yes(prompt: str, default_yes: bool, non_interactive: bool) -> bool:
    if non_interactive:
        info(f"{prompt} -> {'yes' if default_yes else 'no'}")
        return default_yes
    d = "Y/n" if default_yes else "y/N"
    try:
        reply = input(f"{prompt} {C.D}[{d}]{C.X} ").strip().lower()
    except EOFError:
        reply = ""
    if not reply:
        return default_yes
    return reply in ("y", "yes")

# ----------------------------------------------------------------------- net

def _get(url: str) -> bytes:
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=60) as resp:
        return resp.read()

def _get_json(url: str):
    return json.loads(_get(url).decode("utf-8"))

def download(url: str, dest: Path, label: str | None = None) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    label = label or dest.name
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=120) as resp:
        total = int(resp.headers.get("Content-Length", 0))
        done = 0
        tmp = dest.with_suffix(dest.suffix + ".part")
        with open(tmp, "wb") as out:
            while True:
                chunk = resp.read(1 << 16)
                if not chunk:
                    break
                out.write(chunk)
                done += len(chunk)
                if total and sys.stdout.isatty():
                    pct = done * 100 // total
                    bar = "#" * (pct // 4) + "-" * (25 - pct // 4)
                    print(f"\r  {label} [{bar}] {pct:3d}%", end="", flush=True)
        if total and sys.stdout.isatty():
            print()
        tmp.replace(dest)

# ------------------------------------------------------------------- detection

def detect_platform() -> tuple[str, str]:
    return platform.system(), platform.machine().lower()

def default_minecraft_dir(system: str) -> Path:
    home = Path.home()
    if system == "Windows":
        return Path(os.environ.get("APPDATA", home / "AppData" / "Roaming")) / ".minecraft"
    if system == "Darwin":
        return home / "Library" / "Application Support" / "minecraft"
    return home / ".minecraft"

def recommend_build(system: str, available: set[str]) -> str:
    """Pick the build that needs the least setup for this OS."""
    if system == "Windows" and "windows" in available:
        return "windows"           # DirectML — any modern GPU, no extra install
    # macOS (CoreML) and everything else -> CPU build (no driver setup)
    return "cpu" if "cpu" in available else next(iter(available))

def find_bundled_java(mc_dir: Path) -> Path | None:
    """Locate a JRE shipped with the Minecraft launcher so we can run the Fabric installer."""
    runtime = mc_dir / "runtime"
    if not runtime.exists():
        return None
    exe = "java.exe" if platform.system() == "Windows" else "java"
    candidates = sorted(runtime.rglob(exe), key=lambda p: len(str(p)))
    for c in candidates:
        if "bin" in c.parts:
            return c
    return None

def find_java(mc_dir: Path) -> Path | None:
    on_path = shutil.which("java")
    if on_path:
        return Path(on_path)
    return find_bundled_java(mc_dir)

# --------------------------------------------------------------------- release

def version_key(v: str):
    """Numeric, crash-proof sort key — orders 1.21.2 < 1.21.11 and 1.21.x < 26.x correctly."""
    return [(0, int(t)) if t.isdigit() else (1, t) for t in re.split(r"[.\-+]", v)]

def sorted_versions(versions) -> list[str]:
    return sorted(set(versions), key=version_key, reverse=True)

# Matches the Fabric jar names across release schemes:
#   terrain-diffusion-mc-2.2.0-cpu+1.21.11.jar            (current single-loader releases)
#   Fabric-terrain-diffusion-mc-2.3.0-cpu+1.21.11.jar     (multiloader releases)
# Forge-/NeoForge- assets do not match this pattern and are ignored.
_ASSET_RE = re.compile(r"^(?:Fabric-)?terrain-diffusion-mc-([0-9.]+)-(cpu|cuda|windows)\+([0-9.]+)\.jar$")

def fetch_release(tag: str | None):
    url = f"https://api.github.com/repos/{GITHUB_REPO}/releases/" + (f"tags/{tag}" if tag else "latest")
    rel = _get_json(url)
    assets = {}
    for a in rel.get("assets", []):
        m = _ASSET_RE.match(a["name"])
        if m:
            assets[(m.group(3), m.group(2))] = a["browser_download_url"]  # (mc_version, build) -> url
    if not assets:
        die(f"Release {rel.get('tag_name')} has no Fabric mod jars to install.")
    return rel["tag_name"], assets

# ------------------------------------------------------------------ fabric

def latest_loader_for(mc_version: str) -> str:
    data = _get_json(f"{FABRIC_META}/versions/loader/{mc_version}")
    if not data:
        die(f"Fabric does not support Minecraft {mc_version} yet.")
    return data[0]["loader"]["version"]

def latest_installer() -> tuple[str, str]:
    for v in _get_json(f"{FABRIC_META}/versions/installer"):
        if v.get("stable"):
            return v["version"], v["url"]
    die("Could not find a stable Fabric installer.")

def install_fabric(mc_dir: Path, mc_version: str, loader: str, java: Path, work: Path) -> str:
    installer_ver, installer_url = latest_installer()
    jar = work / f"fabric-installer-{installer_ver}.jar"
    if not jar.exists():
        download(installer_url, jar, "Fabric installer")
    cmd = [str(java), "-jar", str(jar), "client",
           "-dir", str(mc_dir), "-mcversion", mc_version, "-loader", loader, "-noprofile"]
    res = subprocess.run(cmd, capture_output=True, text=True)
    if res.returncode != 0:
        info(res.stdout[-500:] + res.stderr[-500:])
        die("Fabric installer failed. See output above.")
    return f"fabric-loader-{loader}-{mc_version}"

# ------------------------------------------------------------------ fabric api

def fabric_api_for(mc_version: str) -> tuple[str, str]:
    import urllib.parse
    q = urllib.parse.quote(json.dumps([mc_version]))
    loaders = urllib.parse.quote(json.dumps(["fabric"]))
    data = _get_json(f"{MODRINTH_API}/project/fabric-api/version?game_versions={q}&loaders={loaders}")
    if not data:
        die(f"No Fabric API build found for Minecraft {mc_version}.")
    f = next(x for x in data[0]["files"] if x.get("primary"))
    return f["filename"], f["url"]

# ------------------------------------------------------------------ profile

def write_launcher_profile(mc_dir: Path, version_id: str, ram_gb: int, profile_name: str) -> None:
    profiles_path = mc_dir / "launcher_profiles.json"
    if profiles_path.exists():
        data = json.loads(profiles_path.read_text())
    else:
        data = {"profiles": {}, "settings": {}, "version": 3}
    data.setdefault("profiles", {})
    data["profiles"]["terrain-diffusion"] = {
        "name": profile_name,
        "type": "custom",
        "icon": "Bedrock",
        "lastVersionId": version_id,
        "javaArgs": f"-Xmx{ram_gb}G -Xms2G",
    }
    profiles_path.write_text(json.dumps(data, indent=2))

# ------------------------------------------------------------------ models

def download_models(mc_dir: Path) -> None:
    """Pre-fetch the terrain models so the first world doesn't appear to freeze."""
    slug = "xandergos/terrain-diffusion-30m-onnx"
    info_url = f"https://huggingface.co/api/models/{slug}"
    try:
        meta = _get_json(info_url)
    except urllib.error.URLError:
        warn("Could not reach Hugging Face; the mod will download models on first launch instead.")
        return
    rev = meta.get("sha", "main")
    files = ["base_model.onnx", "coarse_model.onnx", "decoder_model.onnx",
             "pipeline_data.json", "world_pipeline_config.json"]
    dest = mc_dir / "terrain-diffusion-models"
    for name in files:
        target = dest / name
        if target.exists() and target.stat().st_size > 0:
            ok(f"{name} already present")
            continue
        url = f"https://huggingface.co/{slug}/resolve/{rev}/{name}?download=true"
        download(url, target, name)
    ok(f"Models ready in {dest}")

# --------------------------------------------------------------------- main

def main() -> None:
    p = argparse.ArgumentParser(description="Terrain Diffusion one-click setup wizard.")
    p.add_argument("--minecraft-dir", type=Path, help="Path to your .minecraft folder")
    p.add_argument("--mc-version", help="Minecraft version to set up (e.g. 1.21.11)")
    p.add_argument("--build", choices=["cpu", "windows", "cuda"], help="Mod build variant")
    p.add_argument("--ram", type=int, help="GB of RAM to allocate to the profile")
    p.add_argument("--release", help="Specific mod release tag (default: latest)")
    p.add_argument("--download-models", action="store_true", help="Pre-download the ~2.5 GB models")
    p.add_argument("--yes", action="store_true", help="Accept all recommended defaults (non-interactive)")
    p.add_argument("--gui", action="store_true", help="Open the graphical wizard in your browser")
    p.add_argument("--no-browser", action="store_true", help="With --gui, don't auto-open the browser")
    p.add_argument("--port", type=int, default=8731, help="Port for the graphical wizard")
    args = p.parse_args()
    ni = args.yes

    # Graphical wizard: the friendliest path for non-technical users. Default when no flags given.
    if args.gui or len(sys.argv) == 1:
        system, _arch = detect_platform()
        mc_dir = (args.minecraft_dir or default_minecraft_dir(system)).expanduser()
        gui_main(mc_dir, args.release, port=args.port, open_browser=not args.no_browser)
        return

    print(f"\n{C.BOLD}Terrain Diffusion — setup wizard{C.X}")
    print(f"{C.D}AI-generated terrain for Minecraft. This will get you ready to play.{C.X}\n")

    system, arch = detect_platform()
    step(f"Detected {system} ({arch})")

    mc_dir = args.minecraft_dir or default_minecraft_dir(system)
    mc_dir = Path(ask("Minecraft folder", str(mc_dir), ni)).expanduser()
    if not mc_dir.exists():
        if ask_yes(f"{mc_dir} does not exist — create it?", True, ni):
            mc_dir.mkdir(parents=True, exist_ok=True)
        else:
            die("Need a Minecraft folder to continue.")
    ok(f"Using {mc_dir}")

    step("Finding the latest mod release")
    tag, assets = fetch_release(args.release)
    mc_versions = sorted_versions(mc for (mc, _b) in assets)
    builds_for = lambda mc: {b for (m, b) in assets if m == mc}
    ok(f"Release {tag} supports Minecraft: {', '.join(mc_versions)}")

    mc_version = args.mc_version or ask("Minecraft version", mc_versions[0], ni)
    if mc_version not in mc_versions:
        die(f"Release {tag} has no build for Minecraft {mc_version}. Available: {', '.join(mc_versions)}")
    available = builds_for(mc_version)

    build = args.build or recommend_build(system, available)
    if build not in available:
        die(f"Build '{build}' not available for {mc_version}. Available: {', '.join(sorted(available))}")
    note = {"windows": "DirectML — any modern Windows GPU, no extra setup",
            "cpu": "CPU (uses Apple CoreML automatically on Apple Silicon)",
            "cuda": "NVIDIA CUDA — requires CUDA + cuDNN (see CUDA_INSTALL.md)"}[build]
    step(f"Selected build: {C.BOLD}{build}{C.X}  {C.D}({note}){C.X}")
    if build == "cuda" and not ni:
        ask("Press Enter once you've read CUDA_INSTALL.md (or Ctrl-C to pick another build)", "", ni)

    java = find_java(mc_dir)
    if java is None:
        die("No Java found. Open the Minecraft Launcher once (so it downloads its Java), then re-run.")
    info(f"Using Java at {java}")

    work = mc_dir / ".terrain-diffusion-setup"
    work.mkdir(exist_ok=True)

    step(f"Installing Fabric loader for Minecraft {mc_version}")
    loader = latest_loader_for(mc_version)
    version_id = install_fabric(mc_dir, mc_version, loader, java, work)
    ok(f"Fabric loader {loader} installed ({version_id})")

    mods = mc_dir / "mods"
    mods.mkdir(exist_ok=True)

    step("Downloading Fabric API")
    api_name, api_url = fabric_api_for(mc_version)
    download(api_url, mods / api_name)
    ok(api_name)

    step("Downloading the Terrain Diffusion mod")
    mod_url = assets[(mc_version, build)]
    mod_name = mod_url.rsplit("/", 1)[-1].replace("%2B", "+")
    download(mod_url, mods / mod_name)
    ok(mod_name)

    ram = args.ram or int(ask("RAM to allocate (GB)", "6", ni))
    step("Creating launcher profile")
    write_launcher_profile(mc_dir, version_id, ram, "Terrain Diffusion")
    ok(f"Profile 'Terrain Diffusion' created ({ram} GB, {version_id})")

    if args.download_models or (not ni and ask_yes("Pre-download the ~2.5 GB terrain models now?", False, ni)):
        step("Downloading terrain models (~2.5 GB, one time)")
        download_models(mc_dir)

    print(f"\n{C.G}{C.BOLD}All set!{C.X}")
    print("Next steps:")
    print(f"  1. Open the {C.BOLD}Minecraft Launcher{C.X}.")
    print(f"  2. In the play menu, pick the {C.BOLD}Terrain Diffusion{C.X} profile, then Play.")
    if not (args.download_models):
        print(f"     {C.D}(The first launch downloads ~2.5 GB of models — be online and give it a few minutes.){C.X}")
    print(f"  3. Create a New World, set world type to {C.BOLD}Terrain Diffusion{C.X}, click Customize for World Scale.")
    print(f"  4. In game, run {C.BOLD}/td-explore{C.X} to open the terrain map.\n")


# --------------------------------------------------------------- graphical UI

import threading
import http.server

WIZARD_DIR = Path(__file__).resolve().parent / "wizard"
_PROGRESS = {"step": None, "completed": [], "percent": 0, "message": "Ready",
             "log": [], "done": False, "error": None}
_STATE = {}
_LOCK = threading.Lock()

def _pset(**kw):
    with _LOCK:
        _PROGRESS.update(kw)

def _plog(msg: str):
    with _LOCK:
        _PROGRESS["log"].append(msg)

def _pdone(key: str, idx: int, total: int):
    with _LOCK:
        if key not in _PROGRESS["completed"]:
            _PROGRESS["completed"].append(key)
        _PROGRESS["percent"] = int(idx * 100 / total)

def gui_build_info(mc_dir: Path, release_tag):
    system, arch = detect_platform()
    tag, assets = fetch_release(release_tag)
    mc_versions = sorted_versions(mc for (mc, _b) in assets)
    builds_by: dict[str, list[str]] = {}
    for (mc, b) in assets:
        builds_by.setdefault(mc, []).append(b)
    for v in builds_by:
        builds_by[v] = sorted(builds_by[v])
    rec = recommend_build(system, set(builds_by.get(mc_versions[0], [])))
    java = find_java(mc_dir)
    _STATE.update(assets=assets, mc_dir=mc_dir, java=java, tag=tag)
    return {"system": system, "arch": arch, "minecraft_dir": str(mc_dir),
            "mc_versions": mc_versions, "builds_by_version": builds_by,
            "recommended_build": rec, "java_found": java is not None, "tag": tag}

def run_install(opts: dict):
    try:
        mc_dir, java, assets = _STATE["mc_dir"], _STATE["java"], _STATE["assets"]
        mc_version, build, ram = opts["mc_version"], opts["build"], int(opts.get("ram", 6))
        steps = ["fabric", "fabric_api", "mod", "profile"] + (["models"] if opts.get("download_models") else [])
        total = len(steps)
        mc_dir.mkdir(parents=True, exist_ok=True)
        (mc_dir / "mods").mkdir(exist_ok=True)
        work = mc_dir / ".terrain-diffusion-setup"; work.mkdir(exist_ok=True)

        _pset(step="fabric", message=f"Installing Fabric loader for Minecraft {mc_version}…")
        _plog(f"Installing Fabric loader for {mc_version}")
        loader = latest_loader_for(mc_version)
        version_id = install_fabric(mc_dir, mc_version, loader, java, work)
        _plog(f"Fabric loader {loader} installed"); _pdone("fabric", 1, total)

        _pset(step="fabric_api", message="Downloading Fabric API…")
        name, url = fabric_api_for(mc_version); download(url, mc_dir / "mods" / name)
        _plog(name); _pdone("fabric_api", 2, total)

        _pset(step="mod", message="Downloading the Terrain Diffusion mod…")
        murl = assets[(mc_version, build)]; mname = murl.rsplit("/", 1)[-1].replace("%2B", "+")
        download(murl, mc_dir / "mods" / mname)
        _plog(mname); _pdone("mod", 3, total)

        _pset(step="profile", message="Creating launcher profile…")
        write_launcher_profile(mc_dir, version_id, ram, "Terrain Diffusion")
        _plog(f"Profile created ({ram} GB)"); _pdone("profile", 4, total)

        if opts.get("download_models"):
            _pset(step="models", message="Downloading terrain models (~2.5 GB)…")
            download_models(mc_dir); _pdone("models", 5, total)

        _pset(step="done", percent=100, message="Done", done=True)
        _plog("All set.")
    except Exception as e:  # surface any failure to the UI
        _pset(error=str(e), message=str(e)); _plog("ERROR: " + str(e))

class _Handler(http.server.BaseHTTPRequestHandler):
    def _send(self, code, body, ctype="application/json"):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path in ("/", "/index.html"):
            self._send(200, (WIZARD_DIR / "index.html").read_bytes(), "text/html; charset=utf-8")
        elif self.path == "/api/info":
            self._send(200, json.dumps(_STATE["info"]).encode())
        elif self.path == "/api/progress":
            with _LOCK:
                self._send(200, json.dumps(_PROGRESS).encode())
        else:
            self._send(404, b"{}")

    def do_POST(self):
        if self.path == "/api/install":
            length = int(self.headers.get("Content-Length", 0))
            opts = json.loads(self.rfile.read(length) or b"{}")
            with _LOCK:
                _PROGRESS.update(step=None, completed=[], percent=0, message="Starting…",
                                 log=[], done=False, error=None)
            threading.Thread(target=run_install, args=(opts,), daemon=True).start()
            self._send(200, b'{"ok":true}')
        else:
            self._send(404, b"{}")

    def log_message(self, *a):  # keep the terminal quiet
        pass

def gui_main(mc_dir: Path, release_tag, port: int = 8731, open_browser: bool = True):
    print(f"\n{C.BOLD}Terrain Diffusion — setup wizard{C.X}")
    print(f"{C.D}Preparing the graphical installer…{C.X}")
    try:
        _STATE["info"] = gui_build_info(mc_dir, release_tag)
    except urllib.error.URLError as e:
        die(f"Network error: {e}. Check your internet connection and try again.")
    server = http.server.ThreadingHTTPServer(("127.0.0.1", port), _Handler)
    url = f"http://127.0.0.1:{port}/"
    ok(f"Wizard ready at {C.BOLD}{url}{C.X}")
    if open_browser:
        import webbrowser
        try:
            webbrowser.open(url)
        except Exception:
            info("Open the link above in your browser to continue.")
    info("Keep this window open while you use the wizard. Press Ctrl-C when finished.")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nClosed.")


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("\nCancelled.")
        sys.exit(130)
    except urllib.error.URLError as e:
        die(f"Network error: {e}. Check your internet connection and try again.")
