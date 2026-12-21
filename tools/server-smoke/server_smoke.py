#!/usr/bin/env python3
"""Start the built Frens jar on a throwaway headless Fabric server and report PASS or the first failure.

Normally run through Gradle: ./gradlew serverSmoke, or ./gradlew serverSmokeOnline for --online
Exit codes: 0 pass, 1 a check failed, 2 time limit reached, 3 setup is missing.
Setup (server files and the EULA) is described in README.md next to this file.
"""
import argparse
import hashlib
import http.server
import json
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
import uuid
from pathlib import Path

# Only these are copied from the base folder. Never a world, config, ops list or server.properties.
BASE_PARTS = ["libraries", "versions", ".fabric/server", ".fabric/remappedJars"]
LAUNCHER = "fabric-server-launch.jar"
EXPECTED_MODE = "leveled-mapped"
SLOW_ANSWER_SECONDS = 1.5
ONLINE_STARTS = 4  # the ID move and its undo each happen at a server start; phases in OnlineSmoke.java

PROPERTIES = """\
server-ip=127.0.0.1
server-port={port}
online-mode={online}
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
        failed = result and result[0] != "PASS"
        return False, f"{problem}; {result[0].removeprefix('FAIL ')}" if failed else problem
    if not result:
        return False, f"the server exited (code {exit_code}) before the check finished"
    if result[0] != "PASS":
        return False, result[0].removeprefix("FAIL ")
    if exit_code != 0:
        return False, f"the checks passed but the server exited with code {exit_code}"
    return True, ""


class FakeMojang(http.server.BaseHTTPRequestHandler):
    """Stands in for Mojang's services and notes every name or profile lookup. It knows nobody, or
    with --online has a made-up account for every name, and then answers slowly."""
    lookups = []
    online = False
    names = {"bbbbbbbb00003000800000000000000b": "Known.Player"}  # PLAYER_ID in OnlineSmoke.java

    def do_GET(self):
        self.rfile.read(int(self.headers.get("Content-Length", 0)))
        path = self.path.split("?")[0]
        body = None
        if "/profile" in path:
            self.lookups.append(self.path)
            if self.online:
                time.sleep(SLOW_ANSWER_SECONDS)
                body = self.account(path)
        data = json.dumps(body).encode() if body else b""
        self.send_response(200 if body else 404)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    do_POST = do_GET

    def account(self, path):
        last = path.rsplit("/", 1)[1]
        if "/lookup/name/" in path:
            # The server asks in lower case; the answer has the account's own spelling.
            made_up, name = account_id(last).hex, last.title()
            self.names[made_up] = name
            return {"id": made_up, "name": name}
        # A profile by ID. "No.Session" has an account but no profile: a half-answered lookup.
        name = self.names.get(last)
        return None if name in (None, "No.Session") else {"id": last, "name": name, "properties": []}

    def do_CONNECT(self):
        """The server's https proxy: an address that is written into the code ends here too."""
        self.lookups.append(self.path)
        self.send_response(403)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def log_message(self, *args):
        pass


def account_id(name):
    """The made-up account of a name; OnlineSmoke.java works out the same one. Real ones are version 4."""
    return uuid.UUID(bytes=hashlib.md5(b"made-up account:" + name.lower().encode()).digest(), version=3)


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


def prepare(base, run, mods, port, online):
    for part in BASE_PARTS:
        if (base / part).is_dir():
            shutil.copytree(base / part, run / part)
    for name in (LAUNCHER, "eula.txt"):
        shutil.copy2(base / name, run / name)
    (run / "mods").mkdir()
    (run / "home").mkdir()
    for jar in [*base.glob("fabric-api-*.jar"), *mods]:
        shutil.copy2(jar, run / "mods")
    (run / "server.properties").write_text(PROPERTIES.format(port=port, online=str(online).lower()))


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
    ap.add_argument("--limit", type=int, default=120, help="seconds before each server start is stopped")
    ap.add_argument("--online", action="store_true",
                    help="run the bot ID checks on an online-mode server instead of the usual ones")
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
    proc, timed_out, all_lines = None, False, []
    phases = ONLINE_STARTS if args.online else 1
    FakeMojang.online = args.online
    (run / "hosts").touch()
    mojang = http.server.ThreadingHTTPServer(("127.0.0.1", 0), FakeMojang)
    threading.Thread(target=mojang.serve_forever, daemon=True).start()
    try:
        port = free_port()
        prepare(args.base, run, args.mods, port, args.online)
        command = [args.java, "-Xmx2G", "-Djava.awt.headless=true", f"-Duser.home={run / 'home'}",
                   # No run depends on the internet or a local model: nothing listens on port 9.
                   "-Dfrens.ollamaHost=http://127.0.0.1:9",
                   *(f"-Dminecraft.api.{host}.host=http://127.0.0.1:{mojang.server_port}"
                     for host in ("auth", "account", "session", "services", "profiles")),
                   # Addresses that are not settings: https goes to the stand-in, no other name resolves.
                   "-Dhttps.proxyHost=127.0.0.1", f"-Dhttps.proxyPort={mojang.server_port}",
                   f"-Djdk.net.hosts.file={run / 'hosts'}",
                   f"-Dfrens.smoke.online={str(args.online).lower()}", "-Dfrens.smoke.phase=1",
                   f"-Dfrens.smoke.result={result}", f"-Dfrens.smoke.limitSeconds={args.limit + 15}",
                   "-jar", LAUNCHER, "nogui"]
        for phase in range(1, phases + 1):
            result.unlink(missing_ok=True)
            command = [f"-Dfrens.smoke.phase={phase}" if c.startswith("-Dfrens.smoke.phase=") else c for c in command]
            with log.open("wb") as out:
                proc = subprocess.Popen(command, cwd=run, stdin=subprocess.DEVNULL, stdout=out, stderr=subprocess.STDOUT)
                print(f"SERVER SMOKE: server pid {proc.pid} on 127.0.0.1:{port}, start {phase} of {phases}", flush=True)
                try:
                    proc.wait(args.limit)
                except subprocess.TimeoutExpired:
                    timed_out = True
                    stop(proc)
            text = log.read_text(errors="replace")
            lines = result.read_text().splitlines() if result.is_file() else []
            all_lines += lines[1:]
            shutil.copy2(log, args.out / f"start-{phase}.log")
            if timed_out or not verdict(text, lines, proc.returncode)[0]:
                break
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
    for line in all_lines:
        print("  " + line)
    print(f"SERVER SMOKE: PASS in {took}" if passed
          else f"SERVER SMOKE: FAIL in {took}, {reason} (log: {args.out / log.name})")
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
