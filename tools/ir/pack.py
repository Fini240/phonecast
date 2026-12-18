"""python3 -B tools/ir/pack.py /path/to/Flipper-IRDB (CC0), from repo root."""
import hashlib
import re
import struct
import sys
import zlib
from collections import Counter
from pathlib import Path
import irprotocols as ir

root = Path(sys.argv[1])
assets = Path('android/app/src/main/assets')
groups = {
    'TVs': 'TV', 'ACs': 'Air conditioners', 'Cable_Boxes': 'Set-top boxes',
    'Streaming_Devices': 'Streaming boxes', 'Audio_and_Video_Receivers': 'Receivers & amps',
    'SoundBars': 'Soundbars', 'LED_Lighting': 'LED lights', 'DVD_Players': 'DVD',
    'CD_Players': 'CD players', 'KVMs': 'KVM', 'DVB-T': 'Set-top boxes',
    'TV_Tuner': 'Set-top boxes', 'Universal_TV_Remotes': 'TV',
}
csv = {'tv': 'TV', 'plasma': 'TV', 'cable box': 'Set-top boxes', 'satellite': 'Set-top boxes',
       'dvd player': 'DVD', 'cd player': 'CD players', 'projector': 'Projectors',
       'video projector': 'Projectors', 'vcr': 'VCR', 'monitor': 'Monitors',
       'receiver': 'Receivers & amps', 'amplifier': 'Receivers & amps',
       'pre-amplifier': 'Receivers & amps', 'lighting controller': 'LED lights'}

def clean(text):
    return ' '.join(text.replace('_', ' ').split())

def describe(path):
    parts = path.parts
    brand = clean(parts[1])
    model = clean(path.stem)
    group = groups.get(parts[0], clean(parts[0]))
    if parts[0] == '_Converted_':
        brand = clean(parts[3])
        kind = clean(' '.join(parts[4:-1]))
        group = csv.get(kind.lower(), 'More brands')
        model = (kind + ' ' + model).strip()
    if not model.lower().startswith(brand.lower()):
        model = brand + ' ' + model
    return group, model

def duration(n):
    if n <= 2032:
        return bytes([max(2, (n + 8) // 16)])
    out = bytearray()
    while n >= 128:
        out.append(min(254, (n & 127) | 128))
        n >>= 7
    out.append(n)
    return bytes(out)

def encode(signal):
    hz, us = ir.encode(signal)
    if not (25000 <= hz <= 60000 and 3 <= len(us) <= 2000 and sum(us) <= 700000):
        raise ValueError()
    if len(us) % 2:
        us.append(10000)
    pairs = list(zip(us[::2], us[1::2]))
    common = [pair for pair, _ in Counter(pairs).most_common(2)]
    short, long = sorted((common * 2)[:2], key=sum)
    data = bytearray(b''.join(map(duration, long + short)) + b'\xff\xff\xff')
    for pair in pairs:
        if pair == short:
            data.append(0)
        elif pair == long:
            data.append(1)
        else:
            data.extend(duration(pair[0]) + duration(pair[1]))
    return struct.pack('>HH', hz, len(data)) + data

def buttons(path):
    commands = []
    names = Counter()
    for entry in ir.parse_ir(path.read_text(errors='replace')):
        name = clean(entry['name'])
        signal = entry['signal']
        if not name or len(name) > 90 or len(signal.get('data', [])) > 2000:
            continue
        try:
            variants = 2 if signal.get('protocol') in ('RC5','RC5X','RC6') else 1
            payload = b''.join(encode(signal) for _ in range(variants))
        except (ValueError, KeyError, OverflowError):
            continue
        names[name] += 1
        if names[name] > 1:
            name += ' (' + str(names[name]) + ')'
        label = name.encode()
        commands.append(struct.pack('>H', len(label)) + label + bytes([variants]) + payload)
    return commands

rows = []
seen = set()
with (assets / 'library.irpack').open('wb') as out:
    for source in sorted(root.rglob('*.ir')):
        path = source.relative_to(root)
        if len(path.parts) < 3 or path.parts[0] in ('Handicap_Ceiling_Lifts', 'Fireplaces', 'Heaters'):
            continue
        if path.parts[0] == '_Converted_' and len(path.parts) < 5:
            continue
        group, model = describe(path)
        keys = buttons(source)
        if not keys:
            continue
        block = zlib.compress(b''.join(keys), 9)
        digest = hashlib.sha256(block).digest()
        if (group, model, digest) in seen:
            continue
        seen.add((group, model, digest))
        uid = hashlib.sha256(str(path).encode()).hexdigest()[:12]
        rows.append((uid, group, model, len(keys), out.tell(), len(block)))
        out.write(block)
assert len({r[0] for r in rows}) == len(rows) > 1000
with (assets / 'library.tsv').open('w') as f:
    for row in sorted(rows, key=lambda r: r[2].casefold()):
        print(*row, sep='\t', file=f)
print(len(rows), sum(r[3] for r in rows), max(r[3] for r in rows), Counter(r[1] for r in rows))
