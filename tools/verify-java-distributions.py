#!/usr/bin/env python3
"""Verify repeatable extracted Java distribution archives, not Gradle run tasks."""
import hashlib
import json
import os
from pathlib import Path
import socket
import subprocess
import tarfile
import tempfile
import time
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
VERSION = "2.0.0"
APPS = ("server", "desktop")


def sha256(path):
    with path.open("rb") as data:
        return hashlib.file_digest(data, "sha256").hexdigest()


def checked_extract(path, target, root_name):
    with tarfile.open(path, "r:") as archive:
        members = archive.getmembers()
        for member in members:
            name = Path(member.name)
            if (name.is_absolute() or ".." in name.parts
                    or not name.parts or name.parts[0] != root_name
                    or not (member.isfile() or member.isdir())):
                raise ValueError(f"unexpected archive member: {member.name}")
        archive.extractall(target, filter="data")
    package = target / root_name
    if not (package / "LICENSE").is_file() or not any((package / "lib").glob("*.jar")):
        raise AssertionError(f"missing license or runtime libraries in {root_name}")
    return package


def free_ports():
    with socket.socket() as first, socket.socket() as second:
        first.bind(("127.0.0.1", 0))
        second.bind(("127.0.0.1", 0))
        return first.getsockname()[1], second.getsockname()[1]


def smoke(package, desktop, workspace):
    server = package / "bin/server"
    desktop_bin = desktop / "bin/desktop"
    help_text = subprocess.check_output([server, "--help"], cwd=workspace, text=True, timeout=15)
    if "Usage: server" not in help_text:
        raise AssertionError("extracted server launcher did not report usage")
    env = dict(os.environ, JAVA_OPTS="-Djava.awt.headless=true")
    desktop_text = subprocess.check_output(
        [desktop_bin], cwd=workspace, env=env, stderr=subprocess.STDOUT, text=True, timeout=15
    )
    if "headless" not in desktop_text.lower():
        raise AssertionError("extracted desktop launcher did not reach its headless entry point")
    tcp, ws = free_ports()
    log = workspace / "server.log"
    with log.open("w+") as output:
        process = subprocess.Popen(
            [server, "--mode=standalone", f"--tcp-port={tcp}", f"--ws-port={ws}",
             f"--storage-dir={workspace / 'server-data'}"],
            cwd=workspace, stdout=output, stderr=subprocess.STDOUT,
        )
        try:
            deadline = time.monotonic() + 20
            while time.monotonic() < deadline:
                if process.poll() is not None:
                    raise AssertionError("extracted server exited before status check")
                try:
                    with urllib.request.urlopen(f"http://127.0.0.1:{ws}/api/status", timeout=1) as result:
                        if json.load(result).get("status") == "UP":
                            break
                except (OSError, ValueError):
                    time.sleep(0.1)
            else:
                raise AssertionError("extracted server never reported UP")
            # The classpath comes exclusively from the extracted desktop
            # distribution; the native client uses the extracted server.
            subprocess.run(
                ["java", "--class-path", str(desktop / "lib/*"),
                 str(ROOT / "tools/InstalledDistributionSmoke.java"), str(tcp),
                 str(workspace / "client-data")],
                cwd=workspace, check=True, timeout=30,
            )
        except BaseException:
            output.seek(0)
            print(output.read()[-12000:])
            raise
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


def main():
    paths = {app: ROOT / app / "build/distributions" / f"{app}-{VERSION}.tar" for app in APPS}
    before = {app: sha256(path) for app, path in paths.items()}
    # A second real build, not a second hash of the same output file.
    subprocess.run(
        [str(ROOT / "gradlew"), "--rerun-tasks", ":server:distTar", ":desktop:distTar"],
        cwd=ROOT, check=True, timeout=240,
    )
    for app, path in paths.items():
        digest = sha256(path)
        if digest != before[app]:
            raise AssertionError(f"{app} distribution differs after an independent rebuild")
        print(f"{path.name} sha256={digest} bytes={path.stat().st_size}")
    with tempfile.TemporaryDirectory(prefix="vibe-install-") as directory:
        workspace = Path(directory)
        server, desktop = [
            checked_extract(paths[app], workspace, f"{app}-{VERSION}") for app in APPS
        ]
        smoke(server, desktop, workspace)
    revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    manifest = ROOT / "build/java-distributions-manifest.json"
    manifest.parent.mkdir(exist_ok=True)
    manifest.write_text(json.dumps({
        "format": "vibe-java-distributions-v1",
        "source_commit": revision,
        "version": VERSION,
        "artifacts": [
            {"path": str(path.relative_to(ROOT)), "sha256": before[app], "bytes": path.stat().st_size}
            for app, path in paths.items()
        ],
        "verified": "independent rebuild, extracted launchers, authenticated SDK message receipt",
    }, indent=2) + "\n", encoding="utf-8")
    print("Verified repeatable extracted server and desktop archives with actual SDK message delivery.")
    print(f"Distribution manifest binds both archives to {revision}")


if __name__ == "__main__":
    main()
