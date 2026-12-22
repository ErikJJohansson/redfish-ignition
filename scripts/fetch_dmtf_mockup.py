#!/usr/bin/env python3
"""Download DMTF's public-cooling-unit mockup at test-setup time (not committed).

Source: DMTF/Redfish-Publications (BSD 3-Clause; see LICENSE.md in that repo).
Crawls @odata.id links from the service root and writes <dest>/redfish/v1/.../index.json.
Known mockup defects are preserved as-is -- tests against it must expect them
(see MOCKUP-INVENTORY.md). Usage: fetch_dmtf_mockup.py [dest-dir]
"""
import json, sys, urllib.request
from pathlib import Path
BASE = "https://raw.githubusercontent.com/DMTF/Redfish-Publications/main/mockups/public-cooling-unit"
dest = Path(sys.argv[1] if len(sys.argv) > 1 else "build/dmtf-public-cooling-unit")
seen, queue = set(), ["/redfish/v1"]
def links(o):
    if isinstance(o, dict):
        for k, v in o.items():
            if k == "@odata.id" and isinstance(v, str): yield v
            else: yield from links(v)
    elif isinstance(o, list):
        for x in o: yield from links(x)
while queue:
    uri = queue.pop(0).split("#")[0].rstrip("/") or "/redfish/v1"
    if uri in seen or not uri.startswith("/redfish/v1"): continue
    seen.add(uri)
    url = BASE + uri.removeprefix("/redfish/v1") + "/index.json"
    with urllib.request.urlopen(url, timeout=30) as r: data = json.load(r)
    p = dest / uri.lstrip("/"); p.mkdir(parents=True, exist_ok=True)
    (p / "index.json").write_text(json.dumps(data, indent=2) + "\n")
    queue += [l for l in links(data) if l.rstrip("/") not in seen]
print(f"{len(seen)} resources -> {dest}")
