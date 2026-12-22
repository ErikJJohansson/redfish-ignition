#!/usr/bin/env python3
"""Check a static Redfish fixture tree: JSON parses, @odata.id matches its
folder URI, and every @odata.id / DataSourceUri link resolves in-tree.
Action targets (.../Actions/...) are endpoints, not resources, and are skipped.
Usage: validate_fixture.py <fixture-root>   # root contains redfish/v1/..."""
import json, sys
from pathlib import Path
root = Path(sys.argv[1] if len(sys.argv) > 1 else "fixtures/cdu-synthetic")
resources = {}
errors = []
for f in sorted(root.rglob("index.json")):
    uri = "/" + f.parent.relative_to(root).as_posix()
    try: resources[uri] = json.loads(f.read_text())
    except Exception as e: errors.append(f"{uri}: bad JSON: {e}")
def walk(o, src):
    if isinstance(o, dict):
        for k, v in o.items():
            if k in ("@odata.id", "DataSourceUri") and isinstance(v, str):
                t = v.split("#")[0].rstrip("/") or "/redfish/v1"
                if "/Actions/" not in t and t not in resources:
                    errors.append(f"{src}: dangling {k} -> {v}")
            else: walk(v, src)
    elif isinstance(o, list):
        for x in o: walk(x, src)
for uri, d in resources.items():
    declared = (d.get("@odata.id") or "").rstrip("/")
    if declared != uri: errors.append(f"{uri}: @odata.id is {declared!r}")
    walk(d, uri)
print(f"{len(resources)} resources, {len(errors)} errors")
for e in errors: print("ERROR", e)
sys.exit(1 if errors else 0)
