"""Install the DarkForest observer in a selected, trusted Docker container."""

import argparse
import io
import json
from pathlib import Path, PurePosixPath
import subprocess
import sys
import tarfile
import time


PACKAGE = Path(__file__).resolve().parents[1]


def observer_archive(key_file):
    """Include just the producer modules and the explicitly supplied ingest key."""
    buffer = io.BytesIO()
    with tarfile.open(fileobj=buffer, mode="w") as archive:
        files = [PACKAGE / "__init__.py"]
        for directory in ("events", "observers"):
            files.extend(sorted((PACKAGE / directory).glob("*.py")))
        entries = [(str(source.relative_to(PACKAGE.parent)), source, 0o644) for source in files]
        entries.append(("ingest.key", key_file, 0o600))
        for name, source, mode in entries:
            data = source.read_bytes()
            info = tarfile.TarInfo(name)
            info.size = len(data)
            info.mode = mode
            archive.addfile(info, io.BytesIO(data))
    return buffer.getvalue()


def docker(*args, **kwargs):
    return subprocess.run(["docker", *args], check=True, **kwargs)


def attach(container, args, archive):
    if args.network:
        result = docker("inspect", "--format", "{{json .NetworkSettings.Networks}}",
                        container, capture_output=True, text=True)
        if args.network not in json.loads(result.stdout):
            docker("network", "connect", args.network, container)

    destination = args.install_dir
    data = destination + "/" + args.mode
    docker("exec", container, "mkdir", "-p", "-m", "700", destination)
    # The observer holds this lock for its lifetime. A restart releases it.
    check_lock = (
        "import fcntl,sys\n"
        "try:\n"
        "    f = open(sys.argv[1], 'r')\n"
        "    fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)\n"
        "except FileNotFoundError:\n"
        "    pass\n"
        "except BlockingIOError:\n"
        "    sys.exit(42)\n"
    )
    probe = subprocess.run(["docker", "exec", container, "python3", "-c", check_lock,
                            data + "/observer.lock"], check=False)
    if probe.returncode == 42:
        return
    probe.check_returncode()
    docker("exec", "-i", container, "tar", "-xf", "-", "-C", destination, input=archive)
    docker("exec", "-d", "--workdir", destination, container,
           "python3", "-m", "darkforest.observers.observe", "--mode", args.mode,
           "--root", args.root, "--data", data, "--url", args.url,
           "--key", destination + "/ingest.key", "--since", str(args.since))


def supervise(args, archive):
    active = {}
    while True:
        try:
            result = docker("ps", "--no-trunc", "--filter", "label=" + args.watch_label,
                            "--format", "{{.ID}}", capture_output=True, text=True)
            running = result.stdout.splitlines()
            active = {cid: started for cid, started in active.items() if cid in running}
            for cid in running:
                try:
                    started = docker("inspect", "--format", "{{.State.StartedAt}}", cid,
                                     capture_output=True, text=True).stdout.strip()
                    if active.get(cid) != started:
                        attach(cid, args, archive)
                        active[cid] = started
                except subprocess.CalledProcessError:
                    print(f"Will retry attachment to {cid[:12]}.", file=sys.stderr, flush=True)
        except subprocess.CalledProcessError:
            print("Will retry Docker discovery.", file=sys.stderr, flush=True)
        time.sleep(10)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    targets = parser.add_mutually_exclusive_group(required=True)
    targets.add_argument("--container", help="attach to this running container once")
    targets.add_argument("--watch-label", help="reattach to containers carrying this Docker label (key=value)")
    parser.add_argument("--mode", choices=("claude", "canvas", "native-canvas"), required=True)
    parser.add_argument("--root", required=True, help="absolute event directory inside the container")
    parser.add_argument("--install-dir", required=True, help="private writable directory inside the container")
    parser.add_argument("--url", required=True, help="ingest URL reachable from inside the container")
    parser.add_argument("--key", required=True, type=Path, help="local ingest key file")
    parser.add_argument("--network", help="optional existing Docker network to join")
    parser.add_argument("--since", type=float, default=0, help="earliest event time, as a Unix timestamp")
    args = parser.parse_args()
    if args.watch_label and not all(args.watch_label.partition("=")):
        parser.error("--watch-label requires a label in key=value form")
    if not all(PurePosixPath(path).is_absolute() for path in (args.root, args.install_dir)):
        parser.error("--root and --install-dir must be absolute container paths")
    archive = observer_archive(args.key)
    if args.watch_label:
        supervise(args, archive)
    else:
        attach(args.container, args, archive)


if __name__ == "__main__":
    main()
