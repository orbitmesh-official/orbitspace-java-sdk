#!/usr/bin/env python3
"""Ensure generated operations retain the complete admitted public boundary."""
import hashlib
import json
from pathlib import Path
import re

SDK = Path(__file__).resolve().parents[1]
manifest = json.loads((SDK / 'api/public-contract.json').read_text())
original = (SDK / 'api/openapi.yaml').read_text()
expected = {item['operationId'].replace('_', '').lower() for item in manifest['operations']}
declared = {value.replace('_', '').lower() for value in re.findall(r'(?m)^ +operationId: (\S+)', original)}
assert expected == declared and len(declared) == len(manifest['operations'])
actual = set()
for source in (SDK / 'src/main/java/dev/orbitspace/sdk/api').glob('*.java'):
    names = set(re.findall(r'public\s+\S+\s+(\w+)\(', source.read_text()))
    actual.update(name.lower() for name in names if name.lower() in expected)
assert actual == expected, 'Generated Java operation coverage drift'
projection = re.sub(r'(?m)^( +)enum:\n(?:\1    -[^\n]*\n)+', '', original)
projection = re.sub(r'(?m)^ +format: enum\n', '', projection)
# The internal 3.0 generator adapter must not silently lower newer JSON Schema semantics.
assert not re.search(r'(?m)^ +(?:oneOf|anyOf|const|unevaluatedProperties|prefixItems|dependentSchemas|if|then|else):|^ +type: \[|^ +type: [\"\']?null[\"\']?$', original), 'Review Java projection for newer JSON Schema constructs'
projection = projection.replace('openapi: 3.1.0\n', 'openapi: 3.0.3\n', 1)
projection = projection.replace('        GoogleProtobufValue:\n', '        GoogleProtobufValue:\n            nullable: true\n')
assert not re.search(r'(?m)^ +enum:', projection), 'Unexpected enum layout'
projection = re.sub(r"(?m)^( +)(\$ref: ['\"]?#/components/schemas/GoogleProtobufValue['\"]?)$", r"\1\2\n\1nullable: true", projection)
assert (SDK / 'api/java-input.yaml').read_text() == projection
assert re.findall(r'(?m)^ +operationId: (\S+)', projection) == re.findall(r'(?m)^ +operationId: (\S+)', original)
assert not re.search(r'(?m)^public enum ', '\n'.join(p.read_text() for p in (SDK / 'src/main/java/dev/orbitspace/sdk/model').glob('*.java')))
print(f'Java SDK covers {len(expected)} admitted operations; enum projection preserves wire identity')
