#!/usr/bin/env python3
"""Fixed baseline evaluation harness for Minecraft 1.21.1 datapack compatibility."""

import json
import os
import subprocess
import sys
from pathlib import Path

try:
    import orx_run as orx
except Exception:
    class _Off:
        def __getattr__(self, name):
            return self
        def __call__(self, *args, **kwargs):
            return self
        def __enter__(self):
            return self
        def __exit__(self, *exc):
            return False
    orx = _Off()


def find_java_21_home() -> str | None:
    env_home = os.environ.get("JAVA_HOME")
    if env_home and Path(env_home, "bin", "java").exists():
        out = subprocess.run(
            [str(Path(env_home, "bin", "java")), "-version"],
            capture_output=True, text=True
        )
        if 'version "21.' in (out.stdout + out.stderr):
            return env_home

    # macOS java_home lookup
    if Path("/usr/libexec/java_home").exists():
        res = subprocess.run(
            ["/usr/libexec/java_home", "-v", "21"],
            capture_output=True, text=True
        )
        if res.returncode == 0:
            candidate = res.stdout.strip()
            if candidate and Path(candidate, "bin", "java").exists():
                return candidate

    zulu21 = "/Library/Java/JavaVirtualMachines/zulu-21.jdk/Contents/Home"
    if Path(zulu21, "bin", "java").exists():
        return zulu21
    return env_home


def run_step(cmd: list[str], env: dict[str, str]) -> int:
    proc = subprocess.Popen(
        cmd,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        bufsize=1,
    )
    assert proc.stdout is not None
    for line in proc.stdout:
        sys.stdout.write(line)
        sys.stdout.flush()
    return proc.wait()


def main() -> int:
    orx.plan([
        {"phase": "build", "of": 1, "unit": "tasks"},
        {"phase": "eval", "of": 1, "unit": "suites"},
    ])

    env = os.environ.copy()
    java21 = find_java_21_home()
    if java21:
        env["JAVA_HOME"] = java21

    gradlew = "./gradlew"
    run = orx.progress(total=1, unit="tasks", phase="build")

    rc = run_step(
        [gradlew, ":fabric:compileJava", ":fabric:compileClientJava", "-PuseCpu=true", "--no-daemon", "--console=plain"],
        env,
    )
    if rc != 0:
        run.step(1, build_pass=0, overall_compat_score=0.0)
        run.flush()
        return rc
    run.step(1, build_pass=1)

    with run.phase("eval", total=1, unit="suites") as p:
        metrics_path = Path("fabric/build/eval-metrics.json")
        if metrics_path.exists():
            metrics_path.unlink()

        rc = run_step(
            [gradlew, ":fabric:test", "-PuseCpu=true", "--no-daemon", "--console=plain", "--rerun-tasks"],
            env,
        )
        if rc != 0:
            p.step(1, test_pass=0, overall_compat_score=0.0)
            p.flush()
            return rc

        if not metrics_path.exists():
            sys.stderr.write(f"Missing expected metrics file: {metrics_path}\n")
            p.step(1, test_pass=0, overall_compat_score=0.0)
            p.flush()
            return 1

        metrics = json.loads(metrics_path.read_text(encoding="utf-8"))
        metrics["test_pass"] = 1
        metrics["build_pass"] = 1
        p.step(1, **{k: v for k, v in metrics.items() if isinstance(v, (int, float))})
        p.row("summary", **metrics)

    run.flush()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
