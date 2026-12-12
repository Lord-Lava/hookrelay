#!/bin/sh
# Runs the verification cases (cases.tsv) against samples/shell/verify.sh.
set -u
cases=$1 sample=$2
body_file=$(mktemp)
# A directory and file whose path spells vector A's valid signature item, in the working directory,
# so the glob case would be accepted if the sample expanded the header against files.
work=$(mktemp -d)
valid=$(head -n 1 "$cases" | cut -f 6)
mkdir -p "$work/${valid%/*}" && touch "$work/$valid"
cd "$work"

failures=0
tab=$(printf '\t')
while IFS="$tab" read -r name secret id timestamp body header now expected; do
  printf '%s' "$body" | openssl base64 -d -A > "$body_file"
  if sh "$sample" "$secret" "$id" "$timestamp" "$body_file" "$header" "$now"; then actual=true; else actual=false; fi
  if [ "$actual" = "$expected" ]; then
    echo "PASS $name"
  else
    failures=$((failures + 1))
    echo "FAIL $name (expected $expected, got $actual)"
  fi
done < "$cases"
rm -rf "$body_file" "$work"
[ "$failures" -eq 0 ]
