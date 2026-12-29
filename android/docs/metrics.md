# ClearVoice Android: activation funnel metrics

Transport: Firebase Analytics (already in the app and initialised in `EchoNoteApplication`). No new SDK, no
new network endpoint. The app is completely free (since 1.9.3), so there are no paywall or purchase events;
this funnel measures activation and sharing, the numbers any later monetisation decision needs.

## Events

Automatic (Firebase, no code): `first_open`, `session_start`, `app_open`, `screen_view`, `app_update`.

Custom, sent from `service/Funnel.kt`:

| Event | When | Params |
|---|---|---|
| `first_recording_started` | first time a recording starts, once per install | none |
| `recording_started` | every recording start | none |
| `first_recording_completed` | first time a recording is saved, once per install | `duration` bucket |
| `recording_completed` | every saved recording | `duration`: `lt_10s`, `10s_1m`, `1_5m`, `5_30m`, `gt_30m` |
| `transcription_started` | user starts transcribing | none |
| `transcription_completed` | transcript produced | none |
| `first_transcription_completed` | first transcript, once per install (the value moment) | none |
| `transcription_failed` | transcription error | `error_code`: `file_missing`, `no_speech`, `no_audio`, `quiet`, `low_memory`, `model_download`, `model_load`, `engine_unavailable`, `needs_bigger_phone`, `exception`, `other` (from 1.15.26 the code is set where the failure happens, not parsed from the localized message) |
| `transcription_engine_offer` | the same recording failed twice with one engine (no audio, no speech or very quiet), so the error card offers the other engine; logged when shown (`tapped`=0) and when tapped (`tapped`=1) | `engine`: `fast`, `accurate`; `tapped` |
| `transcription_repeat_stopped` | Transcribe was tapped on a recording that already failed twice with both engines; the last failure is shown again without a run | none |
| `transcription_auto_started` | a transcription started on its own right after a recording was saved (1.15.22+) | none |
| `transcription_interrupted` | at launch: the previous process was killed while a transcription ran | none |
| `transcription_resumed` | that interrupted transcription was started again (once per recording) | none |
| `first_share` / `share` | audio or transcript sent through the share sheet or export | `what`: `recording` or `transcript` |

### First run (1.15.29)
The empty list is one big Record button that opens the recorder and starts recording at once; the microphone is asked when Record is first tapped (no longer at launch); a bundled sample transcript opens from the empty list. Funnel: `first_open` (GA4 automatic) -> `record_tapped{first_run}` -> `first_mic_permission{granted}` -> `first_recording_started` -> `first_recording_completed`.

| Event | When | Params |
|---|---|---|
| `record_tapped` | a Record button was tapped | `source`: `first_run` (big empty-list button), `list` (round button), `recorder` (record button inside the recorder), `sample` ("Record your own" on the sample) |
| `first_mic_permission` / `mic_permission` | the answer to the microphone question (first one once per install) | `result`: `granted` or `denied` |
| `mic_settings_opened` | "Open Settings" in the microphone dialog (the way back after a denial) | none |
| `first_sample_opened` / `sample_opened` | the bundled sample transcript was opened (never a recording, never counted as one) | none |
| `first_recording_after_sample` | their own first recording started after they had opened the sample | none |

### Live words and "Pick an audio file" (1.15.30, activation push 2026-12-27)
Live words are ON for fresh installs of 1.15.30+ (earlier installs keep their setting). Engine: the Vosk Fast model when it is on the phone, else the phone's ON-DEVICE recognizer (`SpeechRecognizer.createOnDeviceSpeechRecognizer`, Android 13+, installed languages only, fed our own 16 kHz capture through `EXTRA_AUDIO_SOURCE`). The default recognizer, which may send audio to a server, is never used. Nothing leaves the phone; the events below carry closed labels only.

| Event | When | Params |
|---|---|---|
| `live_started` | a live-words session is running | `engine`: `vosk` / `ondevice` |
| `first_live_words_shown` / `live_words_shown` | the first words appeared on screen in this recording (success) | `engine` |
| `live_failed` | live words stopped during a recording; the recording carries on | `engine`, `reason` (closed set, e.g. `recorder_silenced`, `ended`, `pipe`, `audio`, `busy`, `load`, `session`) |
| `live_unavailable` | live words on, but nothing on the phone can give them | `reason`: `old_android`, `no_model_below_13`, `no_model_no_recognizer`, `language_not_installed`, `no_recognizer`, `no_support_answer`, `support_*`; 1.15.31+: `model_not_ready` (the recording ended while the Fast model was still downloading), `model_download_failed` |
| `pick_file_tapped` | "Pick an audio file" on the first-run screen | `source`: `first_run` |
| `pick_file_result` | outcome of that pick (the import also sends `share_decode_ok/fail`) | `source`, `result`: `ok` / `cancel` / `fail` |

1.15.31+: `live_failed` reason `no_words` = the engine heard about 12 s of speech (louder than -42 dBFS) and gave no word (the
session keeps running). The Fast model is downloaded in the background at launch (when the first transcription would fetch it
anyway, or on an unmetered network for live words) and when a recording starts; `model_download_*` events cover those downloads
too. With the usage record on, each of these outcomes is also sent once with the install id (docs/lifecycle-capture.md,
"Outcome steps").

Id-free daily counters (app_lifecycle.prompt_counters, app `clearvoice`): `step.live_shown`, `step.live_failed`, `step.live_unavailable`, `step.pick_file_tapped`, `step.pick_file_ok`, `step.pick_file_fail`.

### Listen, Find, Ask (1.12.0)

All on-device features. Params are whitelisted in `FunnelTracker`; anything outside the list is sent as `other`.

| Event | When | Params |
|---|---|---|
| `listen_started` | the voice actually starts reading | `source`: `summary`, `segment`, `transcript`, `passage` |
| `listen_completed` | the last sentence was read to the end (not stopped) | `source` |
| `find_query` | a search settled (typed: 1 s after the last keystroke, at least 2 characters; voice: when speech was recognised) | `input`: `typed` or `voice`; `results`: `0`, `1`, `2_5`, `6_20`, `gt_20` |
| `find_result_opened` | a Find result was tapped to jump into the recording | `scope`: `all` or `recording` |
| `ask_query` | a question was submitted in Ask mode | `input`; `results` (same buckets) |
| `ask_result_opened` | a passage from Ask was opened in the recording | `scope` |
| `premium_row_viewed` | the "AI answer (Premium)" row was shown (only when Google Play billing is available) | none |
| `premium_sheet_opened` | the "coming soon" sheet behind that row was opened | none |

Never sent for these events: the query or question text, the passages, recording titles or ids, timestamps, the voice
engine name, the language. Voice search audio is processed by the phone's on-device recognizer only and is not stored.

### Share target (audio shared into ClearVoice, mostly WhatsApp voice notes)

Share > ClearVoice (`share/ShareReceiverActivity`, intent filters `SEND` and `SEND_MULTIPLE` for `audio/*` and `application/ogg`). No permission is
requested; the sender grants read access to the shared URI. Params are fixed codes; the raw package name, file name and URI are never sent.

| Event | When | Params |
|---|---|---|
| `share_target_opened` | someone picked ClearVoice in the share sheet | `source`: `whatsapp`, `whatsapp_business`, `telegram`, `other`, `unknown` (URI authority first, caller package second); `files`: count bucket; `first_session`: `1` when the app had never been opened from the launcher before this share |
| `share_decode_ok` | one file was copied and its first samples decoded (platform extractor + decoder, else the WAV / Ogg Opus / AMR fallbacks; this is "decodes", not speech recognition) | `container` (from the file header: `ogg`, `mp4`, `3gp`, `amr_nb`, `amr_wb`, `wav`, `mp3`, `webm`, `flac`, `aac_adts`, `caf`, `empty`, `other`), `codec` (`opus`, `vorbis`, `aac`, `amr_nb`, `amr_wb`, `mp3`, `flac`, `raw`, `g711`, `other`, `none`), `decoder` (`platform`, `platform_alt`, `wav`, `ogg_opus`, `amr`) |
| `share_decode_fail` | one file could not be imported | `reason`: `copy_failed`, `no_space`, `too_long` (over 2 h or 300 MB), `no_audio`, `unreadable`; for files that copied: `container`, `codec` (as above) and `stage` (`extractor`, `no_track`, `no_decoder`, `configure`, `decode`, `no_output`, `fallback_header`, `limit`). The same labels plus the sender's MIME class go to the failure reporter as flow `share.import` |
| `share_retry` | the person tapped Try again | none |
| `share_completed` | every file is in the list and the person is handed to the app | `files`, `failed` (count buckets), `retried`, `first_session` (`1` for installs that arrived through a share) |
| `share_transcript_completed` | a transcript of shared-in audio finished | `first_session` |
| `share_transcript_failed` | transcribing shared-in audio failed | `error_code` (same fixed codes as `transcription_failed`), `first_session` |

User property `via_share` = `1` is set once, on installs whose first contact with the app was a share (the app had not been opened from the
launcher). Use it to split `first_transcription_completed` and the retention reports by "came in through a share". Both `first_session`
and `via_share` are local flags, not identifiers.

Reading the effect: Firebase events `share_target_opened` per week (stop rule in the plan: under 10 in 4 weeks); share-to-transcript completion =
`share_transcript_completed` / `share_completed`; decode failure rate = `share_decode_fail` / (`share_decode_ok` + `share_decode_fail`); new installs
that arrived by share = users with `via_share` = 1 and `first_open`.

Shared-in audio is stored as `Shared_<time>_<n>.<ext>` and is never uploaded by the voice-data contribution (it is someone else's voice).

Funnel in the Firebase console: `first_open` -> `first_recording_started` -> `first_recording_completed` ->
`first_transcription_completed` -> `first_share`.

Not collected: audio, transcript text, titles, file names or paths, free-text error messages (messages are mapped
to the fixed codes above), locations, user ids. "First" events use a local flag, not an identifier.

## Language funnel (flag, default off)

A second layer of closed labels on the events above (app language, transcription language, engine) and new
`first_launch` and `model_download_*` events, all behind a remote flag that is off. Everything about it, including the
exact parameters, the flag and the rollout order, is in `language-funnel.md`. While the flag is off the events above
are exactly what this file lists.

## Failure reports

Separate from the funnel. `diagnostics/FailureReporter` posts crashes and handled failures to the developer's
failure-report endpoint, so that a broken transcription or model download gets noticed.

It is **inactive** (no crash handler, no storage, no network) unless the build has `clearvoice.reporterKey` in
`local.properties` (blank by default, never committed), and always in debug builds, under test runners and in test labs.
There is no in-app switch: the app has no diagnostics or analytics opt-out, and the voice-contribution consent is about
something else.

Sent: app version, Android version and SDK level, device manufacturer and model, free storage in MB, a flow name, a
reason code, the exception class, code locations, engine and model names, numeric error codes. The server sees the
request's IP address, as any server does. Never sent: audio, transcripts, search text, titles, file names, paths,
location, user or install identifiers. Exception messages are not forwarded, apart from a fixed list of technical messages
and POSIX error codes (`FailureSanitizer`).

| Flow | Reported when |
|---|---|
| `uncaught` | the app crashed (kind `crash`) |
| `transcription.run` | no transcript: file missing, no audio, decoding failed, empty result, out of memory, exception |
| `transcription.speakers` | speaker labelling failed |
| `transcription.uncertain_words` | marking uncertain words failed |
| `transcription.live` | the live transcript stopped because of an error |
| `model.download` | a model download or unpacking failed |
| `model.verify` | a downloaded model had the wrong size or checksum |
| `model.load` | a model on the phone could not be loaded |
| `recording.start` | recording did not start although the microphone permission was granted |
| `recording.write` | the system recorder raised an error |
| `recording.pause` | pause or resume failed |
| `recording.stop` | stop failed after at least a second of recording, or the file is empty |
| `billing.entitlement` | the legacy subscription check failed |
| `share.import` | a shared file could not be imported |
| `share.export` | sharing a recording's audio or exporting a transcript failed (storage error, exception) |
| `playback.summary` | making a summary failed |
| `playback.trim` | trimming failed |

Not reported: cancellations, offline and dropped-connection errors, languages that need a bigger phone, cancelled
purchases, phones without Play billing. Limits per install: the same failure once an hour, 3 per flow per hour, 10 a
minute, 30 a day (crashes are exempt from the daily limit).

Before a build with a key is released, the privacy policy and the Play Data safety form must cover these reports (crash
logs and diagnostics).

## Play Data safety

No new data types from the funnel events: the events fall under "App activity > App interactions" and diagnostics that Firebase
Analytics already collects, and which must already be declared because the SDK ships in 1.11.1. The app also
contains the Meta (Facebook) and TikTok Business SDKs and declares `AD_ID`; the owner should confirm the Data
safety form discloses advertising-ID collection and sharing for them, since the app shows no ads and runs no ad
campaigns. Removing those SDKs would shrink the disclosure; that is a separate decision.

## Reading the data

Firebase console > Analytics > Events / Funnels (events appear after about a day; DebugView is immediate on a
device with `adb shell setprop debug.firebase.analytics.app <package>`).

## Play review ask (since 1.15.7)

Sent from the RatingKit listener through `Funnel.rating`: `rating_moment` (source, moments), `rating_eligible`,
`rating_blocked` (reason), `rating_ask` (attempt), `rating_request_failed`, `rating_flow` (elapsed_ms, likely_shown).
Google never says whether the sheet was shown; `likely_shown` only means the call took at least a second. Experiment from
2026-12-03: no day gate (first transcript on install day can be asked about); read after four weeks against Play ratings.

## Organisation, editing and model downloads (since 1.15.25)

Sent from `service/Funnel.kt`, closed labels only (never folder names, titles or transcript text):

| Event | When | Params |
| --- | --- | --- |
| `folder_created` | a folder was created | `folders`: folders before it, as a count bucket |
| `favorite_toggled` | a recording's star was flipped | `on` (`1`/`0`), `source` (`list`, `folder`, `favorites`) |
| `editor_opened` | the transcript editor dialog opened | `kind` (`paragraph`, `plain`) |
| `recycle_restore` | a recording was restored from the recycle bin | none |
| `model_download_started` / `_completed` / `_failed` | a speech model download | `engine`, `size`, `free`, and `reason` on failure; `lang` and `ui_lang` only while the language-funnel flag is on |

Why `model_download_*` never reached Analytics before 1.15.25: they were sent only while the `language_funnel` gate was on, and
it never was (`app-flags.json` has `"language_funnel": false`, and release builds carry no `clearvoice.funnelFlagUrl`, so the
app never fetches the flag file at all). The download events now go without the gate; only the language labels stay behind it.

The old trim/cut `EditorScreen` is not reachable from any screen, so it sends nothing.
