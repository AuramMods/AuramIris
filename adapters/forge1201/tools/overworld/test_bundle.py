"""Exercise the actual bundle CLI twice with a local upstream release."""

import argparse
import hashlib
import json
import os
import shutil
import struct
import subprocess
import sys
import tempfile
from collections import Counter
from pathlib import Path
from zipfile import ZIP_STORED, ZipFile

if __package__:
    from . import bundle, test_halls
else:
    import bundle
    import test_halls


ZIP = Path("META-INF/auramiris/overworld-4024.zip")
SHA = ZIP.with_suffix(".sha256")
OMITTED = {
    ".gitignore",
    ".github/ISSUE_TEMPLATE/bug.yml",
    ".github/ISSUE_TEMPLATE/feature.yml",
    ".github/workflows/publish-beta-pack.yml",
    ".github/workflows/publish-release-pack.yml",
}


def upstream(source):
    with ZipFile(source) as archive:
        return {p.filename: hashlib.sha256(archive.read(p)).hexdigest()
                for p in archive.infolist() if not p.is_dir()}


def inspect(output, original):
    resources = output / "resources"
    root = output / "pack/overworld"
    assert {p.relative_to(resources) for p in resources.rglob("*") if p.is_file()} == {ZIP, SHA}
    effective = bundle.digest(resources / ZIP)
    assert (resources / SHA).read_bytes() == (effective + "\n").encode("ascii")
    expected = sorted(original.keys() - OMITTED)
    assert len(expected) == 6885
    assert sorted(p.relative_to(root).as_posix() for p in root.rglob("*") if p.is_file()) == expected

    changed = []
    fingerprint = hashlib.sha256()
    with ZipFile(resources / ZIP) as archive:
        assert archive.namelist() == expected
        for entry in archive.infolist():
            name = entry.filename
            assert entry.date_time == (1980, 1, 1, 0, 0, 0)
            assert entry.compress_type == ZIP_STORED
            assert entry.create_system == 3 and entry.external_attr >> 16 == 0o100644
            data = archive.read(entry)
            assert (root / name).read_bytes() == data, name
            if hashlib.sha256(data).hexdigest() != original[name]:
                changed.append(name)
            # GenerationPackFingerprint v2 on these regular, non-hidden paths.
            encoded = name.encode("utf-8")
            fingerprint.update(struct.pack(">I", len(encoded)))
            fingerprint.update(encoded)
            fingerprint.update(struct.pack(">Q", len(data)))
            fingerprint.update(data)

    assert len(changed) == 198 and "dimensions/overworld.json" in changed
    assert Counter(name.split("/")[0] for name in changed) == {
        "caves": 119, "regions": 13, "dimensions": 1, "biomes": 14, "entities": 5,
        "procedural": 15, "structures": 6, "snippet": 22, "loot": 3,
    }
    for name in ("README.md", "IrisDimensions-license.md", "Schema.json"):
        assert bundle.digest(root / name) == original[name]
    dimension = json.loads((root / "dimensions/overworld.json").read_bytes())
    assert dimension["dimensionHeight"] == {"min": -64, "max": 1024}
    assert dimension["logicalHeight"] == 1088 and dimension["fluidHeight"] == 62
    assert len(dimension["blockFallbacks"]) == 220
    assert dimension["blockFallbacks"]["minecraft:short_grass"] == "minecraft:grass"
    print(f"PASS {len(expected)} ordered ZIP entries match exporter bytes. {len(changed)} changed.")
    print("GenerationPackFingerprint v2 (Python)", fingerprint.hexdigest())
    return effective


def check_errors(tmp):
    invalid = tmp / "wrong.zip"
    invalid.write_bytes(b"wrong source")
    try:
        bundle.build(invalid, tmp / "invalid")
    except ValueError as error:
        assert "expected 4024 SHA-256" in str(error)
    else:
        raise AssertionError("Unpinned source accepted")
    assert not (tmp / "invalid/resources").exists()

    root = tmp / "fixture"
    root.mkdir()
    original = {"example.json": hashlib.sha256(b"{}").digest()}
    for case, message in (("removed", "removed upstream content"), ("unreported", "report differs")):
        if case == "unreported":
            (root / "example.json").write_bytes(b'{"modified": true}')
        try:
            bundle.write_zip(root, tmp / (case + ".zip"), original, [])
        except ValueError as error:
            assert message in str(error)
        else:
            raise AssertionError(f"Accepted {case} pack content")
    print("PASS wrong source, removed file and unreported mutation rejected.")


def verify(source, keep_resources, registries=None):
    assert bundle.digest(source) == bundle.UPSTREAM_SHA256
    modified = source.stat().st_mtime_ns
    original = upstream(source)
    assert len(original) == 6890 and OMITTED <= original.keys()
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        check_errors(work)
        first, second = work / "first", work / "second build"
        for output, seed, zone in ((first, "11", "UTC"), (second, "991", "America/New_York")):
            env = dict(os.environ, PYTHONHASHSEED=seed, TZ=zone)
            subprocess.run([sys.executable, "-B", str(Path(bundle.__file__).resolve()),
                            "--source", str(source), "--output", str(output)],
                           check=True, env=env)
            inspect(output, original)
        test_halls.verify(first / "pack/overworld", source, registries)
        for path in (ZIP, SHA):
            with (first / "resources" / path).open("rb") as a, (second / "resources" / path).open("rb") as b:
                while True:
                    chunk = a.read(1024 * 1024)
                    assert chunk == b.read(1024 * 1024), path
                    if not chunk:
                        break
        assert source.stat().st_mtime_ns == modified
        assert bundle.digest(source) == bundle.UPSTREAM_SHA256 and upstream(source) == original
        print("PASS independent CLI builds equal byte for byte. Source mtime, ZIP and all 6890 hashes unchanged.")
        if keep_resources is not None:
            if keep_resources.exists():
                raise FileExistsError(keep_resources)
            shutil.move(first / "resources", keep_resources)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", required=True, type=Path)
    parser.add_argument("--keep-resources", type=Path, help="Retain one tested pair in this new directory")
    parser.add_argument("--registries", type=Path, help="Also check against the 1.20.1 Studio registries.json")
    args = parser.parse_args()
    verify(args.source, args.keep_resources, args.registries)
