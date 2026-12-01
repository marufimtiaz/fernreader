#!/usr/bin/env bash
# C-131: public-domain Kindle books from Project Gutenberg for MOBI/AZW3 testing, into corpus/gutenberg-kindle/.
# Downloads are untrusted input: their own directory, never executed; each is kept only if it is a whole MOBI file
# (BOOKMOBI header, every record inside the file), checked with `python3 -I` from outside that directory.
# FB2 books are generated (tools/gen_ebooks.py), so nothing is downloaded for them.
# Usage: tools/fetch_ebook_corpus.sh [corpus-dir]
set -euo pipefail
OUT="${1:-$(dirname "$0")/../corpus}/gutenberg-kindle"
mkdir -p "$OUT"
CHECK='
import struct, sys
b = open(sys.argv[1], "rb").read()
if len(b) < 86 or b[60:68] != b"BOOKMOBI": sys.exit(1)
n = struct.unpack(">H", b[76:78])[0]
offs = [struct.unpack(">I", b[78 + 8 * i: 82 + 8 * i])[0] for i in range(n)]
sys.exit(0 if n and all(o < len(b) for o in offs) and offs == sorted(offs) else 1)
'
fetch() {
  [ -s "$2" ] && return 0
  for _ in 1 2 3 4 5; do
    curl --http1.1 --retry 3 -fsSL -A "Mozilla/5.0 corpus-fetch" -o "$2.part" "$1" \
      && (cd / && python3 -I -c "$CHECK" "$2.part") && mv "$2.part" "$2" && return 0
    sleep 3
  done
  rm -f "$2.part"; echo "FAILED: $1" >&2; return 1
}
# kf8.images = KF8 (AZW3); kindle.images = the older Kindle file (MOBI 6, with a KF8 part when Gutenberg adds one)
gb() { fetch "https://www.gutenberg.org/ebooks/$1.$2" "$OUT/$3"; }
gb 84   kf8.images    frankenstein-kf8.azw3
gb 84   kindle.images frankenstein.mobi
gb 11   kindle.images alice.mobi
gb 11   kf8.images    alice-kf8.azw3
gb 1342 kf8.images    pride-and-prejudice-kf8.azw3
gb 2701 kindle.images moby-dick.mobi
date -u +%F > "$OUT/DOWNLOAD_DATE"
ls -la "$OUT"
