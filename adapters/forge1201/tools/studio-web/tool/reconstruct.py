#!/usr/bin/env python3
"""Reconstruct the 68-path Studio source overlay without Dart or a build."""
from __future__ import annotations
import argparse, hashlib, json, shutil, subprocess, tarfile, tempfile
from pathlib import Path, PurePosixPath

def digest(p: Path) -> str:
    h=hashlib.sha256()
    with p.open('rb') as f:
        for chunk in iter(lambda:f.read(1024*1024),b''): h.update(chunk)
    return h.hexdigest()

def safe_extract(archive: Path, dest: Path) -> Path:
    with tarfile.open(archive, 'r:*') as tar:
        for m in tar.getmembers():
            n=PurePosixPath(m.name)
            if n.is_absolute() or any(part in ('','.','..') for part in n.parts):
                raise RuntimeError(f'unsafe archive member {m.name!r}')
            if m.issym() or m.islnk() or not (m.isfile() or m.isdir()):
                raise RuntimeError(f'non-regular archive member {m.name!r}')
        tar.extractall(dest, filter='data')
    children=list(dest.iterdir())
    if len(children)==1 and children[0].is_dir() and (children[0]/'web').is_dir():
        wrapped=children[0]
        for item in list(wrapped.iterdir()): item.rename(dest/item.name)
        wrapped.rmdir()
    if not (dest/'web').is_dir(): raise RuntimeError('archive lacks web tree')
    return dest

def apply(root: Path, overlays: Path) -> None:
    patches=sorted(overlays.glob('*.patch'), key=lambda p:p.name.encode())
    if [p.name for p in patches] != ['10-webnames.patch','20-webmedia.patch','30-previewui.patch']:
        raise RuntimeError('overlay order or patch set is incomplete')
    for patch in patches:
        subprocess.run(['patch','--batch','--forward','--fuzz=0','-p1','-i',str(patch)], cwd=root, check=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    for files in sorted((p for p in overlays.glob('*/files') if p.is_dir()), key=lambda p:p.parent.name.encode()):
        for src in files.rglob('*'):
            if src.is_dir(): continue
            if src.is_symlink() or not src.is_file(): raise RuntimeError(f'bad payload {src}')
            dst=root/src.relative_to(files); dst.parent.mkdir(parents=True,exist_ok=True); shutil.copyfile(src,dst)

def main() -> int:
    ap=argparse.ArgumentParser()
    ap.add_argument('--source-archive',type=Path,required=True)
    ap.add_argument('--overlay',type=Path,required=True)
    ap.add_argument('--manifest',type=Path,required=True)
    ap.add_argument('--evidence',type=Path)
    args=ap.parse_args()
    expected=json.loads(args.manifest.read_text())
    if expected['unique_paths'] != 68 or expected['layer_counts'] != {'webmedia':15,'webnames':42,'previewui':13}:
        raise RuntimeError('manifest does not describe the expected 42/15/13 overlay')
    if args.evidence:
        evidence=args.evidence.read_text()
        if 'webnames 42' not in evidence or 'previewui 13' not in evidence or 'webmedia 15' not in evidence or 'actual merged paths 68' not in evidence:
            raise RuntimeError('webbuild overlay evidence does not match the manifest')
    with tempfile.TemporaryDirectory(prefix='studio-source-reconstruct-') as name:
        root=safe_extract(args.source_archive.resolve(),Path(name))
        apply(root,args.overlay.resolve())
        actual={}
        for rel in expected['paths']:
            p=root/rel
            if not p.is_file() or p.is_symlink(): raise RuntimeError(f'missing reconstructed path {rel}')
            actual[rel]=digest(p)
        if actual != expected['paths']:
            bad=[rel for rel in expected['paths'] if actual.get(rel)!=expected['paths'][rel]]
            raise RuntimeError('hash mismatch: '+', '.join(bad))
        print(f'PASS reconstructed {len(actual)} paths in order webnames, webmedia, previewui')
    return 0
if __name__=='__main__': raise SystemExit(main())
