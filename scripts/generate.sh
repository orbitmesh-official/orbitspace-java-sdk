#!/bin/sh
set -eu
umask 077
sdk=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd -P)
cache=${ORBITSPACE_JAVA_TOOL_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/orbitspace-java-tools}
version=7.25.0
expected=41ce4f6b07f196676439d710759fa1ced7a08066d06ff1bf314681470289efae
mkdir -p "$cache"
jar="$cache/openapi-generator-cli-$version.jar"
if [ ! -f "$jar" ]; then
  curl --fail --silent --show-error --location --connect-timeout 10 --max-time 120 --retry 2 \
    "https://repo.maven.apache.org/maven2/org/openapitools/openapi-generator-cli/$version/openapi-generator-cli-$version.jar" -o "$jar.pending"
  printf '%s  %s\n' "$expected" "$jar.pending" | sha256sum --check --status
  mv "$jar.pending" "$jar"
fi
printf '%s  %s\n' "$expected" "$jar" | sha256sum --check --status
work=$(mktemp -d "${TMPDIR:-/tmp}/orbitspace-java-generate.XXXXXX")
trap 'rm -rf -- "$work"' EXIT HUP INT TERM
# Native 7.25 infers an Object default of null and emits JsonNullable.of(null).
# Optional fields must start undefined, so an untouched request cannot clear data.
# Use the supported template override against the exact hash-pinned upstream tool.
python3 - "$jar" "$work/templates/libraries/native/pojo.mustache" <<'PY'
from pathlib import Path
import sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as jar:
    template = jar.read('Java/libraries/native/pojo.mustache').decode()
old = 'JsonNullable.<{{{datatypeWithEnum}}}>{{#defaultValue}}of({{{.}}}){{/defaultValue}}{{^defaultValue}}undefined(){{/defaultValue}};'
assert template.count(old) == 2, 'Review the nullable template adapter after generator upgrades'
output = Path(sys.argv[2]); output.parent.mkdir(parents=True, exist_ok=True)
output.write_text(template.replace(old, 'JsonNullable.<{{{datatypeWithEnum}}}>undefined();'))
PY
java -Xmx768m -jar "$jar" generate -i "$sdk/api/java-input.yaml" -g java --library native \
  --template-dir "$work/templates" \
  --api-package dev.orbitspace.sdk.api --model-package dev.orbitspace.sdk.model --invoker-package dev.orbitspace.sdk.generated \
  --schema-mappings GoogleProtobufValue=Object \
  --additional-properties useJakartaEe=true,dateLibrary=java8,openApiNullable=true,containerDefaultToNull=true,hideGenerationTimestamp=true \
  --global-property apiTests=false,modelTests=false,apiDocs=false,modelDocs=false -o "$work" > "$work/generation.log" 2>&1 || {
    tail -n 25 "$work/generation.log"; exit 1;
  }
for part in api model generated; do
  source="$work/src/main/java/dev/orbitspace/sdk/$part"
  destination="$sdk/src/main/java/dev/orbitspace/sdk/$part"
  if [ "${1:-}" = --check ]; then diff -qr "$source" "$destination"; else
    rm -rf -- "$destination"
    cp -R "$source" "$destination"
  fi
done
printf '%s\n' 'Pinned Java API generation verified'
