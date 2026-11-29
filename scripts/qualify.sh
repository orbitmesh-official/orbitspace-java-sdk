#!/bin/sh
set -eu
umask 077
sdk=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd -P)
root=$(CDPATH= cd -- "$sdk/../.." && pwd -P)
if [ -f "$root/apps/developer/scripts/export-contracts.py" ]; then
  python3 -B "$sdk/scripts/verify-release.py"
  python3 -B "$sdk/scripts/export-contract.py"
  if [ -e "$root/.git" ]; then git -C "$root" diff --exit-code -- packages/sdk-java/api; fi
fi
python3 -B "$sdk/scripts/verify-contract.py"
sh "$sdk/scripts/generate.sh" --check
sh "$sdk/scripts/maven.sh" verify
printf '%s\n' 'Standalone Java SDK contract, lifecycle tests, binary, source and Javadoc packaging qualified'
