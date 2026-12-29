"""Rebuild the three-habitat IOA1 atlas from Iris Overworld 4024. See README.md."""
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
BIOMES = {
    'temperate/plains': ['trees/temperate/field-oak', 'rocks/meadow/boulder-nest', 'rocks/woodland/bare-rock'],
    'temperate/osaka-violet-forest': ['trees/temperate/wisteria-tree', 'trees/temperate/leaning-wisteria-tree'],
    'mountain/calcite-base': ['rocks/chalk/needles', 'rocks/chalk/outcrop'],
}

# Same order as ObjectAtlas.palette(). Wood has three axes and each leaf has six distances.
WOOD = ('oak_wood', 'dark_oak_wood')
ROCK = ('stone', 'andesite', 'cobblestone', 'mossy_cobblestone', 'coarse_dirt', 'grass_block',
        'moss_block', 'calcite', 'diorite', 'tuff', 'white_terracotta')
LEAF = ('oak_leaves', 'azalea_leaves', 'jungle_leaves', 'cherry_leaves')
ROCK_START = len(WOOD) * 3
LEAF_START = ROCK_START + len(ROCK)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def inputs(pack, out):
    used, placements, definitions = {}, {}, []

    def read(path):
        data = pack.read(path)
        used[path] = digest(data)
        return data

    def resolve(key):
        return json.loads(read(key + '.json')) if isinstance(key, str) else key

    for biome, keys in BIOMES.items():
        recipes = resolve('biomes/' + biome)['proceduralObjects']['recipes']
        placements[biome] = []
        for key in keys:
            path = 'procedural/' + key
            placement, = [p for p in recipes if p['place'] == [path]]
            placements[biome].append(placement)
            obj = resolve(path)
            for field in ('parts', 'themes'):
                if field in obj:
                    obj[field] = list(map(resolve, obj[field]))
            definitions.append(obj)
    (out / 'IrisDimensions-license.md').write_bytes(read('IrisDimensions-license.md'))
    manifest = dict(archive=PACK_SHA256, placements=placements, sha256=used)
    (out / 'sources.json').write_text(json.dumps(manifest, indent=2) + '\n')
    return definitions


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
    for line in lines:
        x, y, z, role, axis, block = line.split()
        p = (int(x), int(y), int(z))
        if p[1] < 0:
            continue  # Never excavate soil for roots or buried rock.
        assert block.startswith('minecraft:') and p not in solid and p not in leaves
        name = block[10:]
        if name in WOOD:
            solid[p] = WOOD.index(name) * 3 + 'XYZ'.index(axis)
        elif name in LEAF:
            leaves[p] = LEAF_START + LEAF.index(name) * 6
            if role == 'bloom':
                blooms.add(p)
        else:
            solid[p] = ROCK_START + ROCK.index(name)

    # Six-face distance across mixed species. Trim unreachable ends instead of forcing persistence.
    cells = solid.copy()
    queue = deque((p, 0) for p, code in solid.items() if code < ROCK_START)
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
    assert not leaves or blooms
    assert not blooms or curtain >= 2
    body = bytearray()
    for x, y, z in sorted(cells, key=lambda p: (p not in solid, p[1], p[0], p[2])):
        body.extend(struct.pack('>bBbB', x, y, z, cells[x,y,z]))
    row = dict(seed=seed, index=variant, growth_seed=growth_seed, joins=joins, leaf_param=param,
               raw=len(lines), buried=len(lines)-len(cells)-len(leaves), trimmed=len(leaves),
               bloom=len(visible_blooms), longest_curtain=curtain, grid_sha256=digest(body))
    return struct.pack('>H', len(cells)) + body, row


def verify(body, row, unique):
    grid = {(x,y,z):c for x,y,z,c in struct.iter_unpack('>bBbB', body)}
    assert len(grid) * 4 == len(body)
    solid = {p for p, c in grid.items() if c < LEAF_START}
    wood = {p for p in solid if grid[p] < ROCK_START}
    if wood:
        assert solid == wood and (0,0,0) in wood
    else:
        assert len(solid) == len(grid)
    pending = solid.copy()
    parts = 0
    while pending:
        group = [pending.pop()]
        for p in group:
            for q in neighbors(p):
                if q in pending:
                    pending.remove(q)
                    group.append(q)
        assert min(p[1] for p in group) == 0
        parts += 1
    assert not wood or parts == 1
    # Independently check the leaf recurrence and that all orientations are distinct by geometry.
    distance = {p: 0 if p in solid else 1 + (c - LEAF_START) % 6 for p,c in grid.items()}
    for p in grid.keys() - solid:
        assert distance[p] == 1 + min(distance.get(q, 7) for q in neighbors(p))
    oriented = frozenset(grid)
    for _ in range(4):
        assert oriented not in unique
        unique.add(oriented)
        oriented = frozenset((-z,y,x) for x,y,z in oriented)
    x,y,z = zip(*grid)
    assert max(map(abs, x+z)) <= 15
    types = Counter(grid.values())
    row.update(count=len(grid), width=max(x)-min(x)+1, height=max(y)+1, depth=max(z)-min(z)+1,
               min_x=min(x), max_x=max(x), min_z=min(z), max_z=max(z),
               feet=sum(p[1] == 0 for p in solid), components=parts,
               wood_x=types[0]+types[3], wood_y=types[1]+types[4], wood_z=types[2]+types[5],
               max_distance=max(distance.values()),
               **{name:sum(types[LEAF_START+6*i+d] for d in range(6)) for i,name in enumerate(LEAF)},
               **{name:types[ROCK_START+i] for i,name in enumerate(ROCK)})


def bake(source, java, iris, cpfile, out):
    if not __debug__:
        raise RuntimeError('Run with Python assertions enabled')
    out.mkdir(parents=True, exist_ok=True)
    if digest(source.read_bytes()) != PACK_SHA256:
        raise ValueError('Expected the pinned 4024 archive')
    with zipfile.ZipFile(source) as pack:
        definitions = inputs(pack, out)
    raw = iter(grow(definitions, java, iris, cpfile.read_text().strip()))
    rows, atlas, unique = [], bytearray(b'IOA1'), set()
    for obj in definitions:
        atlas.extend(struct.pack('>IB', obj['seed'], obj['variants']))
        for index in range(obj['variants']):
            body, row = encode(next(raw), obj['seed'], index)
            verify(body[2:], row, unique)
            atlas.extend(body)
            rows.append(row)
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
