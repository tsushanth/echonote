#!/usr/bin/env node
// Compares every pinned model URL with what the host serves now, using HEAD requests only (no model is downloaded).
//
//   node tools/check-model-pins.mjs [--verbose]
//
// Exit 0: nothing drifted. Exit 1: at least one pin no longer matches (the host replaced a file: new installs of that model
// would fail the integrity check until the pin is updated; see android/docs/MODEL_DOWNLOADS.md). Exit 2: a host could not be
// reached or answered something unusable, so nothing is proven either way.
//
// Checked per pin: size (Content-Length, or x-linked-size when a HEAD reports none), the Hugging Face LFS sha256 (x-linked-etag) where
// the host publishes one, and Last-Modified later than the date the pin was taken (pinned_at), which catches a re-upload that
// kept the size. Pins come from tools/asr-bench/pins/*.json, the same files SherpaModelPins.kt is generated from.
//
// This script is NOT scheduled anywhere. Run it by hand, or from whatever scheduler you choose (it needs Node 18+ and the network).
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const pinsDir = join(here, "asr-bench", "pins");
const verbose = process.argv.includes("--verbose");
const sherpa = JSON.parse(readFileSync(join(pinsDir, "sherpa_pins.json"), "utf8"));
const vosk = JSON.parse(readFileSync(join(pinsDir, "vosk_pins.json"), "utf8"));

/** @type {{label:string,url:string,size:number,sha256?:string,pinnedAt:string,lfsSha?:boolean}[]} */
const pins = [];
for (const [name, a] of Object.entries(sherpa.archives)) pins.push({ label: name, url: a.url, size: a.size, pinnedAt: a.pinned_at });
for (const f of sherpa.single_files) pins.push({ label: `${f.dir}/${f.fileName}`, url: f.url, size: f.size, sha256: f.sha256, pinnedAt: f.pinned_at, lfsSha: f.url.includes("huggingface.co") });
for (const [zip, v] of Object.entries(vosk.zips)) pins.push({ label: zip, url: vosk.base_url + zip, size: v.size, pinnedAt: v.pinned_at });

async function head(url) {
  for (let attempt = 0; attempt < 3; attempt++) {
    try {
      const r = await fetch(url, { method: "HEAD", redirect: "follow", signal: AbortSignal.timeout(30_000) });
      if (r.ok) return r;
      if (r.status < 500 && r.status !== 429) return r;
    } catch (e) { if (attempt === 2) throw e; }
    await new Promise((res) => setTimeout(res, 1000 * 2 ** attempt));
  }
  throw new Error("no usable answer");
}

async function check(p) {
  const problems = [];
  let r;
  try { r = await head(p.url); } catch (e) { return { p, unreachable: String(e.message || e) }; }
  if (!r.ok) return { p, problems: [`HTTP ${r.status}`] };
  const h = r.headers;
  const length = h.get("content-length");
  let size = Number(length !== null && length !== "0" ? length : h.get("x-linked-size") ?? length);
  if (!Number.isFinite(size) || size === 0) {
    // some HEAD answers carry no length (small Hugging Face files): ask for one byte and read the total from Content-Range
    try {
      const g = await fetch(p.url, { headers: { Range: "bytes=0-0" }, redirect: "follow", signal: AbortSignal.timeout(30_000) });
      const total = /\/(\d+)$/.exec(g.headers.get("content-range") ?? "");
      await g.body?.cancel();
      if (total) size = Number(total[1]);
    } catch { /* falls through to unreachable */ }
  }
  if (!Number.isFinite(size)) return { p, unreachable: "no size in the response" };
  if (size !== p.size) problems.push(`size ${size} but pinned ${p.size}`);
  const linked = (h.get("x-linked-etag") ?? "").replace(/"/g, "");
  if (p.lfsSha && /^[0-9a-f]{64}$/.test(linked) && linked !== p.sha256) problems.push(`LFS sha256 ${linked} but pinned ${p.sha256}`);
  const modified = h.get("last-modified");
  if (modified && new Date(modified) > new Date(p.pinnedAt + "T23:59:59Z")) problems.push(`modified ${new Date(modified).toISOString().slice(0, 10)}, after the pin of ${p.pinnedAt}`);
  if (verbose) console.log(`  ${p.label}: size ${size}, etag ${h.get("etag") ?? "-"}, linked ${linked || "-"}, modified ${modified ?? "-"}`);
  return { p, problems };
}

const results = [];
const queue = [...pins];
await Promise.all(Array.from({ length: 4 }, async () => { for (let p; (p = queue.shift()); ) results.push(await check(p)); }));

let drift = 0, unreachable = 0;
for (const r of results.sort((a, b) => a.p.label.localeCompare(b.p.label))) {
  if (r.unreachable) { unreachable++; console.log(`UNREACHABLE ${r.p.label}: ${r.unreachable}`); }
  else if (r.problems.length) { drift++; console.log(`DRIFT ${r.p.label}: ${r.problems.join("; ")}`); }
}
console.log(`${pins.length} pins checked: ${pins.length - drift - unreachable} ok, ${drift} drifted, ${unreachable} unreachable`);
process.exit(drift ? 1 : unreachable ? 2 : 0);
