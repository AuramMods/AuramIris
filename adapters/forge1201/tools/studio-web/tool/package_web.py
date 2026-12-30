#!/usr/bin/env python3
"""Build and package the private Iris Studio web source reproducibly.

The normal path extracts a pinned source archive, applies ordered private
overlays, runs the web toolchain one command at a time, validates web/build and
copies the supplied Studio data archive byte-for-byte as iris.zip.  This module
deliberately has no dependency on Git, Gradle, Dart packages or a game runtime.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import shlex
import stat
import subprocess
import sys
import tarfile
import tempfile
import zipfile


PINNED_REVISION = "8c2953629c908931c32347d971ad276f077238c3"
DEFAULT_COMMANDS = (
    "dart compile js -O2 --no-source-maps web/worker.dart -o build/work/worker.js",
    "dart compile js -O2 --no-source-maps web/mesh_worker.dart -o build/work/mesh.js",
    "dart compile js -O2 --no-source-maps web/mod_worker.dart -o build/work/mods.js",
    "dart compile js -O2 --no-source-maps web/main.dart -o build/work/main.js",
)


class PackageError(RuntimeError):
    pass


def digest(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def relative_member(name: str) -> Path:
    """Return a safe relative member path, rejecting traversal and links."""
    if not name or "\\" in name:
        raise PackageError(f"invalid archive member {name!r}")
    raw = PurePosixPath(name)
    if raw.is_absolute() or any(part in ("", ".", "..") for part in raw.parts):
        raise PackageError(f"unsafe archive member {name!r}")
    return Path(*raw.parts)


def copy_regular(source: Path, target: Path) -> None:
    if source.is_symlink() or not source.is_file():
        raise PackageError(f"overlay member is not a regular file: {source}")
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(source, target)
    mode = stat.S_IMODE(source.stat().st_mode)
    target.chmod(mode & 0o777)


def archive_members(source: Path):
    lower = source.name.lower()
    if lower.endswith((".zip",)):
        with zipfile.ZipFile(source) as archive:
            for member in archive.infolist():
                path = relative_member(member.filename.rstrip("/")) if member.filename.rstrip("/") else None
                if path is None:
                    continue
                mode = (member.external_attr >> 16) & 0o170000
                if mode == stat.S_IFLNK:
                    raise PackageError(f"symlink in source archive: {member.filename}")
                if member.is_dir():
                    continue
                yield path, archive.open(member), stat.S_IMODE((member.external_attr >> 16) or 0o644)
        return
    try:
        archive = tarfile.open(source, "r:*")
    except tarfile.TarError as exc:
        raise PackageError(f"unsupported source archive {source}") from exc
    with archive:
        for member in archive.getmembers():
            path = relative_member(member.name.rstrip("/")) if member.name.rstrip("/") else None
            if path is None:
                continue
            if member.isdir():
                continue
            if member.issym() or member.islnk() or not member.isfile():
                raise PackageError(f"non-regular source member: {member.name}")
            stream = archive.extractfile(member)
            if stream is None:
                raise PackageError(f"unreadable source member: {member.name}")
            yield path, stream, stat.S_IMODE(member.mode)


def extract_source(source: Path, destination: Path) -> Path:
    """Extract an archive and return the source root, stripping one wrapper."""
    destination.mkdir(parents=True, exist_ok=True)
    if source.is_dir():
        for item in sorted(source.rglob("*"), key=lambda p: p.relative_to(source).as_posix().encode()):
            rel = item.relative_to(source)
            if item.is_symlink():
                raise PackageError(f"symlink in source directory: {item}")
            if item.is_dir():
                (destination / rel).mkdir(parents=True, exist_ok=True)
            else:
                copy_regular(item, destination / rel)
    else:
        seen: set[Path] = set()
        for path, stream, mode in archive_members(source):
            if path in seen:
                raise PackageError(f"duplicate source archive member: {path}")
            seen.add(path)
            target = destination / path
            target.parent.mkdir(parents=True, exist_ok=True)
            with target.open("wb") as output:
                shutil.copyfileobj(stream, output)
            target.chmod(mode & 0o777 or 0o644)
            stream.close()

    # Git archives are normally root-relative. Accept one common wrapper for
    # archive tools that prefix every member with the repository name.
    children = list(destination.iterdir())
    if len(children) == 1 and children[0].is_dir() and (children[0] / "web").is_dir():
        wrapped = children[0]
        for item in list(wrapped.iterdir()):
            item.rename(destination / item.name)
        wrapped.rmdir()
    root = destination
    if not (root / "web").is_dir() or not (root / "tool").is_dir():
        raise PackageError("source archive does not contain the Iris Studio web/tool tree")
    return root


def apply_overlays(root: Path, overlay: Path | None) -> list[dict[str, str]]:
    """Apply ordered unified patches, then copy explicitly listed binary payloads.

    Patch files are named with an order prefix such as ``10-webnames.patch``.
    Binary files live below a sibling ``files`` directory because unified diff
    cannot represent compressed index bytes. Every copied member is checked for
    regular-file status and recorded in the receipt.
    """
    applied: list[dict[str, str]] = []
    if overlay is None:
        return applied
    if not overlay.is_dir() or overlay.is_symlink():
        raise PackageError(f"patch overlay is not a directory: {overlay}")
    for patch in sorted(overlay.glob("*.patch"), key=lambda p: p.name.encode()):
        if patch.is_symlink() or not patch.is_file():
            raise PackageError(f"patch is not a regular file: {patch}")
        try:
            subprocess.run(
                ["patch", "--batch", "--forward", "--fuzz=0", "-p1", "-i", str(patch)],
                cwd=root, check=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                text=True,
            )
        except subprocess.CalledProcessError as exc:
            raise PackageError(f"failed to apply {patch.name}: {exc.stdout}") from exc
        applied.append({"patch": patch.name, "sha256": digest(patch)})
    for files in sorted((p for p in overlay.glob("*/files") if p.is_dir()), key=lambda p: p.parent.name.encode()):
        for source in sorted(files.rglob("*"), key=lambda p: p.relative_to(files).as_posix().encode()):
            rel = source.relative_to(files)
            if source.is_dir():
                continue
            if source.is_symlink() or not source.is_file():
                raise PackageError(f"overlay payload is not a regular file: {files.parent.name}/{rel}")
            target = root / rel
            copy_regular(source, target)
            applied.append({"patch": files.parent.name, "path": rel.as_posix(), "sha256": digest(source)})
    return applied

def run(command: str, cwd: Path, env: dict[str, str]) -> None:
    argv = shlex.split(command)
    if not argv:
        raise PackageError("empty build command")
    print(f"webpackage: {command}", flush=True)
    subprocess.run(argv, cwd=cwd, env=env, check=True)


def serial_build(root: Path, iris_data: Path | None, commands: tuple[str, ...]) -> list[str]:
    env = os.environ.copy()
    if iris_data is not None:
        env["IRIS_DATA"] = str(iris_data)
    # Resolve both lockfiles before generating app data. Each invocation is
    # separate and ordered, which keeps memory and output deterministic.
    executed = [
        "(cd app && dart pub get --offline --enforce-lockfile)",
        "(cd web && dart pub get --offline --enforce-lockfile)",
        "bash tool/data.sh",
    ]
    run("dart pub get --offline --enforce-lockfile", root / "app", env)
    run("dart pub get --offline --enforce-lockfile", root / "web", env)
    run("bash tool/data.sh", root, env)
    work = root / "web/build/work"
    if work.exists():
        shutil.rmtree(work)
    work.mkdir(parents=True)
    for command in commands:
        run(command, root / "web", env)
    run("python3 -B ../tool/site.py", root / "web", env)
    # site.py publishes the final build before returning. Remove only the
    # private compiler products after that succeeds so files.json cannot list
    # undeclared work artifacts.
    if work.exists():
        shutil.rmtree(work)
    executed.extend(commands)
    executed.append("python3 -B ../tool/site.py")
    return executed


def verify_build(build: Path) -> dict[str, str]:
    if not build.is_dir() or build.is_symlink():
        raise PackageError(f"web build is not a directory: {build}")
    manifest_path = build / "files.json"
    if not manifest_path.is_file() or manifest_path.is_symlink():
        raise PackageError("web/build/files.json is required")
    duplicate_keys: list[str] = []
    def pairs(items):
        result = {}
        for key, value in items:
            if key in result:
                duplicate_keys.append(str(key))
            result[key] = value
        return result
    try:
        manifest = json.loads(manifest_path.read_text("utf-8"), object_pairs_hook=pairs)
    except (OSError, ValueError) as exc:
        raise PackageError("invalid web/build/files.json") from exc
    if duplicate_keys:
        raise PackageError(f"duplicate files.json paths: {duplicate_keys}")
    if not isinstance(manifest, dict) or not manifest:
        raise PackageError("files.json must be a non-empty object")
    for item in build.rglob("*"):
        if item.is_symlink():
            raise PackageError(f"symlink in web/build: {item.relative_to(build)}")
    files: dict[str, str] = {}
    for name, expected in manifest.items():
        if not isinstance(name, str):
            raise PackageError("files.json path is not a string")
        rel = relative_member(name)
        target = build / rel
        if target.is_symlink() or not target.is_file():
            raise PackageError(f"files.json names a missing or linked file: {name}")
        if not isinstance(expected, str) or len(expected) != 64:
            raise PackageError(f"invalid digest in files.json: {name}")
        actual = digest(target)
        if actual != expected:
            raise PackageError(f"files.json digest mismatch: {name}")
        files[rel.as_posix()] = actual
    actual_files = {
        item.relative_to(build).as_posix()
        for item in build.rglob("*")
        if item.is_file() and not item.is_symlink()
    }
    # site.py writes files.json after computing its payload manifest, so the
    # manifest intentionally excludes that self-describing file.
    if actual_files - set(files) != {"files.json"}:
        raise PackageError("web/build contains files absent from files.json")
    if "index.html" not in actual_files:
        raise PackageError("web/build/index.html is required")
    forbidden_suffixes = {".dart", ".yaml", ".yml", ".lock", ".gradle", ".java", ".class", ".map"}
    # Bearer and token are valid public protocol/asset text in this frontend.
    # Check only private paths and credential-shaped values that should never
    # be emitted by the build.
    forbidden_bytes = (b"/" + b"Users/", b"/" + b"private/" + b"var/", b"pub" + b"-cache",
                       b"client_secret=", b"IRIS_DATA=")
    for rel in actual_files:
        target = build / rel
        if Path(rel).suffix in forbidden_suffixes or any(word in rel.lower() for word in (".env", "secret", "credential")):
            raise PackageError(f"source or credential file leaked into web/build: {rel}")
        payload = target.read_bytes()
        if any(marker in payload for marker in forbidden_bytes):
            raise PackageError(f"private path or credential marker leaked into web/build: {rel}")
    return dict(sorted(files.items()))


def copy_iris_data(source: Path | None, output: Path, prepare_only: bool) -> str | None:
    if source is None:
        if not prepare_only:
            raise PackageError("--iris-data is required for a web build")
        return None
    if source.is_symlink() or not source.is_file():
        raise PackageError(f"iris data is not a regular file: {source}")
    try:
        with zipfile.ZipFile(source) as archive:
            names = set(archive.namelist())
            if "manifest.json" not in names:
                raise PackageError("iris data archive lacks manifest.json")
    except zipfile.BadZipFile as exc:
        raise PackageError("iris data is not a ZIP archive") from exc
    target = output / "iris.zip"
    shutil.copyfile(source, target)
    if digest(source) != digest(target):
        raise PackageError("iris.zip copy changed bytes")
    return digest(target)


def write_archive(build: Path, output: Path) -> str:
    archive_path = output / "studio-build.zip"
    with zipfile.ZipFile(archive_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        for item in sorted(build.rglob("*"), key=lambda p: p.relative_to(build).as_posix().encode()):
            if item.is_dir():
                continue
            if not item.is_file() or item.is_symlink():
                raise PackageError(f"cannot archive non-regular web file: {item}")
            rel = item.relative_to(build).as_posix()
            info = zipfile.ZipInfo(rel, date_time=(1980, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            archive.writestr(info, item.read_bytes(), compress_type=zipfile.ZIP_DEFLATED, compresslevel=9)
    return digest(archive_path)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-archive", required=True, type=Path)
    parser.add_argument("--patch-overlay", type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--iris-data", type=Path)
    parser.add_argument("--revision", default=PINNED_REVISION)
    parser.add_argument("--source-sha256", help="expected SHA-256 for the pinned source archive")
    parser.add_argument("--prepare-only", action="store_true", help="extract and overlay without running Dart")
    parser.add_argument("--build-command", action="append", dest="commands")
    args = parser.parse_args()
    output = args.output.absolute()
    output.mkdir(parents=True, exist_ok=True)
    proof = output / "proof"
    proof.mkdir(parents=True, exist_ok=True)
    source_hash = digest(args.source_archive.absolute()) if args.source_archive.is_file() else None
    if args.source_sha256 and source_hash != args.source_sha256.lower():
        raise PackageError(f"source archive SHA-256 mismatch: {source_hash}")
    with tempfile.TemporaryDirectory(prefix="iris-web-", dir=output.parent) as scratch_name:
        scratch = Path(scratch_name)
        source = extract_source(args.source_archive.absolute(), scratch / "source")
        overlays = apply_overlays(source, args.patch_overlay.absolute() if args.patch_overlay else None)
        commands = tuple(args.commands or DEFAULT_COMMANDS)
        executed = ["prepare-only"] if args.prepare_only else serial_build(source, args.iris_data.absolute() if args.iris_data else None, commands)
        build = source / "web/build"
        manifest = verify_build(build) if not args.prepare_only else None
        if manifest is not None:
            staged = output / "studio-build"
            if staged.exists():
                shutil.rmtree(staged)
            shutil.copytree(build, staged, symlinks=False)
            data_hash = copy_iris_data(args.iris_data.absolute() if args.iris_data else None, output, False)
            archive_hash = write_archive(staged, output)
        else:
            data_hash = None
            archive_hash = None
        receipt = {
            "revision": args.revision,
            "source": str(args.source_archive.absolute()),
            "source_sha256": source_hash,
            "patches": overlays,
            "commands": executed,
            "files": manifest,
            "iris_zip_sha256": data_hash,
            "studio_build_zip_sha256": archive_hash,
        }
        (proof / "web-build.json").write_text(json.dumps(receipt, sort_keys=True, indent=2) + "\n", "utf-8")
    print(json.dumps({"output": str(output), "iris_zip_sha256": data_hash, "files": len(manifest or {})}, sort_keys=True))
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (PackageError, subprocess.CalledProcessError) as exc:
        print(f"webpackage: {exc}", file=sys.stderr)
        raise SystemExit(2)
