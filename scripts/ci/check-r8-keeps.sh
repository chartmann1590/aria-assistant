#!/usr/bin/env bash
# Fails if R8 renamed any LiteRT-LM class or member. The native library calls
# back into these by name; a renamed callback aborts the process on the first
# reply ("no non-static method ...onMessage(Ljava/lang/String;)V").
set -euo pipefail
mapping="$1"
[ -f "$mapping" ] || { echo "mapping not found: $mapping"; exit 1; }
# Compiler-generated $$ExternalSynthetic* lambda holders are created by R8
# itself and are never looked up by name from native code, so skip them.
renamed=$(grep -E '^com\.google\.ai\.edge\.litertlm\.[^ ]+ -> ' "$mapping" \
  | grep -v 'ExternalSynthetic' \
  | awk '{ if ($1 != substr($3,1,length($3)-1)) print }' || true)
members=$(awk '
  /^[^ ]/ { cls = $1; inlit = (cls ~ /^com\.google\.ai\.edge\.litertlm\./) ; next }
  inlit && /->/ {
    split($0, a, " -> "); left=a[1]; right=a[2]
    n=split(left, parts, " "); name=parts[n]; sub(/\(.*/, "", name)
    if (name != right && right != "") print cls ": " $0
  }' "$mapping" | grep -E 'onMessage|onDone|onError' || true)
count=$(grep -cE '^com\.google\.ai\.edge\.litertlm\.' "$mapping" || true)
echo "LiteRT-LM classes in mapping: $count"
if [ "${count:-0}" -eq 0 ]; then
  echo "No LiteRT-LM classes in the mapping; wrong or truncated mapping file?"; exit 1
fi
if [ -n "$renamed" ] || [ -n "$members" ]; then
  echo "R8 renamed LiteRT-LM code:"; echo "$renamed"; echo "$members"; exit 1
fi
echo "OK: no LiteRT-LM classes or callback methods renamed"
