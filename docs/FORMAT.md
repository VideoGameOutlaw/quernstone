# The QST file format

A QST file holds one immutable set of rows. It is written to a temporary file, synced and renamed, so a file under its
final name is complete. All fixed-width numbers are little-endian. `uvar` is an LEB128 varint, `svar` a zigzag varint,
`str` a `uvar` byte count followed by UTF-8.

```
"QST1"
row group 0:  column chunk 0 | column chunk 1 | ...
row group 1:  ...
footer
u32 CRC-32C of the footer | u32 footer length | "QST1"
```

A row group has up to 65,536 rows. A column chunk is an optional Bloom block, an optional dictionary block, then one
data block per 2,048 rows, so a block decodes straight into one vector. Every block is

```
u32 CRC-32C of the payload | payload
```

The payload lengths live in the footer. A reader checks every checksum before it decodes, and the decoders check every
length and code again, so damage produces an error and never a crash or an endless loop.

## Footer

```
uvar columns, then per column: str name, type
uvar rows
uvar groups, then per group:
  uvar rows
  per column:
    uvar chunk offset
    u8   has NULL
    zone map: minimum, maximum      (u8 0 = unknown, or u8 1 and the value)
    uvar Bloom words (0 = none), uvar Bloom payload length when present
    uvar dictionary entries + 1 (0 = none), uvar dictionary payload length when present
    uvar payload length of each data block
```

A type is its kind as one byte; DECIMAL adds precision and scale, LIST, STRUCT and MAP add a field count and then each
field's name and type. Zone maps are exact bounds. They are unknown when a column holds NaN, only NULLs, a string
longer than 256 characters or one outside the Basic Multilingual Plane (where UTF-8 and UTF-16 order differ). -0.0 is
recorded as 0.0.

The Bloom filter uses 512-bit blocks with six bits per key and about 12 to 24 bits per distinct value.

## Data blocks

A block starts with a null map: `0` no NULLs, `1` only NULLs (nothing follows), `2` a bitmap. NULL positions keep a
placeholder in the value stream, usually the previous value, so they cost little.

| Physical type | Encoding |
|---|---|
| integers, booleans, dates, timestamps, DECIMAL up to 18 digits | integer stream |
| DOUBLE | decimal (ALP-style) stream or raw |
| VARCHAR | integer stream of dictionary codes, or a string block |
| DECIMAL above 18 digits | integer streams of the high and the low 64 bits |
| INTERVAL | integer streams of months, days and microseconds |
| LIST, MAP | integer stream of lengths, then the child values as a nested block (keys, then values) |
| STRUCT | one nested block per field |

**Integer stream.** One byte selects the form; the writer computes every size and takes the smallest.
`0` constant: svar value. `1` runs: uvar runs, svar minimum, u8 value width, u8 length width, packed values, packed
lengths. `2` frame of reference: svar minimum, u8 width, packed values. `3` delta: svar first, svar smallest delta, u8
width, packed deltas. Packing is least significant bit first, and arithmetic wraps at 64 bits.

**Decimal stream.** `0`: raw IEEE bits. `1`: u8 e, u8 f, an integer stream q, uvar exception count, then per exception a
uvar position delta and the raw bits. A value is q * 10^f / 10^e. The writer searches all pairs (e, f) on a sample. A
value whose bits would change is an exception.

**String block.** `0` plain: an integer stream of byte lengths, then the bytes. `1` symbol table: u8 count, each symbol
as u8 length and 1 to 8 bytes, an integer stream of compressed lengths, then the codes. Code 255 escapes one literal
byte. The table is trained in five rounds in the manner of FSST.

**Dictionary.** A string chunk gets a dictionary when at most a quarter of its rows are distinct. All rows with the same
code share one string object after decoding.

# Parquet

`quernstone.parquet` reads and writes Apache Parquet. It writes data pages of version 1 or 2 with checksums, in the
encodings PLAIN, RLE_DICTIONARY, DELTA_BINARY_PACKED, DELTA_LENGTH_BYTE_ARRAY and DELTA_BYTE_ARRAY, uncompressed or
with Snappy or LZ4_RAW. It also reads PLAIN_DICTIONARY, RLE booleans, BYTE_STREAM_SPLIT, FLOAT, INT96 timestamps and
the two-level legacy list layouts. Not supported: GZIP, ZSTD, Brotli, BIT_PACKED levels, encryption, page indexes and
Parquet's own Bloom filters. Unannotated binary columns are read as text. `tools/parquet_check.py` is an independent
reader in Python that the tests use to verify the written bytes. No other Parquet implementation has been run against
these files.
