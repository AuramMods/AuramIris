"""Package a Forge 47 release and its matching offline Studio sources.

See adapters/forge1201/docs/release-sources.md.  The normal project export
is read from Git.  The Studio editor is a separate repository, so its exact
verified archive and the small source overlay are supplied explicitly.
"""
from __future__ import annotations

import argparse
import hashlib
import io
from pathlib import Path, PurePosixPath
import stat
import subprocess
import tarfile
from zipfile import ZipFile, ZipInfo


STUDIO_REVISION = "8c2953629c908931c32347d971ad276f077238c3"
STUDIO_ARCHIVE_SHA256 = "290ac075813b0f43bbbb12555ef210fe67e0d53a27b2459a9368978b7622b673"
STUDIO_OVERLAY_FILES = (
    "LICENSE",
    "IrisDimensions-license.txt",
    "README.md",
    "manifest.json",
    "overlays/10-webnames.patch",
    "overlays/20-webmedia.patch",
    "overlays/30-previewui.patch",
    "tool/package_web.py",
    "tool/reconstruct.py",
    "tools/forge_media.py",
    "tool/shape-credits.txt",
    "app/lib/assets/forge/CREDITS.txt",
    "app/lib/assets/forge/LICENSE.txt",
    "overlays/20-webmedia/files/app/lib/assets/land.gz",
    "overlays/20-webmedia/files/app/lib/assets/media.gz",
)


def git(*args: str) -> bytes:
    return subprocess.check_output(["git", *args])


def digest_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def write(archive: ZipFile, name: str, data: bytes, mode: int = 0o100644) -> None:
    # Stored entries, fixed epoch and explicit Unix modes give repeatable ZIP bytes.
    entry = ZipInfo(name)
    entry.create_system = 3
    entry.external_attr = mode << 16
    archive.writestr(entry, data)


def safe_relative(name: str) -> PurePosixPath:
    if not name or "\\" in name:
        raise ValueError(f"unsafe archive member {name!r}")
    path = PurePosixPath(name)
    if path.is_absolute() or any(part in ("", ".", "..") for part in path.parts):
        raise ValueError(f"unsafe archive member {name!r}")
    return path


def export_project(archive: ZipFile, commit: str) -> None:
    # Read actual blobs. Checkout filters, local files and export-ignore do not apply.
    tree = git("ls-tree", "-rz", "--full-tree", commit)
    with subprocess.Popen(
        ["git", "cat-file", "--batch"],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
    ) as process:
        assert process.stdin is not None
        assert process.stdout is not None
        try:
            for record in tree.rstrip(b"\0").split(b"\0"):
                metadata, path = record.split(b"\t", 1)
                mode, kind, oid = metadata.split()
                if kind == b"commit" and path == b"studio":
                    # The submodule is replaced by the explicitly pinned Studio archive.
                    continue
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


def read_studio_archive(source: Path, revision: str) -> tuple[bytes, list[tuple[str, bytes, int]]]:
    if source.is_symlink() or not source.is_file():
        raise ValueError(f"Studio archive is not a regular file: {source}")
    data = source.read_bytes()
    actual = digest_bytes(data)
    if actual != STUDIO_ARCHIVE_SHA256:
        raise ValueError(
            f"Studio archive hash differs from the verified {STUDIO_REVISION} archive: "
            f"expected {STUDIO_ARCHIVE_SHA256}, got {actual}"
        )
    if revision != STUDIO_REVISION:
        raise ValueError(f"Studio revision must be {STUDIO_REVISION}, got {revision}")

    members: list[tuple[str, bytes, int]] = []
    seen: set[str] = set()
    with tarfile.open(fileobj=io.BytesIO(data), mode="r:*") as archive:
        for member in archive.getmembers():
            raw_name = member.name.rstrip("/")
            if not raw_name:
                continue
            path = safe_relative(raw_name)
            if path.parts and path.parts[0] == "studio":
                path = PurePosixPath(*path.parts[1:])
            if not path.parts:
                continue
            if member.isdir():
                continue
            if member.issym() or member.islnk() or not member.isfile():
                raise ValueError(f"Studio archive contains a non-regular member: {member.name}")
            key = path.as_posix()
            if key in seen:
                raise ValueError(f"Studio archive contains duplicate member: {key}")
            seen.add(key)
            stream = archive.extractfile(member)
            if stream is None:
                raise ValueError(f"Cannot read Studio archive member: {member.name}")
            members.append((key, stream.read(), stat.S_IMODE(member.mode) or 0o644))
    required = {".gitmodules", "LICENSE", "IrisDimensions-license.txt", "README.md", "app/pubspec.lock", "web/pubspec.lock"}
    missing = sorted(required - {name for name, _, _ in members})
    if missing:
        raise ValueError(f"Studio archive is missing required source files: {', '.join(missing)}")
    return data, sorted(members, key=lambda item: item[0].encode())


def export_studio(archive: ZipFile, studio_archive: Path, revision: str, overlay: Path | None) -> None:
    data, members = read_studio_archive(studio_archive, revision)
    prefix = f"studio-source/studio-{revision}"
    write(archive, f"{prefix}.tar", data)
    manifest = [
        f"revision {revision}",
        f"archive_sha256 {digest_bytes(data)}",
        "archive_format tar",
        "source_root studio/",
        "",
    ]
    for name, content, _ in members:
        manifest.append(f"{digest_bytes(content)}  {name}")
    write(archive, f"studio-source/studio-{revision}.sha256", ("\n".join(manifest) + "\n").encode())

    if overlay is None:
        raise ValueError("--studio-overlay is required with --studio-archive")
    if overlay.is_symlink() or not overlay.is_dir():
        raise ValueError(f"Studio overlay is not a directory: {overlay}")
    overlay_hashes = []
    for relative in STUDIO_OVERLAY_FILES:
        path = overlay / relative
        if path.is_symlink() or not path.is_file():
            raise ValueError(f"Studio overlay is missing a regular file: {relative}")
        content = path.read_bytes()
        target = f"studio-source/overlay/{relative}"
        write(archive, target, content, stat.S_IMODE(path.stat().st_mode) | stat.S_IFREG)
        overlay_hashes.append(f"{digest_bytes(content)}  {relative}")
    write(
        archive,
        "studio-source/overlay.sha256",
        ("\n".join(overlay_hashes) + "\n").encode(),
    )


def export_dependencies(archive: ZipFile, cache: Path | None) -> None:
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
        actual = digest_bytes(data)
        if actual != expected:
            raise ValueError(f"{name}: expected SHA-256 {expected}, got {actual}")
        write(archive, "dependencies/" + name, data)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("revision", help="AuramIris commit used for the binary")
    parser.add_argument("output", type=Path, help="new companion ZIP path")
    parser.add_argument("--offline", type=Path, help="extracted dependencies directory from a previous companion")
    parser.add_argument("--studio-archive", type=Path, help="verified tar archive of Studio revision 8c295362...")
    parser.add_argument("--studio-revision", help="exact Studio revision represented by --studio-archive")
    parser.add_argument("--studio-overlay", type=Path, help="tracked Studio web source overlay directory")
    args = parser.parse_args()
    if (args.studio_archive is None) != (args.studio_revision is None):
        parser.error("--studio-archive and --studio-revision must be supplied together")
    if args.studio_overlay is not None and args.studio_archive is None:
        parser.error("--studio-overlay requires --studio-archive")

    commit = git("rev-parse", "--verify", "--end-of-options", args.revision + "^{commit}").decode().strip()
    result = io.BytesIO()
    with ZipFile(result, "w") as archive:
        write(archive, "COMMIT.txt", (commit + "\n").encode())
        export_project(archive, commit)
        if args.studio_archive is not None:
            export_studio(archive, args.studio_archive, args.studio_revision, args.studio_overlay)
        export_dependencies(archive, args.offline)
    with args.output.open("xb") as out:
        out.write(result.getbuffer())
    print(f"{digest_bytes(result.getbuffer())}  {args.output}")


if __name__ == "__main__":
    main()
