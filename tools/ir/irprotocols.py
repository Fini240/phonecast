"""
Flipper-Zero-compatible IR encoders + .ir file parser.

Bit layouts and timings mirror flipperzero-firmware lib/infrared/encoder_decoder,
so codes from Flipper-IRDB (decoded by a Flipper) re-encode exactly.

encode(signal) -> (carrier_hz, [mark, space, mark, ...] µs)
"""

COMMON_FREQ = 38000

# ── helpers ──────────────────────────────────────────────────────────────
def _pdwm(value, nbits, preamble, bit1, bit0, stop_mark=True):
    """pulse-distance / pulse-width coding, LSB first (Flipper common encoder)."""
    out = list(preamble)
    for i in range(nbits):
        out += bit1 if (value >> i) & 1 else bit0
    pwm = bit1[1] == bit0[1]  # equal spaces → width coded → ends on mark already
    if stop_mark and not pwm:
        out.append(bit1[0])
    return out


def _end_with_gap(durs, total_period=None, gap=None):  # noqa
    """make sure the list ends with a space of the right length."""
    durs = list(durs)
    if len(durs) % 2 == 0:  # ends with a space already — fold it
        durs[-1] += gap or 0
        return durs
    if total_period:
        g = max(total_period - sum(durs), 4000)
    else:
        g = gap
    durs.append(g)
    return durs


def _rev8(v):
    r = 0
    for i in range(8):
        if v & (1 << i):
            r |= 1 << (7 - i)
    return r


def _manchester(bits, half, first_is_value, preamble=(), double_idx=None):
    """bits: list of 0/1 in send order. Each bit = two halves.
    first_is_value: first half level == bit (RC6) else == !bit (RC5)."""
    levels = []  # (level, duration)
    for lv, d in zip((1, 0) * (len(preamble) // 2), preamble):
        levels.append((lv, d))
    for i, b in enumerate(bits):
        d = half * (2 if i == double_idx else 1)
        a = b if first_is_value else 1 - b
        levels += [(a, d), (1 - a, d)]
    # merge equal neighbours
    merged = []
    for lv, d in levels:
        if merged and merged[-1][0] == lv:
            merged[-1][1] += d
        else:
            merged.append([lv, d])
    if merged and merged[0][0] == 0:   # idle line before first mark
        merged.pop(0)
    if merged and merged[-1][0] == 0:  # trailing space becomes the gap
        merged.pop()
    return [d for _, d in merged]


# ── protocols ────────────────────────────────────────────────────────────
def _nec_family(protocol, a, c):
    if protocol == "NEC":
        a, c = a & 0xFF, c & 0xFF
        v = a | ((~a & 0xFF) << 8) | (c << 16) | ((~c & 0xFF) << 24)
        n = 32
    elif protocol == "NECext":
        v = (a & 0xFFFF) | ((c & 0xFFFF) << 16)
        n = 32
    elif protocol == "NEC42":
        v = (a & 0x1FFF) | ((~a & 0x1FFF) << 13) | ((c & 0xFF) << 26) | ((~c & 0xFF) << 34)
        n = 42
    else:  # NEC42ext
        v = (a & 0x3FFFFFF) | ((c & 0xFFFF) << 26)
        n = 42
    d = _pdwm(v, n, (9000, 4500), (560, 1690), (560, 560))
    return COMMON_FREQ, _end_with_gap(d, total_period=110000)


def _samsung32(a, c):
    a, c = a & 0xFF, c & 0xFF
    v = a | (a << 8) | (c << 16) | ((~c & 0xFF) << 24)
    d = _pdwm(v, 32, (4500, 4500), (550, 1650), (550, 550))
    return COMMON_FREQ, _end_with_gap(d, gap=46000)


def _sirc(nbits, a, c):
    amask = {12: 0x1F, 15: 0xFF, 20: 0x1FFF}[nbits]
    v = (c & 0x7F) | ((a & amask) << 7)
    frame = _pdwm(v, nbits, (2400, 600), (1200, 600), (600, 600))
    # pulse-width: the last element is a space (600) — stretch it to 45 ms period
    frame[-1] = 45000 - sum(frame[:-1])
    return 40000, frame * 3


_rc_toggle = {"rc5": 0, "rc6": 0}


def _rc5(x, a, c):
    t = _rc_toggle["rc5"]
    _rc_toggle["rc5"] ^= 1
    bits = [1, 0 if x else 1, t]
    bits += [(a >> i) & 1 for i in range(4, -1, -1)]
    bits += [(c >> i) & 1 for i in range(5, -1, -1)]
    d = _manchester(bits, 888, first_is_value=False)
    return 36000, _end_with_gap(d, gap=27000)


def _rc6(a, c):
    t = _rc_toggle["rc6"]
    _rc_toggle["rc6"] ^= 1
    bits = [1, 0, 0, 0, t]
    bits += [(a >> i) & 1 for i in range(7, -1, -1)]
    bits += [(c >> i) & 1 for i in range(7, -1, -1)]
    d = _manchester(bits, 444, first_is_value=True, preamble=(2666, 889), double_idx=4)
    return 36000, _end_with_gap(d, gap=27000)


def _kaseikyo(a, c):
    ident = (a >> 24) & 3
    vendor = (a >> 8) & 0xFFFF
    g1, g2 = (a >> 4) & 0xF, a & 0xF
    b = [vendor & 0xFF, vendor >> 8]
    vp = b[0] ^ b[1]
    vp = (vp & 0xF) ^ (vp >> 4)
    b.append((vp & 0xF) | (g1 << 4))
    b.append((g2 & 0xF) | ((c & 0xF) << 4))
    b.append(((ident << 6) | ((c >> 4) & 0x3F)) & 0xFF)
    b.append(b[2] ^ b[3] ^ b[4])
    v = sum(x << (8 * i) for i, x in enumerate(b))
    u = 432
    d = _pdwm(v, 48, (8 * u, 4 * u), (u, 3 * u), (u, u))
    return COMMON_FREQ, _end_with_gap(d, total_period=130000)


def _rca(a, c):
    a, c = a & 0xFF, c & 0xFF
    v = (a & 0xF) | (c << 4) | ((~a & 0xF) << 12) | ((~c & 0xFF) << 16)
    d = _pdwm(v, 24, (4000, 4000), (500, 2000), (500, 1000))
    return COMMON_FREQ, _end_with_gap(d, gap=8000)


def _pioneer(a, c):
    a, c = a & 0xFF, c & 0xFF
    v = a | ((~a & 0xFF) << 8) | (c << 16) | ((~c & 0xFF) << 24)
    frame = _pdwm(v, 32, (8500, 4225), (500, 1500), (500, 500))
    frame = _end_with_gap(frame, gap=26000)
    return 40000, frame * 2


PROTOCOLS = {
    "NEC": lambda a, c: _nec_family("NEC", a, c),
    "NECext": lambda a, c: _nec_family("NECext", a, c),
    "NEC42": lambda a, c: _nec_family("NEC42", a, c),
    "NEC42ext": lambda a, c: _nec_family("NEC42ext", a, c),
    "Samsung32": _samsung32,
    "SIRC": lambda a, c: _sirc(12, a, c),
    "SIRC15": lambda a, c: _sirc(15, a, c),
    "SIRC20": lambda a, c: _sirc(20, a, c),
    "RC5": lambda a, c: _rc5(False, a, c),
    "RC5X": lambda a, c: _rc5(True, a, c),
    "RC6": _rc6,
    "Kaseikyo": _kaseikyo,
    "RCA": _rca,
    "Pioneer": _pioneer,
}


def encode(sig):
    """sig: {'type':'parsed','protocol','address','command'} (ints)
         or {'type':'raw','frequency','data':[µs,...]}"""
    if sig.get("type") == "raw":
        data = []
        for i, x in enumerate(sig["data"][:4000]):
            x, mark = abs(int(x)), i % 2 == 0
            if not data:
                if mark and x:
                    data.append(x)
                continue
            if x == 0:
                continue
            if (len(data) % 2 == 1) == mark:  # same level as last kept → merge
                data[-1] += x
            else:
                data.append(x)
        if not data:
            raise ValueError("empty raw signal")
        return int(sig.get("frequency") or COMMON_FREQ), data
    proto = PROTOCOLS.get(sig.get("protocol"))
    if not proto:
        raise ValueError(f"unsupported protocol {sig.get('protocol')}")
    return proto(int(sig["address"]), int(sig["command"]))


# ── Flipper .ir files ────────────────────────────────────────────────────
def _le_hex(s):
    bs = [int(x, 16) for x in s.split()]
    return sum(b << (8 * i) for i, b in enumerate(bs))


def parse_ir(text):
    buttons, cur = [], {}

    def flush():
        if "name" in cur and "type" in cur:
            try:
                if cur["type"] == "parsed":
                    buttons.append({"name": cur["name"], "signal": {
                        "type": "parsed", "protocol": cur["protocol"],
                        "address": _le_hex(cur["address"]), "command": _le_hex(cur["command"])}})
                elif cur["type"] == "raw":
                    buttons.append({"name": cur["name"], "signal": {
                        "type": "raw", "frequency": int(cur.get("frequency", COMMON_FREQ)),
                        "data": [int(x) for x in cur["data"].split()]}})
            except (KeyError, ValueError):
                pass
        cur.clear()

    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        if ":" not in line:
            continue
        k, v = line.split(":", 1)
        k, v = k.strip(), v.strip()
        if k == "name":
            flush()
        if k == "data" and "data" in cur:  # multi-line raw data
            cur["data"] += " " + v
        else:
            cur[k] = v
    flush()
    return buttons
