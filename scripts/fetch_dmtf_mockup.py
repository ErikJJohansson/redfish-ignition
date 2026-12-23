#!/usr/bin/env python3
"""Download a DMTF public mockup at test-setup time (not committed).

Source: DMTF/Redfish-Publications (BSD 3-Clause; see LICENSE.md in that repo).
Crawls @odata.id links from the service root and writes <dest>/redfish/v1/.../index.json.
Known mockup defects are preserved as-is -- tests against them must expect them
(see MOCKUP-INVENTORY.md and SCHEMA-NOTES-POWER.md).

Usage: fetch_dmtf_mockup.py [dest-dir] [--mockup NAME]
       NAME defaults to public-cooling-unit; public-pdu is the power one.
       Without dest-dir, writes build/dmtf-<NAME>.
"""
import json, sys, urllib.request
from pathlib import Path
args = sys.argv[1:]
mockup = "public-cooling-unit"
if "--mockup" in args:
    i = args.index("--mockup"); mockup = args[i + 1]; del args[i:i + 2]
if not mockup.replace("-", "").isalnum():
    sys.exit(f"refusing odd mockup name {mockup!r}")
BASE = f"https://raw.githubusercontent.com/DMTF/Redfish-Publications/main/mockups/{mockup}"
dest = Path(args[0] if args else f"build/dmtf-{mockup}")
seen, queue, missing = set(), ["/redfish/v1"], []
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
    try:
        with urllib.request.urlopen(url, timeout=30) as r: data = json.load(r)
    except Exception as e:  # dangling link in the mockup itself: record, keep crawling
        missing.append(f"{uri}: {e}"); continue
    p = dest / uri.lstrip("/"); p.mkdir(parents=True, exist_ok=True)
    (p / "index.json").write_text(json.dumps(data, indent=2) + "\n")
    queue += [l for l in links(data) if l.rstrip("/") not in seen]
print(f"{len(seen) - len(missing)} resources -> {dest}")
for m in missing: print("MISSING (linked but not in mockup):", m)
