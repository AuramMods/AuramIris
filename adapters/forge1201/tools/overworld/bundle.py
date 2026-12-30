"""Build the Forge pack resources and matching registry input from a local 4024 release."""

import argparse
import hashlib
import io
import tempfile
from pathlib import Path
from zipfile import ZIP_STORED, ZipFile, ZipInfo

if __package__:
    from . import ecology, halls, materials, vertical
else:
    import ecology
    import halls
    import materials
    import vertical


# https://github.com/IrisDimensions/overworld/releases/download/4024/overworld.zip
UPSTREAM_SHA256 = "e3001b2d516a16c916becd1d056c53d300799b58589494cef821987be30c3fa1"
RESOURCE = Path("META-INF/auramiris/overworld-4024.zip")
GIT_METADATA = {".git", ".github", ".gitignore", ".gitattributes", ".gitmodules"}

# Add future pack adaptations here in order. Every pass must report its
# changed paths relative to the root, including newly added files.
ADAPTERS = (vertical.adapt, materials.adapt, ecology.adapt, halls.adapt)


def adapt(root: Path) -> list[str]:
    changed = set()
    for patch in ADAPTERS:
        changed.update(patch(root))
    return sorted(changed)


def extract(source: Path, root: Path) -> dict[str, bytes]:
    """Hash and open the same pinned bytes. Never extract into a previous build."""
    raw = source.read_bytes()
    actual = hashlib.sha256(raw).hexdigest()
    if actual != UPSTREAM_SHA256:
        raise ValueError(f"{source}: expected 4024 SHA-256 {UPSTREAM_SHA256}, got {actual}")

    original = {}
    with ZipFile(io.BytesIO(raw)) as archive:
        for entry in archive.infolist():
            name = entry.filename
            if entry.is_dir() or name.split("/", 1)[0] in GIT_METADATA:
                continue
            data = archive.read(entry)
            target = root / name
            target.parent.mkdir(parents=True, exist_ok=True)
            with target.open("xb") as out:
                out.write(data)
            original[name] = hashlib.sha256(data).digest()
    return original


def write_zip(root: Path, target: Path, original: dict[str, bytes], reported: list[str]):
    """Archive every file in the tree the biome exporter will actually use."""
    remaining = set(original)
    actual = set()
    with ZipFile(target, "x") as archive:
        for path in sorted(root.rglob("*"), key=lambda p: p.as_posix()):
            name = path.relative_to(root).as_posix()
            if path.is_symlink() or name.split("/", 1)[0] in GIT_METADATA:
                raise ValueError(f"Unexpected generated pack entry: {name}")
            if path.is_dir():
                continue
            if not path.is_file():
                raise ValueError(f"Expected a regular file: {name}")
            data = path.read_bytes()
            if hashlib.sha256(data).digest() != original.get(name):
                actual.add(name)
                # The JSON adapters use text mode, which translates LF on Windows.
                if name.endswith(".json") and b"\r\n" in data:
                    data = data.replace(b"\r\n", b"\n")
                    path.write_bytes(data)
            remaining.discard(name)
            # Compression belongs to the outer mod JAR. Keep the inner ZIP
            # independent of the host, filesystem timestamps and zlib version.
            entry = ZipInfo(name, date_time=(1980, 1, 1, 0, 0, 0))
            entry.create_system = 3
            entry.external_attr = 0o100644 << 16
            archive.writestr(entry, data, compress_type=ZIP_STORED)
    if remaining:
        raise ValueError(f"Adaptation removed upstream content: {sorted(remaining)}")
    if actual != set(reported):
        raise ValueError(f"Adapter change report differs from output: {sorted(actual ^ set(reported))}")


def digest(path: Path) -> str:
    sha = hashlib.sha256()
    with path.open("rb") as data:
        for chunk in iter(lambda: data.read(1024 * 1024), b""):
            sha.update(chunk)
    return sha.hexdigest()


def build(source: Path, output: Path) -> Path:
    """Own output/pack/overworld and the two named generated resources."""
    tree = output / "pack/overworld"
    bundle = output / "resources" / RESOURCE
    sidecar = bundle.with_suffix(".sha256")
    if source.resolve().is_relative_to(tree.resolve()) or source.resolve() in {
        bundle.resolve(), sidecar.resolve()
    }:
        raise ValueError("The input archive must be separate from the generated outputs")

    output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output, prefix=".bundle-") as tmp:
        stage = Path(tmp)
        root = stage / "overworld"
        original = extract(source, root)
        changed = adapt(root)
        archive = stage / bundle.name
        write_zip(root, archive, original, changed)
        effective = digest(archive)
        checksum = stage / sidecar.name
        checksum.write_bytes((effective + "\n").encode("ascii"))

        # Publish only after adaptation and inventory checks succeed. Replace
        # the generated tree as a unit so stale files never enter the roster.
        tree.parent.mkdir(parents=True, exist_ok=True)
        bundle.parent.mkdir(parents=True, exist_ok=True)
        if tree.exists():
            tree.replace(stage / "previous")
        root.replace(tree)
        archive.replace(bundle)
        checksum.replace(sidecar)

    print(f"Upstream SHA-256  {UPSTREAM_SHA256}  {source}")
    print(f"Adapted SHA-256   {effective}  {bundle}")
    print(f"Registry input    {tree} ({len(original)} source files, {len(changed)} adapted)")
    return tree


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True, help="Local upstream overworld.zip, release 4024")
    parser.add_argument("--output", type=Path, required=True,
                        help="Dedicated build directory for pack/overworld and resources/")
    args = parser.parse_args()
    build(args.source, args.output)
