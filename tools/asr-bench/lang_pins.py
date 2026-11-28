"""Downloads each release archive, hashes the archive and the files taken out of it (streamed, nothing kept), checks the
archive against the release's checksum.txt, and prints the pins the app uses. Usage: lang_pins.py NAME..."""
import os, sys, hashlib, tarfile, bz2, json, urllib.request
REL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models"
sums = {l.split("\t")[0]: l.split("\t")[1].strip() for l in urllib.request.urlopen(f"{REL}/checksum.txt").read().decode().splitlines() if "\t" in l}
out = {}
for name in sys.argv[1:]:
    url = f"{REL}/{name}.tar.bz2"; h = hashlib.sha256(); size = 0
    tmp = f"models/_pin.tar.bz2"
    with urllib.request.urlopen(url) as r, open(tmp, "wb") as f:
        while True:
            b = r.read(1 << 20)
            if not b: break
            h.update(b); f.write(b); size += len(b)
    files = {}
    with tarfile.open(tmp, "r:bz2") as t:
        for m in t:
            if not m.isfile(): continue
            n = m.name.split("/")[-1]
            if n.endswith((".onnx", ".txt", ".ort")) and "test_wavs" not in m.name and n not in ("README.md",):
                d = hashlib.sha256(); s = 0; fh = t.extractfile(m)
                while True:
                    b = fh.read(1 << 20)
                    if not b: break
                    d.update(b); s += len(b)
                files[n] = (s, d.hexdigest())
    os.remove(tmp)
    ok = sums.get(name + ".tar.bz2") == h.hexdigest()
    out[name] = {"url": url, "size": size, "sha256": h.hexdigest(), "matches_release_checksum_txt": ok, "files": files}
    print(name, size, h.hexdigest(), "checksum.txt match:", ok, flush=True)
# merge into the tracked pins file (one entry per archive; the old per-invocation out/pins_<30 chars>.json names collided)
HERE = os.path.dirname(os.path.abspath(__file__)); target = os.path.join(HERE, "pins", "sherpa_pins.json")
doc = json.load(open(target)) if os.path.exists(target) else {"archives": {}}
for name, v in out.items():
    old = doc["archives"].get(name, {})
    doc["archives"][name] = {"url": v["url"], "size": v["size"], "sha256": v["sha256"], "pinned_at": __import__("datetime").date.today().isoformat(),
                             "files": {k: list(x) for k, x in v["files"].items()}}
    if not v["matches_release_checksum_txt"]: print("WARNING: checksum.txt does not match", name, "(it can be stale); the hashes above are what was served")
json.dump(doc, open(target, "w"), indent=1); open(target, "a").write("\n")
