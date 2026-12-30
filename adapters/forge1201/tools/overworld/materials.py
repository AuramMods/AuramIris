"""Add Minecraft 1.20.1 material fallbacks after vertical.adapt on a private 4024 copy."""

import argparse
import json
from pathlib import Path


def replacements():
    """Bare targets let ContentGate inherit supported properties, including lit and facing."""
    yield "short_grass", "grass"
    yield "chiseled_tuff", "chiseled_stone_bricks"
    yield "chiseled_tuff_bricks", "chiseled_deepslate"
    yield "polished_tuff", "polished_deepslate"
    yield "tuff_bricks", "deepslate_bricks"
    for shape in ("slab", "stairs", "wall"):
        yield f"tuff_{shape}", f"andesite_{shape}"
        yield f"polished_tuff_{shape}", f"polished_deepslate_{shape}"
        yield f"tuff_brick_{shape}", f"deepslate_brick_{shape}"

    # Keep every authored statue chain's wax and oxidation stage. The cut
    # blocks lose the chiseled pattern, statue geometry, pose and facing.
    yield "copper_grate", "glass"
    for stage in ("", "exposed_", "weathered_", "oxidized_"):
        yield stage + "chiseled_copper", stage + "cut_copper"
        waxed = "waxed_" + stage
        yield waxed + "chiseled_copper", waxed + "cut_copper"
        # Lamps lack bulb memory. Glass retains transparency but seals water.
        # Acacia opens by hand and redstone, but burns and loses the metal finish.
        yield waxed + "copper_bulb", "redstone_lamp"
        yield waxed + "copper_grate", "glass"
        yield waxed + "copper_door", "acacia_door"
        yield waxed + "copper_trapdoor", "acacia_trapdoor"
    # Vault rewards and trial spawner waves require actual encounter support.


def adapt(root: Path) -> list[str]:
    """Append only missing base keys and return the changed relative paths."""
    relative = "dimensions/overworld.json"
    path = root / relative
    dimension = json.loads(path.read_bytes())
    fallbacks = dimension["blockFallbacks"]
    # Match ContentGate.fallbacks() even for unqualified and stateful source keys.
    authored = {key.strip().partition("[")[0].lower().removeprefix("minecraft:")
                for key in fallbacks}
    additions = {f"minecraft:{source}": f"minecraft:{target}"
                 for source, target in replacements() if source not in authored}
    if not additions:
        return []
    fallbacks.update(additions)
    path.write_text(json.dumps(dimension, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return [relative]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path, help="Private extracted Overworld 4024 directory")
    for filename in adapt(parser.parse_args().root):
        print(filename)
