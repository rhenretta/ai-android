#!/usr/bin/env python3
"""Check packaged Android 64-bit libraries against the 16 KiB page-size rules.

See https://developer.android.com/guide/practices/page-sizes for LOAD and
GNU_RELRO requirements. An unaligned RELRO end is safe only when the next
writable data already starts on a different 16 KiB page.
"""
import struct
import sys
import zipfile

PAGE = 16 * 1024
PT_LOAD, PT_GNU_RELRO, PF_W = 1, 0x6474E552, 2


def issues(blob):
    if blob[:6] != b"\x7fELF\x02\x01":
        yield "expected a little-endian ELF64 library"
        return
    offset, = struct.unpack_from("<Q", blob, 32)
    size, count = struct.unpack_from("<HH", blob, 54)
    writes = []
    protected = []
    loads = 0
    for i in range(count):
        kind, flags, file_pos, address, _, _, length, alignment = struct.unpack_from(
            "<II6Q", blob, offset + i * size)
        if kind == PT_LOAD:
            loads += 1
            if alignment < PAGE or (address - file_pos) % PAGE:
                yield f"LOAD segment {i} is not 16 KiB aligned"
            if flags & PF_W:
                writes.append((address, address + length))
        elif kind == PT_GNU_RELRO:
            protected.append(address + length)
    if not loads:
        yield "no LOAD segments"
    for end in protected:
        rounded = (end + PAGE - 1) // PAGE * PAGE
        if any(max(start, end) < min(stop, rounded) for start, stop in writes):
            yield "GNU_RELRO would protect subsequent writable data"


def check(path):
    errors = []
    count = 0
    with zipfile.ZipFile(path) as apk, open(path, "rb") as raw:
        for entry in apk.infolist():
            name = entry.filename
            if not name.startswith(("lib/arm64-v8a/", "lib/x86_64/")) or not name.endswith(".so"):
                continue
            count += 1
            if entry.compress_type == zipfile.ZIP_STORED:
                raw.seek(entry.header_offset + 26)
                filename, extra = struct.unpack("<HH", raw.read(4))
                if (entry.header_offset + 30 + filename + extra) % PAGE:
                    errors.append(f"{name} has an unaligned ZIP entry")
            errors.extend(f"{name} {error}" for error in issues(apk.read(entry)))
    if errors:
        sys.exit("\n".join(errors))
    if not count:
        sys.exit("No 64-bit native libraries found.")
    print(f"{count} native libraries passed ZIP, LOAD and GNU_RELRO checks.")


if __name__ == "__main__":
    check(sys.argv[1])
