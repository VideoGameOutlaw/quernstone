#!/usr/bin/env python3
"""Checks a Parquet file with nothing but the standard library.

It parses the Thrift footer and every page header, verifies page checksums, offsets and sizes, decodes levels and
values, and prints one line per leaf column: path, entries, non-null values, CRC-32 of the values in plain form
(integers as 8 little-endian bytes, doubles as IEEE bytes, byte arrays as they are).
"""
import struct
import sys
import zlib


class Reader:
    def __init__(self, b, p=0):
        self.b, self.p = b, p

    def take(self, n):
        assert 0 <= n and self.p + n <= len(self.b), "overrun"
        self.p += n
        return self.b[self.p - n:self.p]

    def u8(self):
        return self.take(1)[0]

    def uvar(self):
        r = s = 0
        while True:
            b = self.u8()
            r |= (b & 127) << s
            s += 7
            if b < 128:
                return r

    def svar(self):
        v = self.uvar()
        return (v >> 1) ^ -(v & 1)

    def value(self, t):
        if t in (1, 2):
            return self.u8() == 1
        if t == 3:
            return struct.unpack("<b", self.take(1))[0]
        if t in (4, 5, 6):
            return self.svar()
        if t == 7:
            return struct.unpack("<d", self.take(8))[0]
        if t == 8:
            return self.take(self.uvar())
        if t in (9, 10):
            h = self.u8()
            n = h >> 4
            if n == 15:
                n = self.uvar()
            return [self.value(h & 15) for _ in range(n)]
        if t == 12:
            return self.struct()
        raise AssertionError("thrift type %d" % t)

    def struct(self):
        f, i = {}, 0
        while True:
            h = self.u8()
            if h == 0:
                return f
            i = i + (h >> 4) if h >> 4 else self.svar()
            t = h & 15
            f[i] = t == 1 if t in (1, 2) else self.value(t)


def unpack(b, n, w):
    """n values of w bits, least significant bit first."""
    x, mask = int.from_bytes(b, "little"), (1 << w) - 1
    if n <= 64:
        return [(x >> (i * w)) & mask for i in range(n)]
    out = []
    for s in range(0, n, 64):
        part = int.from_bytes(b[s * w // 8:(s * w + 64 * w + 7) // 8], "little")
        out += [(part >> (i * w)) & mask for i in range(min(64, n - s))]
    return out


def hybrid(r, n, w):
    out = []
    while len(out) < n:
        h = r.uvar()
        if h & 1:
            k = (h >> 1) * 8
            out += unpack(r.take((h >> 1) * w), k, w)
        else:
            out += [int.from_bytes(r.take((w + 7) // 8), "little")] * (h >> 1)
    return out[:n]


def delta(r):
    block, mini, n, v = r.uvar(), r.uvar(), r.uvar(), r.svar()
    out, per = [v], block // mini
    while len(out) < n:
        low = r.svar()
        widths = r.take(mini)
        for w in widths:
            if len(out) >= n:
                break
            for d in unpack(r.take(per * w // 8), per, w):
                if len(out) < n:
                    v = (v + low + d + (1 << 63)) % (1 << 64) - (1 << 63)
                    out.append(v)
    return out[:n]


def snappy(b):
    r, out = Reader(b), bytearray()
    n = r.uvar()
    while r.p < len(b):
        t = r.u8()
        if t & 3 == 0:
            k = t >> 2
            if k >= 60:
                k = int.from_bytes(r.take(k - 59), "little")
            out += r.take(k + 1)
            continue
        if t & 3 == 1:
            k, off = (t >> 2 & 7) + 4, (t >> 5) << 8 | r.u8()
        else:
            k, off = (t >> 2) + 1, int.from_bytes(r.take(2 if t & 3 == 2 else 4), "little")
        assert 0 < off <= len(out)
        for _ in range(k):
            out.append(out[-off])
    assert len(out) == n
    return bytes(out)


def lz4(b):
    r, out = Reader(b), bytearray()

    def more(v):
        if v == 15:
            while True:
                x = r.u8()
                v += x
                if x != 255:
                    break
        return v
    while True:
        t = r.u8()
        out += r.take(more(t >> 4))
        if r.p == len(b):
            return bytes(out)
        off, k = int.from_bytes(r.take(2), "little"), more(t & 15) + 4
        assert 0 < off <= len(out)
        for _ in range(k):
            out.append(out[-off])


def plain(r, n, phys, flen):
    if phys == 0:
        return unpack(r.take((n + 7) // 8), n, 1)
    if phys in (1, 2):
        w = 4 * phys
        return list(struct.unpack("<%d%s" % (n, "iq"[phys - 1]), r.take(n * w)))
    if phys == 5:
        return list(struct.unpack("<%dd" % n, r.take(8 * n)))
    if phys == 6:
        return [r.take(struct.unpack("<I", r.take(4))[0]) for _ in range(n)]
    assert phys == 7, "physical type %d" % phys
    return [r.take(flen) for _ in range(n)]


def values(r, n, phys, flen, enc):
    if enc == 0:
        return plain(r, n, phys, flen)
    if enc == 5:
        return delta(r)
    if enc == 6:
        return [r.take(k) for k in delta(r)]
    raise AssertionError("encoding %d" % enc)


def delta_bytes(r):
    pre, lens, out, last = delta(r), delta(r), [], b""
    for p, k in zip(pre, lens):
        last = last[:p] + r.take(k)
        out.append(last)
    return out


def leaves(schema):
    out, pos = [], [1]

    def walk(path, d, rep):
        e = schema[pos[0]]
        pos[0] += 1
        kind = e.get(3, 0)
        d += kind != 0
        rep += kind == 2
        path = path + [e[4].decode()]
        if 1 in e:
            out.append((path, d, rep, e))
        for _ in range(e.get(5, 0)):
            walk(path, d, rep)
    for _ in range(schema[0][5]):
        walk([], 0, 0)
    assert pos[0] == len(schema), "schema does not close"
    return out


def check(name):
    b = open(name, "rb").read()
    assert b[:4] == b"PAR1" and b[-4:] == b"PAR1", "magic"
    n = struct.unpack("<I", b[-8:-4])[0]
    r = Reader(b[:-8], len(b) - 8 - n)
    meta = r.struct()
    assert r.p == len(b) - 8, "footer length"
    cols = leaves(meta[2])
    sums = [[0, 0, 0] for _ in cols]
    rows, expect = 0, 4
    for g in meta[4]:
        rows += g[3]
        assert len(g[1]) == len(cols)
        total = 0
        for ci, (chunk, (path, md, mr, el)) in enumerate(zip(g[1], cols)):
            m = chunk[3]
            assert m[1] == el[1] and [x.decode() for x in m[3]] == path, "column identity"
            start = m.get(11, m[9])
            assert start == expect, "chunks are not contiguous"
            expect = start + m[7]
            total += m[6]
            r = Reader(b[:expect], start)
            seen = plainsize = tops = nulls = 0
            dic = None
            while r.p < expect:
                at = r.p
                h = r.struct()
                plainsize += r.p - at + h[2]
                body = r.take(h[3])
                assert zlib.crc32(body) == h[4] & 0xffffffff, "page checksum"
                unz = {0: lambda x: x, 1: snappy, 7: lz4}[m[4]]
                if h[1] == 2:
                    raw = unz(body)
                    assert len(raw) == h[2]
                    dic = plain(Reader(raw), h[7][1], el[1], el.get(2, 0))
                    continue
                if h[1] == 0:
                    d = h[5]
                    raw = unz(body)
                    assert len(raw) == h[2], "page size"
                    q = Reader(raw)
                    reps = hybrid(Reader(q.take(struct.unpack("<I", q.take(4))[0])), d[1], mr.bit_length()) if mr else [0] * d[1]
                    defs = hybrid(Reader(q.take(struct.unpack("<I", q.take(4))[0])), d[1], md.bit_length()) if md else [0] * d[1]
                    enc = d[2]
                else:
                    assert h[1] == 3
                    d = h[8]
                    q = Reader(body)
                    reps = hybrid(Reader(q.take(d[6])), d[1], mr.bit_length()) if mr else [0] * d[1]
                    defs = hybrid(Reader(q.take(d[5])), d[1], md.bit_length()) if md else [0] * d[1]
                    rest = q.take(len(body) - q.p)
                    if d.get(7, True) and rest:
                        rest = unz(rest)
                    assert len(rest) + d[5] + d[6] == h[2], "page size"
                    assert d[2] == sum(x < md for x in defs) and d[3] == reps.count(0), "v2 counts"
                    q = Reader(rest)
                    enc = d[4]
                assert enc in m[2], "encoding not listed"
                assert max(defs, default=0) <= md and max(reps, default=0) <= mr and reps[0] == 0
                seen += d[1]
                tops += reps.count(0)
                k = defs.count(md)
                nulls += d[1] - k
                if k == 0:
                    vals = []
                elif enc == 8:
                    w = q.u8()
                    vals = [dic[i] for i in hybrid(q, k, w)]
                elif enc == 7:
                    vals = delta_bytes(q)
                else:
                    vals = values(q, k, el[1], el.get(2, 0), enc)
                assert len(vals) == k and (k == 0 or enc == 8 or q.p == len(q.b)), "value count"
                s = sums[ci]
                s[0] += d[1]
                s[1] += k
                fmt = {5: "<%dd"}.get(el[1], "<%dq")
                s[2] = zlib.crc32(b"".join(vals) if el[1] >= 6 else struct.pack(fmt % k, *vals), s[2])
            assert seen == m[5] and tops == g[3] and plainsize == m[6], "chunk totals"
            assert m[12][3] == nulls, "null count"
        assert total == g[2], "group size"
    assert rows == meta[3], "row count"
    assert expect == len(b) - 8 - n, "gap before the footer"
    for (path, _, _, _), s in zip(cols, sums):
        print(".".join(path), *s)


if __name__ == "__main__":
    for f in sys.argv[1:]:
        check(f)
