"""Adapt missing 4024 ranged mobs and ambient particles on a private Forge 1.20.1 pack."""

import json
from pathlib import Path


RANGED = {
    "minecraft:bogged": "minecraft:skeleton",
    "minecraft:parched": "minecraft:skeleton",
}
PARTICLES = {
    "minecraft:firefly": "minecraft:spore_blossom_air",
    "minecraft:pale_oak_leaves": "minecraft:ash",
}


def _records(parent, field):
    # Procedural lists can mix inline records and string references to snippets.
    for entry in parent.get(field, []):
        if isinstance(entry, dict):
            yield entry


def _spawners(part):
    for block in _records(part, "blocks"):
        fixture = block.get("fixture")
        if isinstance(fixture, dict) and fixture.get("block") == "minecraft:spawner":
            yield fixture, "spawner", RANGED


def _targets(folder, data):
    if folder == "biomes":
        for custom in _records(data, "customDerivitives"):
            for spawn in _records(custom, "spawns"):
                yield spawn, "type", RANGED
            ambient = custom.get("ambientParticle")
            if isinstance(ambient, dict):
                yield ambient, "particle", PARTICLES
    elif folder == "entities":
        yield data, "type", RANGED
    elif folder == "procedural":
        for part in _records(data, "parts"):
            yield from _spawners(part)
    elif folder == "structures":
        dungeon = data.get("layout", {}).get("dungeon", {})
        for content in _records(dungeon, "contents"):
            for furniture in _records(content, "furniture"):
                yield from _spawners(furniture)


def adapt(root: Path) -> list[str]:
    """Keep every spawn row, its order and weights. Return only changed pack paths."""
    changed = []
    for folder in ("biomes", "entities", "procedural", "structures"):
        for path in (root / folder).rglob("*.json"):
            relative = path.relative_to(root)
            if "proving-halls" in relative.parts:
                continue
            data = json.loads(path.read_bytes())
            modified = False
            for record, field, replacements in _targets(folder, data):
                key = record.get(field)
                if isinstance(key, str) and key in replacements:
                    record[field] = replacements[key]
                    modified = True
            if modified:
                path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
                changed.append(relative.as_posix())
    return sorted(changed)
