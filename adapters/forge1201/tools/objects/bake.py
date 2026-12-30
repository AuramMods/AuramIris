"""Rebuild the nine-habitat IOA1 atlas from Iris Overworld 4024. See README.md."""
from collections import Counter, deque
import csv
import gzip
import hashlib
import json
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parent
PACK_SHA256 = 'e3001b2d516a16c916becd1d056c53d300799b58589494cef821987be30c3fa1'
# This order is the wire format, shared with ObjectAtlas.Family.
FAMILIES = (
    ('FIELD_OAK', 'temperate/plains', 'trees/temperate/field-oak'),
    ('BOULDER_NEST', 'temperate/plains', 'rocks/meadow/boulder-nest'),
    ('BARE_ROCK', 'temperate/plains', 'rocks/woodland/bare-rock'),
    ('WISTERIA', 'temperate/osaka-violet-forest', 'trees/temperate/wisteria-tree'),
    ('LEANING_WISTERIA', 'temperate/osaka-violet-forest', 'trees/temperate/leaning-wisteria-tree'),
    ('CHALK_NEEDLES', 'mountain/calcite-base', 'rocks/chalk/needles'),
    ('CHALK_OUTCROP', 'mountain/calcite-base', 'rocks/chalk/outcrop'),
    ('UMBRELLA_THORN', 'savanna/savanna', 'trees/savanna/umbrella-thorn'),
    ('SKYREACH_PINE', 'estranged/skyreach-pines', 'trees/estranged/skyreach-pine'),
    ('DRIFT_MAST', 'swamp/cambian-drift', 'trees/swamp/drift-mast'),
    ('MANGO_TREE', 'tropical/plains', 'trees/tropical/mango-tree'),
    ('HOODOOS', 'mesa/mesa', 'rocks/mesa/hoodoos'),
    ('GOLDEN_LARCH', 'tundra/autumn', 'trees/tundra/golden-larch'),
    ('YOUNG_UMBRELLA_THORN', 'savanna/savanna', 'trees/savanna/young-umbrella-thorn'),
    ('HIGHLAND_NEEDLES', 'estranged/skyreach-pines', 'rocks/highland/needles'),
    ('SNAPPED_DRIFT_MAST', 'swamp/cambian-drift', 'trees/swamp/snapped-drift-mast'),
    ('JUNGLE_STONES', 'tropical/plains', 'rocks/jungle/jungle-stones'),
    ('WINDOW_ARCH', 'mesa/mesa', 'rocks/mesa/window-arch'),
    ('YOUNG_LARCH', 'tundra/autumn', 'trees/tundra/young-larch'),
)

# IOA1 uses starting palette IDs, not species ordinals. Preserve the original 0..40.
WOOD = {'oak_wood': 0, 'dark_oak_wood': 3, 'acacia_wood': 41,
        'spruce_wood': 44, 'stripped_dark_oak_wood': 47}
ROCK = {'stone': 6, 'andesite': 7, 'cobblestone': 8, 'mossy_cobblestone': 9,
        'coarse_dirt': 10, 'grass_block': 11, 'moss_block': 12, 'calcite': 13,
        'diorite': 14, 'tuff': 15, 'white_terracotta': 16, 'terracotta': 74,
        'orange_terracotta': 75, 'red_terracotta': 76, 'light_gray_terracotta': 77,
        'brown_terracotta': 78, 'yellow_terracotta': 79, 'deepslate': 80, 'cobbled_deepslate': 81}
LEAF = {'oak_leaves': 17, 'azalea_leaves': 23, 'jungle_leaves': 29, 'cherry_leaves': 35,
        'acacia_leaves': 50, 'spruce_leaves': 56, 'dark_oak_leaves': 62, 'mangrove_leaves': 68}
AXIS = {code + i: axis for code in WOOD.values() for i, axis in enumerate('xyz')}
DISTANCE = {code + i: i + 1 for code in LEAF.values() for i in range(6)}
FALLBACK = {'red_sand': 'orange_terracotta', 'orange_poplar_leaves': 'jungle_leaves',
            'yellow_poplar_leaves': 'jungle_leaves'}
LEGACY_SHA256 = '47164d5b112c41662d2156a5233e92922086f527439b44b9f3b6c9681e6d0df4'


def digest(data):
    return hashlib.sha256(data).hexdigest()


def inputs(pack, out):
    used, placements, definitions = {}, {}, []

    def read(path):
        data = pack.read(path)
        used[path] = digest(data)
        return data

    def expand(value):
        if isinstance(value, str) and value.startswith('snippet/'):
            # Nested tree children omit their procedural-part category in release 4024.
            key = value.replace('snippet/trees/', 'snippet/procedural-part/trees/')
            return expand(json.loads(read(key + '.json')))
        if isinstance(value, dict):
            return {k: expand(v) for k, v in value.items()}
        if isinstance(value, list):
            return [expand(v) for v in value]
        return value

    for _, biome, key in FAMILIES:
        recipes = json.loads(read('biomes/' + biome + '.json'))['proceduralObjects']['recipes']
        path = 'procedural/' + key
        placement, = [p for p in recipes if p['place'] == [path]]
        placements.setdefault(biome, []).append(placement)
        definitions.append(expand(json.loads(read(path + '.json'))))
    (out / 'IrisDimensions-license.md').write_bytes(read('IrisDimensions-license.md'))
    return definitions, dict(archive=PACK_SHA256, placements=placements, sha256=used, fallbacks=FALLBACK)


def grow(definitions, java, iris, cp):
    with tempfile.TemporaryDirectory() as tmp:
        opts = f'-XX:ActiveProcessorCount=1 -XX:+UseSerialGC -Xmx384m -XX:-UsePerfData -Djava.io.tmpdir="{tmp}"'
        env = dict(os.environ, TMPDIR=tmp, JAVA_TOOL_OPTIONS=opts)
        path = os.pathsep.join([tmp, str(iris), cp])
        subprocess.run([java / 'bin/javac', '-proc:none', '-cp', path, '-d', tmp, ROOT / 'GrowObjects.java'],
                       env=env, check=True)
        result = subprocess.run([java / 'bin/java', '-cp', path, 'art.arcane.iris.generation.procedural.part.GrowObjects'],
                                env=env, input=''.join(json.dumps(d) + '\n' for d in definitions),
                                text=True, stdout=subprocess.PIPE, check=True)
    return result.stdout.strip().split('\n\n')


def neighbors(p):
    x, y, z = p
    return ((x+1,y,z), (x-1,y,z), (x,y+1,z), (x,y-1,z), (x,y,z+1), (x,y,z-1))


def encode(raw, seed, variant):
    header, *lines = raw.splitlines()
    actual, index, growth_seed, joins, param = header.split()
    assert (int(actual), int(index)) == (seed, variant)
    solid, leaves, blooms = {}, {}, set()
    roles, replaced = Counter(), Counter()
    for line in lines:
        x, y, z, role, axis, block = line.split()
        p = (int(x), int(y), int(z))
        if p[1] < 0:
            continue  # Never excavate soil for roots or buried rock.
        assert block.startswith('minecraft:') and p not in solid and p not in leaves
        roles[role] += 1
        name = block[10:]
        if name in FALLBACK:
            replaced[name] += 1
            name = FALLBACK[name]
        if name in WOOD:
            solid[p] = WOOD[name] + 'XYZ'.index(axis)
        elif name in LEAF:
            leaves[p] = LEAF[name]
            if role == 'bloom':
                blooms.add(p)
        else:
            solid[p] = ROCK[name]

    # Six-face distance across mixed species. Trim unreachable ends instead of forcing persistence.
    cells = solid.copy()
    queue = deque((p, 0) for p, code in solid.items() if code in AXIS)
    while queue:
        p, d = queue.popleft()
        if d < 6:
            for q in neighbors(p):
                if q in leaves:
                    cells[q] = leaves.pop(q) + d
                    queue.append((q, d + 1))
    visible_blooms = blooms.intersection(cells)
    curtain = 0
    for x, y, z in visible_blooms:
        length = 1
        while (x, y - length, z) in visible_blooms:
            length += 1
        curtain = max(curtain, length)
    assert not blooms or curtain >= 2
    body = bytearray()
    for x, y, z in sorted(cells, key=lambda p: (p not in solid, p[1], p[0], p[2])):
        body.extend(struct.pack('>bBbB', x, y, z, cells[x,y,z]))
    row = dict(seed=seed, index=variant, growth_seed=growth_seed, joins=joins, leaf_param=param,
               raw=len(lines), buried=len(lines)-len(cells)-len(leaves), trimmed=len(leaves),
               bloom=len(visible_blooms), longest_curtain=curtain, grid_sha256=digest(body),
               surface_roles=json.dumps(roles, sort_keys=True, separators=(',', ':')),
               replacements=json.dumps(replaced, sort_keys=True, separators=(',', ':')))
    return struct.pack('>H', len(cells)) + body, row


def verify(body, row, unique, tree):
    grid = {(x,y,z):c for x,y,z,c in struct.iter_unpack('>bBbB', body)}
    assert grid and len(grid) * 4 == len(body)
    solid = {p for p, c in grid.items() if c not in DISTANCE}
    wood = {p for p in solid if grid[p] in AXIS}
    if tree:
        assert wood and solid == wood and len(wood) < len(grid)
    else:
        assert not wood and solid == grid.keys()
    assert list(grid) == sorted(grid, key=lambda p: (p not in solid, p[1], p[0], p[2]))
    reasons = []
    if tree and (0,0,0) not in wood:
        reasons.append('no central trunk')
    pending = solid.copy()
    parts = floating = 0
    while pending:
        group = [pending.pop()]
        for p in group:
            for q in neighbors(p):
                if q in pending:
                    pending.remove(q)
                    group.append(q)
        if min(p[1] for p in group) > 0:
            floating += 1
        parts += 1
    if floating:
        reasons.append('floating component')
    if tree and parts != 1:
        reasons.append('disconnected wood')
    x,y,z = zip(*grid)
    radius = max(map(abs, x+z))
    if radius > 15:
        reasons.append('radius ' + str(radius))
    if reasons:
        return reasons

    # Verify the stored recurrence independently of the BFS that assigned distances.
    distance = {p: 0 if p in solid else DISTANCE[c] for p,c in grid.items()}
    for p in grid.keys() - solid:
        assert distance[p] == 1 + min(distance.get(q, 7) for q in neighbors(p))
    oriented = frozenset(grid)
    for _ in range(4):
        assert oriented not in unique
        unique.add(oriented)
        oriented = frozenset((-z,y,x) for x,y,z in oriented)
    types = Counter(grid.values())
    row.update(count=len(grid), width=max(x)-min(x)+1, height=max(y)+1, depth=max(z)-min(z)+1,
               min_x=min(x), max_x=max(x), min_z=min(z), max_z=max(z), radius=radius,
               feet=sum(p[1] == 0 for p in solid), components=parts, max_distance=max(distance.values()),
               **{'wood_' + a: sum(types[c] for c in AXIS if AXIS[c] == a) for a in 'xyz'},
               **{name:sum(types[start+i] for i in range(3)) for name,start in WOOD.items()},
               **{name:sum(types[start+i] for i in range(6)) for name,start in LEAF.items()},
               **{name:types[code] for name,code in ROCK.items()})
    return []


def bake(source, java, iris, cpfile, out):
    if not __debug__:
        raise RuntimeError('Run with Python assertions enabled')
    out.mkdir(parents=True, exist_ok=True)
    if digest(source.read_bytes()) != PACK_SHA256:
        raise ValueError('Expected the pinned 4024 archive')
    with zipfile.ZipFile(source) as pack:
        definitions, manifest = inputs(pack, out)
    raw = iter(grow(definitions, java, iris, cpfile.read_text().strip()))
    rows, atlas, unique = [], bytearray(b'IOA1'), set()
    manifest['families'] = {}
    for (family, biome, key), obj in zip(FAMILIES, definitions, strict=True):
        bodies, rejected, mask = [], {}, 0
        for index in range(obj['variants']):
            body, row = encode(next(raw), obj['seed'], index)
            reasons = verify(body[2:], row, unique, key.startswith('trees/'))
            if reasons:
                rejected[index] = reasons
                continue
            row.update(family=family, runtime_index=len(bodies))
            mask |= 1 << index
            bodies.append(body)
            rows.append(row)
        if not bodies:
            raise ValueError(f'No supported variants for {family}: {rejected}')
        atlas.extend(struct.pack('>IB', obj['seed'], len(bodies)))
        atlas.extend(b''.join(bodies))
        manifest['families'][family] = dict(biome=biome, recipe='procedural/' + key, seed=obj['seed'],
                                            drawn=obj['variants'], retained=len(bodies),
                                            source_mask=hex(mask), rejected=rejected)
        print(f"{family}: {len(bodies)}/{obj['variants']} mask={mask:#x}")
    assert digest(atlas[:91559]) == LEGACY_SHA256, 'Changed the original seven families'
    (out / 'sources.json').write_text(json.dumps(manifest, indent=2) + '\n')
    assert next(raw, None) is None
    dest = out / 'habitats.ioa.gz'
    with dest.open('wb') as f, gzip.GzipFile(filename='', fileobj=f, mode='wb', mtime=0) as gz:
        gz.write(atlas)
    assert gzip.decompress(dest.read_bytes()) == atlas
    with (out / 'stats.csv').open('w', newline='') as f:
        writer = csv.DictWriter(f, fieldnames=list(rows[0]), lineterminator='\n')
        writer.writeheader()
        writer.writerows(rows)
    print(f'{len(rows)} shapes, {len(unique)} orientations, {len(atlas)} bytes, SHA-256 {digest(atlas)}')


if __name__ == '__main__':
    bake(*map(Path, sys.argv[1:]))
