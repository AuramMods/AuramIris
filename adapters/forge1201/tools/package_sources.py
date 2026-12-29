"""Package a Forge 47 release from the repository root. See docs/release-sources.md."""
import argparse
import hashlib
import io
from pathlib import Path
import subprocess
from zipfile import ZipFile, ZipInfo


def git(*args):
    return subprocess.check_output(["git", *args])


def write(archive, name, data, mode=0o100644):
    # Stored entries, fixed epoch and explicit Unix modes give repeatable ZIP bytes.
    entry = ZipInfo(name)
    entry.create_system = 3
    entry.external_attr = mode << 16
    archive.writestr(entry, data)


def export_project(archive, commit):
    # Read the actual blobs. Checkout filters, local files and export-ignore do not apply.
    tree = git("ls-tree", "-rz", "--full-tree", commit)
    with subprocess.Popen(["git", "cat-file", "--batch"], stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE) as process:
        try:
            for record in tree.rstrip(b"\0").split(b"\0"):
                metadata, path = record.split(b"\t", 1)
                mode, kind, oid = metadata.split()
                if kind == b"commit" and path == b"studio":
                    continue  # Separate editor, unused by this runtime.
                if kind != b"blob":
                    raise ValueError(f"Unpackaged Git entry: {record!r}")
                process.stdin.write(oid + b"\n")
                process.stdin.flush()
                header = process.stdout.readline().split()
                if header[:2] != [oid, b"blob"]:
                    raise ValueError(f"Cannot read {path!r}: {header!r}")
                content = process.stdout.read(int(header[2]))
                if process.stdout.read(1) != b"\n":
                    raise ValueError(f"Incomplete Git blob for {path!r}")
                write(archive, "AuramIris/" + path.decode(), content, int(mode, 8))
        finally:
            process.stdin.close()
    if process.returncode:
        raise subprocess.CalledProcessError(process.returncode, process.args)


def export_dependencies(archive, cache):
    lock = Path(__file__).with_name("release-sources.lock").read_bytes()
    write(archive, "dependencies/release-sources.lock", lock)
    for line in lock.decode().splitlines():
        expected, name, url = line.split()
        if cache:
            data = (cache / name).read_bytes()
        else:
            data = subprocess.check_output([
                "curl", "--fail", "--silent", "--show-error", "--location",
                "--proto", "=https", "--max-time", "120", "--retry", "1", url,
            ])
        actual = hashlib.sha256(data).hexdigest()
        if actual != expected:
            raise ValueError(f"{name}: expected SHA-256 {expected}, got {actual}")
        write(archive, "dependencies/" + name, data)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("revision", help="AuramIris commit used for the binary")
    parser.add_argument("output", type=Path, help="new companion ZIP path")
    parser.add_argument("--offline", type=Path, help="extracted dependencies directory from a previous companion")
    args = parser.parse_args()
    commit = git("rev-parse", "--verify", "--end-of-options",
                 args.revision + "^{commit}").decode().strip()
    result = io.BytesIO()
    with ZipFile(result, "w") as archive:
        write(archive, "COMMIT.txt", (commit + "\n").encode())
        export_project(archive, commit)
        export_dependencies(archive, args.offline)
    with args.output.open("xb") as out:
        out.write(result.getbuffer())
    print(f"{hashlib.sha256(result.getbuffer()).hexdigest()}  {args.output}")


if __name__ == "__main__":
    main()
