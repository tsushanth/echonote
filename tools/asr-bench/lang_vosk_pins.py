"""Downloads the Vosk small zips the app pins (all 21) and merges size and SHA-256 into pins/vosk_pins.json (streamed, nothing kept).
Compare with the publisher: each MD5 should equal the one in https://alphacephei.com/vosk/models/model-list.json."""
import datetime, hashlib, json, os, urllib.request
names = ["vosk-model-small-en-us-0.15","vosk-model-small-es-0.42","vosk-model-small-fr-0.22","vosk-model-small-de-0.15","vosk-model-small-pt-0.3","vosk-model-small-cn-0.22","vosk-model-small-it-0.22","vosk-model-small-hi-0.22","vosk-model-small-ja-0.22","vosk-model-small-ko-0.22","vosk-model-small-tr-0.3","vosk-model-small-ca-0.4","vosk-model-small-kz-0.42","vosk-model-small-uz-0.22","vosk-model-small-ka-0.42","vosk-model-small-fa-0.42","vosk-model-small-nl-0.22","vosk-model-small-sv-rhasspy-0.15","vosk-model-small-ru-0.22","vosk-model-small-pl-0.22","vosk-model-small-uk-v3-small"]
HERE = os.path.dirname(os.path.abspath(__file__)); target = os.path.join(HERE, "pins", "vosk_pins.json")
doc = json.load(open(target))
for n in names:
    h = hashlib.sha256(); size = 0
    with urllib.request.urlopen(f"https://alphacephei.com/vosk/models/{n}.zip") as r:
        while True:
            b = r.read(1 << 20)
            if not b: break
            h.update(b); size += len(b)
    doc["zips"][n + ".zip"] = {"size": size, "sha256": h.hexdigest(), "pinned_at": datetime.date.today().isoformat()}; print(n, size, h.hexdigest(), flush=True)
json.dump(doc, open(target, "w"), indent=1); open(target, "a").write("\n")
