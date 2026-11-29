# On-device model downloads

How ClearVoice fetches, verifies and installs speech models, what changed in the download hardening, and the hash table.
Code: `app/src/main/kotlin/com/kreativekoala/echonote/modeldl/` (the engine, no Android types, written to be lifted into a shared
library) and `.../service/ModelDownloader.kt` (the app glue).

## Behaviour before this change (base `d6ac2e8`, same as the shipped 1.15.2 (51) for this code)

| Topic | What it did |
|---|---|
| URLs | One URL per file, no mirror. Vosk: `https://alphacephei.com/vosk/models/<zip>` (`data/model/Recording.kt`). Sherpa Whisper small, SenseVoice, pyannote: Hugging Face `csukuangfj/...` (`SherpaModels`, `ModelDownloader.kt:27-106`). NeMo, Starling, Zipformer, Dolphin, Omnilingual: GitHub release `k2-fsa/sherpa-onnx` tag `asr-models`; TitaNet: tag `speaker-recongition-models` (`SherpaModelPins.kt`). |
| Saving | Sherpa: `filesDir/<engine dir>/<file>`; archive models: `download.tar.bz2` in the engine dir, only the pinned member files are kept (`ModelDownloader.kt:172-226`). Vosk: zip in `cacheDir`, unzipped into `filesDir/vosk-model-<lc>` (`TranscriptionService.kt:173-280`). |
| Resume / Range | None. Every attempt opened a fresh GET and required HTTP 200 (`ModelDownloader.kt:229-238`, Vosk `TranscriptionService.kt:186-197`). |
| Retries | None. The user tapped again. |
| Partial files | `<name>.part`, renamed after the size and SHA-256 check; deleted on a hash failure; left on an I/O error and truncated by the next attempt (no `finally`, `ModelDownloader.kt:253-255`). Vosk zip: no `.part` at all. |
| Free space | Not checked (`StatFs` only fed a Settings display and the failure report). |
| Hash checks | Sherpa: size + SHA-256 per file and per archive member. Vosk: the first ten languages unpinned (size display-only); the later eleven pinned. After install, readiness was size only (sherpa) or "folder not empty" (Vosk). |
| Archives | tar.bz2 members written straight into the model folder; a failure on the second file left the first behind. The Vosk unzip had no zip-slip guard and wrote straight into the final folder, so a killed unzip left a non-empty, half-written model folder that was treated as installed (it was re-downloaded only if loading it then threw). |
| Errors | `ModelHttpException(status)`, `ModelIntegrityException(reason)`, anything else as a generic exception; reported as `model.download` / `model.verify`. User text: `err_accurate_download` ("Could not download the accurate speech model. Check your internet connection and try again. (detail)") or `err_model_load` for Vosk. |
| Progress UI | `TranscriptionService.progress` and `statusMessage` StateFlows, shown by the player/editor screens (`PlayerViewModel.kt:80-81`). The download runs inside `transcribe()` in `viewModelScope` as blocking code that never checked for cancellation, so it kept running after the screen went away; a killed process or a dropped connection lost everything downloaded so far. |

### Foreground / WorkManager

Kept as is: the download still runs inside `transcribe()` in the caller's coroutine, as blocking code in the caller's coroutine and, as before, does not stop when the screen goes away (the old code never checked for cancellation). What was lost before was an interrupted download (process killed, connection dropped), which restarted from zero; now the `.part` is kept and the next tap continues. Moving the download to
WorkManager with a data-sync foreground service is the right follow-up but needs a notification, a manifest service type and
on-device testing, so it is not part of this change.

## Behaviour now

- Resume with `Range: bytes=N-` and `If-Range` (strong ETag, else Last-Modified). A `.part.meta` file next to the `.part` records URL, size and validator. **Hugging Face and GitHub ignore `If-Range`** (probed 2026-11-28: a wrong If-Range still gets 206), so the engine also compares the 206 response's own ETag/Last-Modified with the stored one and restarts from byte 0 when both exist and differ. Where a host sends no validator, only the pinned hash catches a spliced file, after the download.
- `206`: Content-Range must start at N and (if numeric) report the expected total, and the validator must not have changed, else the part is dropped and restarted. `200`: the server ignored Range or the object changed; restart from byte 0. `416`: what we hold is not a prefix; restart. A complete `.part` (killed after the last byte, before the rename) skips the network and goes to verification.
- Dropped connections, timeouts, `408`, `429` (honours `Retry-After`, capped at 30 s) and `5xx` retry with equal-jitter exponential backoff (1 s base, 30 s cap). An attempt that made progress does not count against the limit (5 no-progress attempts per URL, 40 in all). A body that ends before the expected size without an error is treated as a dropped connection. Other `4xx`, a wrong `Content-Length`, a wrong size or a wrong hash are permanent for that URL.
- Network changes: every retry opens a new connection and resumes, so Wi-Fi to mobile data and back is just a retry. After a failed attempt the engine asks `ConnectivityProbe` whether there is any default network and, if the system plainly says no (airplane mode, mid-handoff), waits in one-second steps without spending retry attempts. It fails open: a missing service, an exception, a VPN or a captive portal all count as online, and the wait has one budget of 2 minutes per URL, after which the download simply carries on, so a wrong answer can never block it. `ACCESS_NETWORK_STATE` is declared in the app manifest (it was already in the merged manifest through play-services-measurement); it is a normal install-time permission and changes no Play Data safety answer.
- Free space is checked before the first byte: bytes still to download (a `.part` counts as already held) plus, for archives, the extracted files, times 1.10 plus 32 MiB. All files of a multi-file model are checked together up front. A zip's exact unpacked size is checked again once the zip is on disk. A free-space value of 0 (unknown) skips the check. Failure code `NO_SPACE`, message "Not enough free storage (about N MB needed)".
- The final file is size- and SHA-256-checked, fsynced, and moved into place atomically (`ATOMIC_MOVE`). A file that fails is deleted and reported, never kept. A resumed part that fails its hash is retried once from byte 0 before it counts as bad.
- Archives unpack to a staging folder and move into place only if every member passes (tar.bz2), or into `<dir>.extracting` and rename onto `<dir>` (zip, with zip-slip guard and an unpacked-size cap). A failed unpack leaves nothing behind; the archive is always deleted afterwards.
- Cancellation is explicit only: `TranscriptionService.cancelDownload()` (not wired to any UI yet) stops the download with a `CancellationException`, keeps the `.part`, and is not reported. Leaving the screen does **not** cancel: the old downloader ignored cancellation and ran to completion in that case, and so does this one. The flag is cleared when the next transcription starts. Disk-full also keeps the part. Parts untouched for 7 days are deleted at the next download in that folder.
- Mirrors: `DownloadFile.urls` is an ordered list; the next URL is tried after a permanent failure or exhausted retries (a part continues on another host only when its hash is pinned). ClearVoice passes one URL per file today.
- Failure reports keep the existing flows (`model.download`, `model.verify`) and context keys. New fixed `reason` values: `no_space`, `offline`, `download_timeout`, `bad_response`, `retries_exhausted`, `archive_unreadable`, `storage_error` (plus the old `http_status`, `size_short`, `size_long`, `checksum_mismatch`, `entry_size`, `missing_entry`). Exception messages are fixed strings (no URL, path or file name) and are on the sanitizer allow-list. Cancellation and connectivity failures are dropped by the reporter as before. Note: HTTP failures now report the exception class `ModelDownloadException` instead of `ModelHttpException`.

## Existing installs (policy)

Models already on a phone are **never re-downloaded or deleted because of this change**. `isReady` still means "every file present at its pinned size". Once per model, in the background at low priority, the files are hashed and the result recorded in `filesDir/model-integrity.properties` (`ModelIntegrityAudit`); a mismatch is reported once as `model.verify` / `checksum_mismatch` and nothing else happens. Reason: a model of the right size loads far more often than not, and deleting it sends the user into a 100-400 MB re-download. After a few weeks of reports the numbers can justify a repair step. Vosk folders have no per-file hashes to compare, so existing Vosk installs are not audited (only new downloads are verified, at zip level).

## Hash table (all models ClearVoice downloads today)

Checked 2026-11-28. "Verified" = the pin equals a hash published by the host or reproduced by streaming the file now and
comparing with the host's own digest. Nothing was stored on disk; archives were hashed in a pipe.

| Model | Source of the check | Status |
|---|---|---|
| Whisper small int8: encoder, decoder | Hugging Face tree API, LFS `oid` (sha256) = pin | verified |
| Whisper small `tokens.txt` | HF git blob SHA-1 matches the downloaded file; sha256 recomputed = pin | verified |
| SenseVoice int8: `model.int8.onnx` | HF LFS `oid` = pin | verified |
| SenseVoice `tokens.txt` | HF git blob SHA-1 matches; sha256 recomputed = pin | verified |
| pyannote segmentation 3.0 `model.onnx` | HF LFS `oid` = pin | verified |
| NeMo FastConformer en/de/es/fr (archive) | GitHub release asset `digest` = pin | verified (archive); members pinned from the 2026-11-07 hashing run |
| NeMo FastConformer 10-lang (archive) | GitHub asset digest = pin | verified (archive); members as above |
| Streaming Zipformer BN (archive) | GitHub asset digest = pin | verified (archive); members as above |
| Omnilingual 300M (archive) | GitHub asset digest = pin | verified (archive); members as above |
| Starling streaming Zipformer (archive) | GitHub asset digest; **upstream re-uploaded the archive on 2026-11-23** (size 258,999,581 to 259,067,783). The four member files were re-hashed from the new archive and are byte-identical to the old pins, so only the archive pin changed. | verified (archive and members) |
| Zipformer RU, Zipformer VI, Dolphin base (archives) | GitHub gives no digest for these 2025 assets. Archive and every member were re-hashed by streaming today and equal the pins from 2026-11-07; size equals the GitHub asset size. | reproduced (same bytes as 11-07), no upstream digest |
| TitaNet-small `nemo_en_titanet_small.onnx` | No GitHub digest (asset from 2024-10). Re-hashed by streaming today = pin; size equals the asset size. | reproduced, no upstream digest |
| Vosk small, first ten languages (en-us, es, fr, de, pt, cn, it, hi, ja, ko) | **Pinned today.** Zips hashed by streaming; each MD5 equals the MD5 in Alpha Cephei's published `models/model-list.json` and each size equals the app's size. | verified against the publisher's MD5 |
| Vosk small, the other eleven (ru, tr, pl, nl, uk, fa, sv, ca, kz, uz, ka) | Pinned 2026-11-07 by the project's tooling; today only sizes were compared with `model-list.json` (all equal). Not re-hashed. | sizes verified, hash from own download |

No model is left unpinned, so the engine's trust-on-first-download path (size check plus a locally recorded `<name>.sha256`
marked `unverified`) is not used by any current model; it exists, and is tested, for models added without a known hash.

Risk of pinning: if a host silently replaces a file under the same name (as happened to the Starling archive), new installs of
that model fail the integrity check until the pin is updated. That is the intended trade (a native parser never sees unknown
bytes) and is now visible in failure reports as `model.verify`.

## Pin drift monitor

`node tools/check-model-pins.mjs [--verbose]` (Node 18+, network, HEAD requests only, nothing downloaded) compares all 36 pins
(8 archives, 7 single files, 21 Vosk zips; read from `tools/asr-bench/pins/*.json`, the same files `SherpaModelPins.kt` is generated
from) with what the hosts serve: size, the Hugging Face LFS sha256 (`x-linked-etag`) where published, and `Last-Modified` later than the day the
pin was taken. Exit 0 = nothing drifted, 1 = at least one pin no longer matches (new installs of that model would fail the integrity
check until the pin is updated), 2 = a host could not be reached. Run on 2026-11-28 it reports 36 ok; with the old Starling size in the
pin file it reports `DRIFT ... size 259067783 but pinned 258999581`. It is not scheduled anywhere; where to run it (a cron, a CI job, by
hand before each release) is the owner's decision. To refresh a pin: `tools/asr-bench/lang_pins.py NAME` (archives) or
`lang_vosk_pins.py` (Vosk), then `lang_pins_kt.py`, edit `Recording.kt` for a Vosk change, and `SherpaPinsDriftTest` confirms the Kotlin agrees.
