#!/bin/sh
# Runs the verification cases (cases.tsv) against samples/shell/verify.sh.
set -u
cases=$1 sample=$2
body_file=$(mktemp)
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
rm -f "$body_file"
[ "$failures" -eq 0 ]
