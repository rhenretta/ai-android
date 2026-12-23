"""Regenerate the on-device pronunciation groups from a pinned CMUdict wheel.

    python3 -m pip download --only-binary=:all: --no-deps cmudict==1.1.1
    python3 scripts/build_spoken_names.py cmudict-1.1.1-py3-none-any.whl

The wheel is only read as a zip. Android needs no Python or network service.
"""
from collections import defaultdict
import hashlib
from pathlib import Path
import re
import sys
from zipfile import ZipFile


WHEEL_SHA256 = "4b4737c0fa52375b1601d7b63824f155879a824064b6ecac07d347eae60fc046"
DESTINATION = Path(__file__).resolve().parents[1] / "app/src/main/resources/joan"


def groups(data):
    sounds = defaultdict(set)
    for row in data.splitlines():
        entry = row.partition("#")[0].split()
        if len(entry) < 2:
            continue
        word = re.sub(r"\(\d+\)$", "", entry[0])
        if re.fullmatch("[a-z]{2,}", word):
            sounds[word].add(tuple(entry[1:]))

    # Keep stress markers. Sharing just one of several pronunciations is
    # insufficient, and cannot make unrelated names equivalent transitively.
    spellings = defaultdict(list)
    for word, pronunciations in sounds.items():
        spellings[frozenset(pronunciations)].append(word)
    return sorted(" ".join(sorted(group)) for group in spellings.values() if len(group) > 1)


def main(wheel):
    if hashlib.sha256(wheel.read_bytes()).hexdigest() != WHEEL_SHA256:
        raise SystemExit("Expected the pinned cmudict 1.1.1 wheel")
    with ZipFile(wheel) as source:
        lines = groups(source.read("cmudict/data/cmudict.dict").decode("utf-8"))
        notice = source.read("cmudict/data/LICENSE")
    DESTINATION.mkdir(parents=True, exist_ok=True)
    (DESTINATION / "homophones.txt").write_bytes(("\n".join(lines) + "\n").encode("ascii"))
    (DESTINATION / "cmudict-license.txt").write_bytes(notice)
    print(f"{len(lines)} groups with {sum(len(line.split()) for line in lines)} spellings")


if __name__ == "__main__":
    main(Path(sys.argv[1]))
