#!/usr/bin/env bash
# Downloads the live captions models listed in ModelCatalog.kt (same URLs, same pinned revisions)
# into a directory laid out for the host tests, and checks every file against its SHA-256:
#   <dir>/en-fa.tzf, silero_vad.onnx, tinylid.bin   (.gz downloads are decompressed)
#   <dir>/marian-en-fa/*  and  <dir>/marian -> marian-en-fa
# Files already present with the right hash are kept, so a restored cache costs nothing.
#
# Usage: core/livecaptions/tools/fetch-models.sh <models-dir>
# Needs: bash, curl, python3 (stdlib only).
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
dir="${1:?usage: fetch-models.sh <models-dir>}"
catalog="$here/src/main/java/dev/anilbeesetti/nextplayer/core/livecaptions/download/ModelCatalog.kt"
mkdir -p "$dir"

# One line per model: url fileName downloadSha256 gzip installedSha256
python3 - "$catalog" > "$dir/.catalog.tsv" <<'PY'
import re, sys
src = open(sys.argv[1], encoding="utf-8").read()
consts = dict(re.findall(r'const val (\w+)\s*=\s*"([^"]*)"', src))
consts.update(re.findall(r'private const val (\w+)\s*=\s*\n?\s*"([^"]*)"', src))
def expand(s, extra=None):
    env = dict(consts, **(extra or {}))
    for _ in range(5):
        s = re.sub(r'\$\{?(\w+)\}?', lambda m: env.get(m.group(1), m.group(0)), s)
    return s
def arg(block, name):
    m = re.search(name + r'\s*=\s*("([^"]*)"|true|false)', block)
    if not m:
        raise SystemExit(f"ModelCatalog.kt: no {name} in {block[:80]!r}")
    return m.group(2) if m.group(2) is not None else m.group(1)
rows = []
for block in re.findall(r'=\s*ModelFile\((.*?)\n    \)', src, re.S):
    if "url = \"$" not in block and "url =" not in block:
        continue
    if "$name" in block:  # the marian() template, expanded below
        continue
    rows.append((expand(arg(block, "url")), expand(arg(block, "fileName")),
                 arg(block, "downloadSha256"), arg(block, "gzip"), arg(block, "installedSha256")))
tmpl = re.search(r'fun marian\(.*?ModelFile\((.*?)\n    \)', src, re.S).group(1)
for name, _bytes, sha in re.findall(r'marian\(\s*"([^"]+)",\s*([\d_]+),\s*"([0-9a-f]{64})",\s*\)', src):
    extra = {"name": name}
    rows.append((expand(arg(tmpl, "url"), extra), expand(arg(tmpl, "fileName"), extra), sha, "false", sha))
if len(rows) < 7:
    raise SystemExit(f"ModelCatalog.kt: parsed only {len(rows)} models")
for r in rows:
    if "$" in r[0] + r[1]:
        raise SystemExit(f"ModelCatalog.kt: unresolved template in {r}")
    print("\t".join(r))
PY

sha() { sha256sum "$1" | cut -d' ' -f1; }
status=0
while IFS=$'\t' read -r url name dl_sha gz inst_sha; do
  dest="$dir/$name"
  mkdir -p "$(dirname "$dest")"
  if [ -f "$dest" ] && [ "$(sha "$dest")" = "$inst_sha" ]; then
    echo "ok (cached) $name"
    continue
  fi
  tmp="$dest.download"
  echo "fetching $url"
  curl -fL --retry 4 --retry-delay 5 --connect-timeout 30 -o "$tmp" "$url"
  got="$(sha "$tmp")"
  if [ "$got" != "$dl_sha" ]; then
    echo "SHA-256 mismatch for $url: got $got, expected $dl_sha" >&2
    rm -f "$tmp"
    status=1
    continue
  fi
  if [ "$gz" = "true" ]; then
    gzip -dc "$tmp" > "$dest.part"
    rm -f "$tmp"
  else
    mv "$tmp" "$dest.part"
  fi
  got="$(sha "$dest.part")"
  if [ "$got" != "$inst_sha" ]; then
    echo "SHA-256 mismatch for installed $name: got $got, expected $inst_sha" >&2
    rm -f "$dest.part"
    status=1
    continue
  fi
  mv "$dest.part" "$dest"
  echo "ok $name"
done < "$dir/.catalog.tsv"
rm -f "$dir/.catalog.tsv"
# the tests read the Marian files from <models>/marian
[ -d "$dir/marian-en-fa" ] && ln -sfn marian-en-fa "$dir/marian"
exit $status
