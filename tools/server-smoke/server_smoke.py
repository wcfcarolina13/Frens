#!/usr/bin/env python3
"""Start the built Frens jar on a throwaway headless Fabric server and report PASS or the first failure.

Normally run through Gradle: ./gradlew serverSmoke
Exit codes: 0 pass, 1 a check failed, 2 time limit reached, 3 setup is missing.
Setup (server files and the EULA) is described in README.md next to this file.
"""
import argparse
import http.server
import os
import re
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

# Only these are copied from the base folder. Never a world, config, ops list or server.properties.
BASE_PARTS = ["libraries", "versions", ".fabric/server", ".fabric/remappedJars"]
LAUNCHER = "fabric-server-launch.jar"
EXPECTED_MODE = "leveled-mapped"

PROPERTIES = """\
server-ip=127.0.0.1
server-port={port}
online-mode=false
enable-rcon=false
enable-query=false
management-server-enabled=false
level-name=world
level-type=minecraft\\:flat
generator-settings={{"biome"\\:"minecraft\\:plains","layers"\\:[{{"block"\\:"minecraft\\:bedrock","height"\\:1}},{{"block"\\:"minecraft\\:dirt","height"\\:2}},{{"block"\\:"minecraft\\:grass_block","height"\\:1}}]}}
level-seed=1
generate-structures=false
difficulty=peaceful
spawn-protection=0
view-distance=4
simulation-distance=4
pause-when-empty-seconds=0
max-players=4
"""

BAD_LINE = re.compile(r"/(ERROR|FATAL)\]|[Mm]ixin apply.*failed|Exception in (server tick loop|thread)")
# Vanilla's own complaint that main() cut it off from Mojang. Matched whole, so nothing else passes.
OFFLINE_LINE = re.compile(r"^\[[\d:]+\] \[Yggdrasil Key Fetcher/ERROR\]: Failed to request yggdrasil public key$")
PERM_LINE = re.compile(r"\[PermCheck\] operator-permission mode=(\S+)")


def check_log(text):
    """First problem the log shows, in plain words, or None."""
    for line in text.splitlines():
        if BAD_LINE.search(line) and not OFFLINE_LINE.match(line):
            when = "after startup" if "Done (" in text.split(line, 1)[0] else "during startup"
            return f"error logged {when}: {line.strip()[:300]}"
        perm = PERM_LINE.search(line)
        if perm and perm.group(1) != EXPECTED_MODE:
            return f"permission lookup used the fallback '{perm.group(1)}', expected '{EXPECTED_MODE}'"
    if not PERM_LINE.search(text):
        return "the [PermCheck] line never appeared, so Frens did not start"
    return None


def verdict(log, result, exit_code):
    """(passed, reason). The log comes first: an early error explains a later symptom."""
    problem = check_log(log)
    if problem:
        return False, problem
    if not result:
        return False, f"the server exited (code {exit_code}) before the check finished"
    if result[0] != "PASS":
        return False, result[0].removeprefix("FAIL ")
    if exit_code != 0:
        return False, f"the checks passed but the server exited with code {exit_code}"
    return True, ""


class FakeMojang(http.server.BaseHTTPRequestHandler):
    """Stands in for Mojang's services: knows nothing, and notes every name or profile lookup."""
    lookups = []

    def do_GET(self):
        self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if "/profile" in self.path:
            self.lookups.append(self.path)
        self.send_response(404)
        self.send_header("Content-Length", "0")
        self.end_headers()

    do_POST = do_GET

    def log_message(self, *args):
        pass


def free_port():
    while True:
        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            port = s.getsockname()[1]
        if port != 25565:
            return port


def setup_problem(base):
    if not (base / LAUNCHER).is_file():
        return f"{LAUNCHER} is missing from {base}"
    if len(list(base.glob("fabric-api-*.jar"))) != 1:
        return f"{base} must hold exactly one fabric-api-*.jar"
    eula = base / "eula.txt"
    if not eula.is_file() or "eula=true" not in eula.read_text().split():
        return f"the Minecraft EULA has not been accepted by a person in {eula}"
    return None


def prepare(base, run, mods, port):
    for part in BASE_PARTS:
        if (base / part).is_dir():
            shutil.copytree(base / part, run / part)
    for name in (LAUNCHER, "eula.txt"):
        shutil.copy2(base / name, run / name)
    (run / "mods").mkdir()
    (run / "home").mkdir()
    for jar in [*base.glob("fabric-api-*.jar"), *mods]:
        shutil.copy2(jar, run / "mods")
    (run / "server.properties").write_text(PROPERTIES.format(port=port))


def stop(proc):
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(10)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--java", default="java")
    ap.add_argument("--base", type=Path, default=Path(
        os.environ.get("FRENS_SMOKE_BASE", Path.home() / ".cache/frens-server-smoke")))
    ap.add_argument("--out", type=Path, required=True, help="folder for the log of the last run")
    ap.add_argument("--limit", type=int, default=120, help="seconds before the server is stopped")
    ap.add_argument("mods", type=Path, nargs="+")
    args = ap.parse_args()

    problem = setup_problem(args.base)
    if problem:
        print(f"SERVER SMOKE: NOT RUN, {problem}. See tools/server-smoke/README.md")
        return 3

    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    args.out.mkdir(parents=True, exist_ok=True)
    started = time.monotonic()
    run = Path(tempfile.mkdtemp(prefix="frens-smoke-"))
    log, result = run / "console.log", run / "smoke-result.txt"
    proc, timed_out = None, False
    mojang = http.server.ThreadingHTTPServer(("127.0.0.1", 0), FakeMojang)
    threading.Thread(target=mojang.serve_forever, daemon=True).start()
    try:
        port = free_port()
        prepare(args.base, run, args.mods, port)
        command = [args.java, "-Xmx2G", "-Djava.awt.headless=true", f"-Duser.home={run / 'home'}",
                   # No run depends on the internet or a local model: nothing listens on port 9.
                   "-Dfrens.ollamaHost=http://127.0.0.1:9",
                   *(f"-Dminecraft.api.{host}.host=http://127.0.0.1:{mojang.server_port}"
                     for host in ("auth", "account", "session", "services", "profiles")),
                   f"-Dfrens.smoke.result={result}", f"-Dfrens.smoke.limitSeconds={args.limit + 15}",
                   "-jar", LAUNCHER, "nogui"]
        with log.open("wb") as out:
            proc = subprocess.Popen(command, cwd=run, stdin=subprocess.DEVNULL, stdout=out, stderr=subprocess.STDOUT)
            print(f"SERVER SMOKE: server pid {proc.pid} on 127.0.0.1:{port}", flush=True)
            try:
                proc.wait(args.limit)
            except subprocess.TimeoutExpired:
                timed_out = True
                stop(proc)
        text = log.read_text(errors="replace")
        lines = result.read_text().splitlines() if result.is_file() else []
    finally:
        if proc:
            stop(proc)
        mojang.shutdown()
        for f in (log, result):
            if f.is_file():
                shutil.copy2(f, args.out / f.name)
        shutil.rmtree(run, ignore_errors=True)

    took = f"{time.monotonic() - started:.0f} s"
    if timed_out:
        stage = check_log(text) or (f"checks said {lines[0]}, then the server did not exit" if lines
                                    else "the checks did not finish")
        print(f"SERVER SMOKE: FAIL, {args.limit} s limit reached: {stage} (log: {args.out / log.name})")
        return 2
    passed, reason = verdict(text, lines, proc.returncode)
    if FakeMojang.lookups:
        asked = f"the server asked Mojang for {', '.join(FakeMojang.lookups)}"
        passed, reason = False, f"{reason}; {asked}" if reason else asked
    for line in lines[1:]:
        print("  " + line)
    print(f"SERVER SMOKE: PASS in {took}" if passed
          else f"SERVER SMOKE: FAIL in {took}, {reason} (log: {args.out / log.name})")
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
