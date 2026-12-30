#!/usr/bin/env python3
"""Build Iris Studio's two 1.20.1 indexes from local, unmodified jars.

Run with --out pointing to a Studio overlay or a private Studio source copy.
Derived from Iris Studio's app/tool/{mojang,land}_index.dart and tool/bundles.py.
Only references to client files are written. No network access or Java runtime.
"""
from __future__ import annotations

import argparse
import gzip
from hashlib import sha1, sha256
from io import BytesIO
import json
from pathlib import Path
import re
import struct
from zipfile import ZipFile, ZIP_DEFLATED, ZIP_STORED

CLIENT = "56b71336d2b4fdffd197f56595b0da93e32a946f78f382a299b8f4b92758bb0f"
FORGE = "bb2f67fc423f09c30ac3d83ab629fa5cc6743a0ce1c2febae46602530f17c8f1"
ART = "assets/minecraft/"
LAND = "data/minecraft/"
TAGS = re.compile(r"data/forge/tags/(?:blocks|worldgen/biome)/.+\.json")
WORLD = re.compile(r"(?:worldgen|dimension_type|tags/blocks|tags/worldgen)/.+\.json")
MODELS = re.compile(r"(?:blockstates|models/block|models/item)/[^/]+\.json")
SPRITES = re.compile(r"textures/(?:block|item)/[a-z0-9_]+\.png")
# Atlas.gameImages drops these two fully transparent sprites in this exact client.
EMPTY = {"textures/block/redstone_dust_overlay.png", "textures/item/leather_chestplate_overlay.png"}
# The subset used by app/lib/entity_textures.dart, including the sixteen shulker colors.
SHEETS = re.compile(
    r"textures/entity/(?:chest/(?:(?:normal|trapped)(?:_left|_right)?|ender)"
    r"|shulker/shulker(?:_[a-z_]+)?|conduit/base|shield/base|decorated_pot/decorated_pot_(?:side|base)"
    r"|skeleton/(?:skeleton|wither_skeleton)|zombie/zombie|creeper/creeper|player/wide/steve"
    r"|piglin/piglin|enderdragon/dragon)\.png"
)
MOVED = {
    f"textures/entity/{name}.png": f"textures/entity/{folder}/{name}.png"
    for folder, name in (("shield", "shield_base"), ("shield", "shield_base_nopattern"),
                         ("banner", "banner_base"), ("end_portal", "end_portal"))
}


def media_path(path):
    if path in MOVED:
        return MOVED[path]
    if MODELS.fullmatch(path) and not path.endswith("_trim.json"):
        return path
    if SHEETS.fullmatch(path) or (SPRITES.fullmatch(path) and path not in EMPTY):
        return path
    return None


def land_path(path):
    if WORLD.fullmatch(path):
        return (path.replace("tags/blocks/", "tags/block/", 1)
                .replace("worldgen/configured_feature/", "worldgen/feature/", 1)
                .replace("worldgen/configured_carver/", "worldgen/carver/", 1))
    return None


def spans(client, jar, root, select):
    """N's format uses absolute half-open spans and gaps from the previous file's end."""
    result = []
    for info in sorted(client.infolist(), key=lambda e: e.header_offset):
        if not info.filename.startswith(root):
            continue
        path = select(info.filename[len(root):])
        if path is None:
            continue
        if info.compress_type not in (ZIP_STORED, ZIP_DEFLATED):
            raise ValueError(f"Unsupported compression for {info.filename}")
        name, extra = struct.unpack_from("<HH", jar, info.header_offset + 26)
        start = info.header_offset + 30 + name + extra
        if not result or start - result[-1]["end"] > 65536:
            result.append({"start": start, "end": start, "files": []})
        span = result[-1]
        row = [path, start - span["end"], info.compress_size]
        if info.compress_type == ZIP_STORED:
            row.append(1)
        span["files"].append(row)
        span["end"] = start + info.compress_size
    for span in result:
        span["sha256"] = sha256(jar[span["start"]:span["end"]]).hexdigest()
    return result


def compact(value):
    return json.dumps(value, separators=(",", ":"), ensure_ascii=False).encode()


def bundle(**parts):
    files = [(key + ".json", compact(value)) for key, value in sorted(parts.items())]
    header = compact([[name, len(data)] for name, data in files])
    raw = struct.pack("<I", len(header)) + header + b"".join(data for _, data in files)
    # Fix gzip's platform byte too (it varies across Python versions with mtime=0).
    data = gzip.compress(raw, compresslevel=9, mtime=0)
    return data[:9] + b"\xff" + data[10:]


def pinned(path, expected):
    data = path.read_bytes()
    if sha256(data).hexdigest() != expected:
        raise ValueError(f"Wrong jar: expected SHA-256 {expected} for {path}")
    return data


def generate(client_path, forge_path, iris_data, out):
    # ForgeStudioRegistries exports BuiltInRegistries.FEATURE, including types
    # with no configured feature in the stock datapack.
    with ZipFile(iris_data) as archive:
        manifest = json.loads(archive.read("manifest.json"))
        registry = json.loads(archive.read("registries.json"))
    jar = pinned(client_path, CLIENT)
    with ZipFile(BytesIO(jar)) as client, ZipFile(BytesIO(pinned(forge_path, FORGE))) as forge:
        version = json.loads(client.read("version.json"))
        if (manifest["minecraftVersion"], manifest["dataVersion"]) != (version["id"], version["world_version"]):
            raise ValueError("Studio archive targets a different Minecraft release")
        # MediaIndex validates the official URL as provenance. The browser only reads local slices.
        origin = {"version": version["id"],
                  "url": f"https://piston-data.mojang.com/v1/objects/{sha1(jar).hexdigest()}/client.jar"}
        media = {**origin, "aliases": {"textures/block/iron_chain.png": "textures/block/chain.png"},
                 "spans": spans(client, jar, ART, media_path)}
        land = {**origin, "root": LAND, "spans": spans(client, jar, LAND, land_path)}
        release = {**version["pack_version"], "features": sorted(registry["worldgen/feature"])}
        shared = {name.replace("/tags/blocks/", "/tags/block/"): json.loads(forge.read(name))
                  for name in sorted(forge.namelist()) if TAGS.fullmatch(name)}
        assets = out / "app/lib/assets"
        notices = assets / "forge"
        notices.mkdir(parents=True, exist_ok=True)
        for name in ("CREDITS.txt", "LICENSE.txt"):
            (notices / name).write_bytes(forge.read(name))
        (assets / "media.gz").write_bytes(bundle(index=media))
        (assets / "land.gz").write_bytes(bundle(index=land, release=release, shared=shared))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--client", type=Path, required=True, help="Minecraft Java 1.20.1 client.jar")
    parser.add_argument("--forge", type=Path, required=True, help="Forge 1.20.1-47.4.10 universal jar")
    parser.add_argument("--iris-data", type=Path, required=True, help="Forge Studio data archive (iris.zip)")
    parser.add_argument("--out", type=Path, required=True, help="Studio source or overlay root")
    args = parser.parse_args()
    generate(args.client, args.forge, args.iris_data, args.out)
