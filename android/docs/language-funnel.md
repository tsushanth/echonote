# ClearVoice Android: per-language funnel (flag `language_funnel`, default off)

Why: to see, per app language and transcription language, how far new users get: first launch, first recording, first
transcription (and in which language and engine), model download started, completed or failed, and whether they come
back on day 1 and day 7. Country and the day-1 and day-7 return come from Google Analytics itself (below); this
change adds the language labels and the download events that Analytics cannot see on its own.

## Switch

Two things must both be true before anything below happens:

1. The build has a flag address: `clearvoice.funnelFlagUrl` in `android/local.properties` (https only, blank by default, never
   committed). With it blank, `LanguageFunnel.init` returns at once: no thread, no coroutine, no network request, nothing stored.
2. The file at that address has a JSON `true` for `language_funnel`. The committed file is `android/app-flags.json` (value
   `false`); once it is on `main` the address is
   `https://raw.githubusercontent.com/tsushanth/echonote/main/android/app-flags.json`. Turning the funnel on or off is a commit
   to that file (GitHub's cache keeps a copy for a few minutes, the app keeps its answer for 12 hours).

Anything else in the file (bad JSON, the string "true", a number, a missing key) means off. A failed fetch keeps the last answer.

With an address and the flag false, the only things that happen are: one small GET of that file at most every 12 hours (no
identifier, no cookies, no redirects, 5 s timeouts) and the answer stored in the app's own `language_funnel_v1` preferences file.
Nothing is logged to Analytics, no user property is set, no `funnel_once` key is written, no download is wrapped in
anything but a plain call. `LanguageFunnelFlagOffTest` pins this event for event against the old tracker.

## Events (only while the flag is on)

All values are one of a short closed list. No free text, no names, no paths, no ids, no audio, no transcript text, no location.

| Event | When | Params |
|---|---|---|
| `first_launch` | once per install, on the first run with the flag on, for installs less than 7 days old | `ui_lang` |
| `first_recording_started` (existing) | first recording | adds `ui_lang`, `lang` |
| `first_recording_completed` (existing) | first saved recording | keeps `duration`, adds `ui_lang`, `lang` |
| `transcription_started` (existing) | user starts transcribing | adds `ui_lang`, `lang` |
| `first_transcription_completed`, `transcription_completed` (existing) | transcript produced | adds `ui_lang`, `lang`, `engine`, `duration` (length of the recording, existing buckets) |
| `transcription_failed` (existing) | transcription error | keeps `error_code`, adds `ui_lang`, `lang` |
| `model_download_started` | a model download actually begins (not when the model is already on the phone). Since 1.15.25 sent with the flag off too, as `engine`, `size`, `free` only (see metrics.md) | adds `lang`, `ui_lang` |
| `model_download_completed` | that download finished and was verified | same |
| `model_download_failed` | it failed for good; a cancelled download is not a failure | same plus `reason` |

Closed values:

- `ui_lang`: the app language, one of the 72 language codes in `res/xml/locales_config.xml` (the language part only, for example `en`, `es`, `id`, `fil`, `he`, `sw`; the full list is `FunnelLabels.UI_LANGUAGES`) or `other`. A test compares the list with the shipped file.
- `lang`: the chosen transcription language, the lower-case enum name of `TranscriptionLanguage` (41 values, for example `indonesian`).
- `engine`: the lower-case enum name of `AsrEngine` (`vosk`, `whisper_small`, `starling`, ...).
- `size`: what the download fetches: `lt_50mb`, `50_150mb`, `150_300mb`, `gt_300mb`.
- `free`: free storage when it began: `lt_500mb`, `500mb_1gb`, `1_2gb`, `2_5gb`, `gt_5gb`, `unknown`.
- `reason`: the lower-case `DownloadErrorCode` (`no_space`, `offline`, `timeout`, `http_status`, `bad_response`, `insecure_url`, `size_mismatch`, `hash_mismatch`, `archive_unreadable`, `archive_entry_size`, `archive_entry_hash`, `archive_entry_missing`, `retries_exhausted`, `storage_error`) or `exception`. The message of the exception is never read.

User properties (set while the flag is on, so that every event, old and new, can be sliced in Analytics):
`ui_lang`, `tr_lang` (the chosen transcription language; updated when the user changes it).

Not sent, as before: audio, transcript text, titles, file names, paths, free-text error messages, location, user ids. Country is
not read by the app at all (no location use, no SIM or network country, no device region): Analytics derives it on Google's side.

## Install source (second flag `install_referrer_read`, default off)

Read once per new install (under 7 days old) from the Google Play Install Referrer API, only when BOTH `language_funnel` and
`install_referrer_read` are true. The text Play returns is reduced on the phone to two closed labels; the text itself, any click
id (`gclid`) and every other value are dropped inside one function call and never stored or sent.

- `src` (`InstallReferrerParser.sourceOf`): `none`, `organic`, `invite`, `share`, `web`, `ads`, `other`. The same seven labels and rules as RiddleVerse
  (#124, `docs/install-referrer.md` there) minus its shared-game rule. A gclid or `utm_medium=cpc` is `ads`.
- `cmp` (`InstallReferrerParser.campaignOf`): `none`, `exp100_c`, `other`. The campaign name is passed on only when it is exactly on
  our own list (`OWN_CAMPAIGNS`); any other campaign name is `other`.
- One event `install_referrer` with `src`, `cmp`, `ui_lang`, and user properties `install_src`, `install_cmp`, which then ride on every later
  event (first recording, first transcription, model downloads, day-1 and day-7 return).
- The fixture `app/src/test/resources/install-referrer-labels.json` has one case per label and per campaign (same format as RiddleVerse's);
  `InstallReferrerTest` reads it.
- Stored on the phone: `referrer_src` and `referrer_cmp` in the `language_funnel_v1` preferences file (labels only).

Permission and dependency: nothing new reaches the merged manifest. `BIND_GET_INSTALL_REFERRER_SERVICE`
(`com.google.android.finsky.permission.BIND_GET_INSTALL_REFERRER_SERVICE`) is already in the shipped app, merged from
`play-services-measurement` (Firebase Analytics), and library `com.android.installreferrer:installreferrer:1.0` is already in the build
through the Meta SDK. This change declares `installreferrer:2.2` explicitly instead of relying on that; the merged debug manifest was
diffed before and after and is byte-identical. (Firebase Analytics already reads the same referrer for its own attribution.)

What to put on the Play link of the experiment: `https://play.google.com/store/apps/details?id=com.kreativekoala.echonote&referrer=utm_source%3Dgoogle%26utm_medium%3Dcpc%26utm_campaign%3Dexp100_c`
gives `ads` and `exp100_c`. Google Ads App campaigns (store-listing ads, no landing link) are NOT known to put our campaign name in the referrer, and
may not put a gclid there either; for those the arm has to be told apart by country (and Analytics' own campaign attribution if the property is linked to Ads). Not verified.

## What Analytics gives without code

`first_open`, `session_start`, `app_open`, `app_update`, and the country, device language, platform and app version of every
event; day-1 and day-7 retention by any of those. Install source (first user source, medium, campaign) is also attributed by
Analytics itself when the property is linked to Google Ads; whether it is linked is not recorded (not verified).

To report on the parameters above they must be registered once in Analytics (Admin, Custom definitions): event-scoped
`ui_lang`, `lang`, `engine`, `size`, `free`, `reason`, `duration` (and `src`, `cmp` once the install-referrer change is in), and
user-scoped `ui_lang`, `tr_lang` (and `install_src`, `install_cmp`). Unregistered parameters are collected but not shown in reports.
Analytics hides rows under a privacy threshold, which matters at about 6 installs a day.

## Rollout order

1. Merge with both flags false. Nothing changes for any build.
2. The owner approves the privacy sentences in `language-funnel-privacy-proposal.md`; they are published on the privacy page and the
   Play Data safety form is checked (no new data type expected).
3. Build the experiment release with `clearvoice.funnelFlagUrl` set. Nothing is measured yet.
4. Register the custom definitions in Analytics.
5. Commit `"language_funnel": true` (and `"install_referrer_read": true` if wanted) in `android/app-flags.json` when the experiment starts, and `false` when it ends. Flip them before the ads start: an install that happens while they are off is not labelled afterwards unless it is still under 7 days old when they go on.

A release built with the address blank can never turn this on. A release built with the address set fetches the flag file
(a new network contact, described in the proposal) whatever the flag says, so step 2 comes before step 3.

## Tests

`LanguageFunnelFlagOffTest` (flag off or no address: same events, same stored keys, nothing asked of the gate, application untouched),
`LanguageFunnelOnTest` (params, order, once-only, cancelled is not failed, nothing but closed tokens), `AppFlagsTest`,
`FunnelLabelsTest` (including the locale list). Each was mutation-checked: a deliberately broken copy of the code fails them.

## Not verified

No device run: debug builds turn Analytics off (`app/src/debug/AndroidManifest.xml`), and no release build was made. What
Analytics shows for these events, whether its service account can be read by our tooling, and whether the property is linked to
Google Ads are not checked.
