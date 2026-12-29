# ClearVoice Android: anonymous usage information with a notice (switch `lifecycle_capture`, ON since 2026-12-14)

Why: Android never tells an app it is being uninstalled and gives it no chance to show a screen or send a request at that
moment, so an uninstall cannot be captured directly. What works: (1) a daily heartbeat whose absence suggests "probably gone",
tied to the last screen and last error, and (2) one short question asked while the person is still in the app, at a real
problem or after a long absence. Silent leavers are structurally unreachable; treat "probably gone" counts as an upper bound.

Code: `lifecycle/` (pure logic and Android glue), `ui/lifecycle/LifecycleDialogs.kt` (consent dialog, question dialog, Settings
row, screen tracker). Strings: `res/values*/strings_lifecycle.xml` (21 strings; the 74 translations are machine-written and
need a native read before the switch is turned on).

## Status: switched on 2026-12-14 (owner's decision)

| Step | State on 2026-12-14 | Evidence |
|---|---|---|
| Server | live | Edge Function `lifecycle` v4; `clearvoice` registered and enabled 2026-12-12. The key compiled into the 1.15.13 (62) bundle has the registered hash. A synthetic check-in with that key stored a row (200), a wrong key got 403, delete removed it (200) and the same id was then refused (410). Test rows removed |
| Privacy page | live since 2026-12-12 | kreative-koala-legal PRs #34 and #41; https://kreativekoala.llc/privacy section 15, byte-identical to that repo's main; https://kreativekoala.llc/delete-account covers the install-id path |
| Play Data safety | published | The only answer that had to be added was App activity > Other actions (collected, not shared, optional; App functionality, Analytics). It shows on the public Play data safety page, read 2026-12-14. The other types were already declared |
| Who it reaches | only 1.15.13 (62) and later | Production was 1.15.11 (60) on 2026-12-14, which has no check-in code. Rows start when 62 is staged to production by the release queue |

Not done: a run of the check-in on a phone, a native read of the translated notice, and a schedule for `app_lifecycle_purge()` (nothing
calls it; the 400-day and 540-day deletions promised on the privacy page first matter in January 2028).

Rollback: set `lifecycle_capture` to `false` in `android/app-flags.json` on main. Phones pick it up within about 12 hours of use.

## Switch (all must hold, `LifecycleGate`)

1. The build has an address and a key: `clearvoice.lifecycleUrl` and `clearvoice.lifecycleKey` in `android/local.properties`
   (https only; blank by default; never committed). With either blank, `LifecycleReporter.init` returns at once: no thread, no
   WorkManager call, no stored value, no request. The URL is
   `https://shufmkocfnjnlwshqrue.supabase.co/functions/v1/lifecycle`; the key is the per-app key registered server-side
   (done 2026-12-12).
2. The switch is on: the file `android/app-flags.json` has `"lifecycle_capture": true` (committed value `true` since 2026-12-14), else the build
   was made with `-PlifecycleDefault=true` (test builds only). The flag is fetched by the existing language-funnel fetch
   (`LanguageFunnel`, `clearvoice.funnelFlagUrl`, at most every 12 hours, nothing identifying sent), which now also keeps the
   `lifecycle_capture` value: no second request exists. A remote `false` also turns a `-PlifecycleDefault=true` build off.
3. Not a debug build (unless built with `-PlifecycleDefault=true`), not a monkey run or test lab (same check as the failure
   reporter, so Play's pre-launch report never registers a fake install or answers a question).
4. Consent is effective (`ConsentPolicy`, owner decision 2026-12-11: notice only, not a blocking dialog):
   - **Outside the EEA, UK and Switzerland:** once the flag is on, the first launch shows a small, dismissible, non-blocking card
     (what is sent, why, how to turn it off in Settings; one OK button). Showing it starts the daily record. The Settings switch
     (visible only while the flag is on) reads ON; turning it off stops all sends and deletes the on-phone record, and it is not asked again.
   - **Inside them, or when the country cannot be told:** nothing is sent until the person taps Allow on the same card (Allow / Not
     now, equally weighted, shown until answered). "Not now" is the same as switching off. The Settings switch reads OFF there.
   - Region test (`RegionGate`, all on the phone, none of it sent): the phone's region setting, the SIM country and the network
     country. Any one in the list (EU 27, IS, LI, NO, GB, CH, EU outermost regions, Gibraltar, Jersey, Guernsey, Isle of Man) means
     restricted; no usable signal at all fails closed to restricted. Known gap: a phone or Wi-Fi tablet with no SIM whose region setting
     is outside the list but which is physically in the EEA is treated as outside. The voice-data contribution consent is NOT reused.
   - `LifecycleConsent.VERSION` makes older answers count as unanswered if the wording changes.

While any condition fails nothing is sent, scheduled or stored. Unit tests pin the parts that can run on the JVM: the gate (blank address or key, http, debug, test lab, remote false, consent policy for both regions), the sender (an unconfigured sender never calls the network) and that the committed flag is a real boolean. The Android glue (`LifecycleReporter`) is not unit tested.

## What is sent

Heartbeat, at most once per UTC day (WorkManager, network required, battery not low, 24 h period with 6 h flex; one nudge at a
cold start if the day's heartbeat is due; back-off 6/12/24 h; silent on failure) to `POST {base}/v1/heartbeat`, header
`X-Report-Key`. Exactly these fields (`HeartbeatPayload.KEYS`, pinned by a test):

| field | value |
|---|---|
| `app`, `basis` | `clearvoice`, `opt_in_v1` |
| `iid` | random UUID made on the phone, stored in `noBackupFilesDir` (a restore to a new phone makes a new id) |
| `ver`, `vc`, `os`, `model` | app version name and code, Android SDK level, `Build.MODEL` |
| `country`, `lang` | the phone's locale region and language (not location) |
| `installed_day` | `PackageInfo.firstInstallTime`, day precision |
| `sessions` | cold starts counted on the phone since the record started |
| `last_screen` | one of `recordings folders favorites settings recording playback` |
| `last_error` | one of `crash tx_run tx_speakers tx_uncertain tx_live model_dl model_verify model_load rec_start rec_write rec_pause rec_stop billing share_import share_export play_summary play_trim rec_recovered` |

Question (one question with 4 answer choices and an optional note of at most 500 characters), `POST {base}/v1/signal`: the answer
(`form`, `trigger`, `sig_id` = the same install id, chosen chip, note, app version, SDK level, language, context screen/error)
and aggregate counters (`shown`, `answered`, `dismissed`) that carry no id and no text. Queued in WorkManager (network required,
3 attempts, then dropped); the gate is checked again at send time, so withdrawing consent also stops queued answers.

Outcome steps (1.15.31+, owner 2026-12-29 "add an install/session id to those counters"), `POST {base}/v1/task`: exactly
`app`, `iid` (the same install id), `ev` = `step`, `step` (a fixed code of at most 24 characters), `ver` (`InstallSteps.KEYS`,
pinned by a test), stored in app_lifecycle.ui_steps and removed by Delete my usage data like everything else for the id. Codes:
`lst_<engine>` live session started, `ls_<engine>` live words shown, `lf_<reason>` live words stopped, `lu_<reason>` live words
unavailable, `lnw_<engine>` engine heard speech but gave no words, `mds_<engine>` / `mdd_<engine>` / `mdf_<code>` a model
download started / finished / failed, `pr_<trigger>` a question was shown. Engines, reasons and codes come from the closed
label sets in docs/metrics.md. Same queue and consent check as the question answers. The question counters (`shown`,
`answered`, `dismissed`) stay id-free; store robots and non-Play installs now send them with the trigger tagged `.robot`.

Never sent: audio, transcripts, titles, file names, paths, location, advertising id, Android id, account data, exception text.

## When a question can appear (`RiskPromptPolicy`)

Only at: transcription produced no text (`transcription.run`), a model download or its check failed (`model.download`,
`model.verify`), the recording could not be finished or written (`recording.stop`, `recording.write`), a recording was recovered
after an interruption (`RecordingRecovery` found one), and the first open after 14 or more days away. Only on the list screens
(never over the recorder or the player). At most one per app session and per 7 days, 4 in a lifetime, each moment twice (welcome-back
once), 30 days of quiet after "Not now", 60 after an answer, never again after "Do not ask again". A failure question that waited
more than 30 minutes for a screen is dropped. Cancelled, offline and out-of-space downloads are not reported by the failure reporter, so
they do not ask.

## Server (not touched by this change)

`lifecycle` Edge Function and `app_lifecycle` schema in the ScribeAI Supabase project (design:
`~/Documents/reports/uninstall-capture-1211/design.md`). The server rejects any `app` that is not registered; `clearvoice`
was registered with its key on 2026-12-12.

## Play Data safety (the mapping behind the published form, see Status)

Play's "optional"
means the person can choose whether the data is collected; here that is the Settings switch (on by default outside the EEA, UK and
Switzerland, and Allow-first inside them). Confirm in Play Console that this default-on arrangement can be declared as optional.

| Data | Play type (best match) | Collected | Shared | Optional (user can turn off) | Purposes |
|---|---|---|---|---|---|
| Random install ID (daily and with answers) | Device or other IDs | Yes | No (Supabase is our processor) | Yes (switch in Settings) | Analytics, App functionality |
| Last screen, number of opens | App activity: App interactions | Yes | No | Yes | Analytics |
| Last error code | App info and performance: Diagnostics | Yes | No | Yes | Analytics, App functionality |
| App version, phone model, Android version, country and language from settings, install day | App info and performance: Diagnostics | Yes | No | Yes | Analytics |
| Chosen answer | App activity: Other actions | Yes, only if answered | No | Yes | App functionality, Analytics |
| Optional typed note | App activity: Other user-generated content | Yes, only if typed | No | Yes | App functionality |

Country is the phone's region setting, not Location. The SIM and network country codes are read only on the phone for the region test and are not sent. Encrypted in transit: Yes (https only). Deletion request: Yes, in the app
(Settings > Delete my usage data) and by email with the install id; records also expire 400 days after the last record, answers after 540 days. Not used for advertising, not sold. Existing declarations for Firebase, Meta, TikTok and crash reports are unchanged.

## The list used before switching on (kept for the record; see Status for what is done)

1. Approve the notice wording (English text in `values/strings_lifecycle.xml`: `lifecycle_notice_*`) and get a native read of the 74 translations.
2. Confirm the region list and the fail-closed rule, and the known gap for phones without a SIM.
3. Register `clearvoice` + key in the Supabase project; put `clearvoice.lifecycleUrl`/`lifecycleKey` and `clearvoice.funnelFlagUrl`
   in local.properties for the release build; ship; then set `lifecycle_capture` to true in `app-flags.json`.
4. Publish the privacy text and update the Data safety form first (deletion: Yes, in the app). The delete-my-data path is built (see below); it is not yet phone-tested.
5. Confirm `app_lifecycle_purge()` is scheduled (retention claims 400/540 days depend on it).

## Delete my usage data and reboots (owner decisions 2026-12-11)

Settings, under the usage-information switch, only while the record is being kept: shows the install id (selectable, to copy or email
us), asks to confirm, then `POST {base}/v1/delete {"app","iid"}` with `X-Report-Key` (on the lifecycle thread). The server deletes the
install row and every answer for that id, answers 200 (also on a repeat, so it is idempotent) and refuses the id afterwards (HTTP 410
`{"ok":false,"deleted":true}` on the heartbeat and on answers). Only when the server confirms does the app switch capture off (the same
path as "Not now": the Settings switch turns off, the local id, counters and queued answers are wiped). A failure changes nothing and
can be retried. A 410 on the heartbeat or an answer does the same, so an id deleted by email also stops sending. Switching on again
later creates a new random id with no link to the old one. Not covered: aggregate counts that carry no install id. Owner-only path by
id: `sql/admin_delete_by_install_id.sql` in the report folder. Strings `lifecycle_delete_*` in `strings_lifecycle.xml`, English and
all shipped locales (machine-translated, no native read).

`RECEIVE_BOOT_COMPLETED` is ALLOWED: declared explicitly in the manifest (a normal permission, no prompt), so the daily check-in is
rescheduled after a reboot. `FOREGROUND_SERVICE` was already declared for recording. `DataDeletionTest` pins the boot permission.
