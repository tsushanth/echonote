# Proposed privacy wording for the language funnel (NOT published, NOT submitted)

Nothing in this file is live. The privacy page is `https://kreativekoala.llc/privacy`, section 15, paragraph "Usage analytics and
ad measurement"; its source is not in this repository. Every item below is blocked on the owner's OK. No Play Data safety form was
changed.

## What the live text promises today (read 2026-11-30)

- "The app includes Google Firebase Analytics, the Meta (Facebook) SDK and the TikTok Business SDK, and starts all three each time the app opens."
- "The app's own code sends Firebase Analytics events such as a recording started or a transcription completed, with coarse buckets like a duration range; these events do not include your audio, transcripts, search or question text."
- "There is no in-app switch to turn this measurement off."
- The Play Data safety form (resubmitted 2026-11-25, see `android/DEPLOYED.md`) declares crash logs; the funnel events fall under
  "App activity > App interactions" (see `metrics.md`).

So an analytics channel exists, with no consent switch, and the app's own events are already described as closed and coarse. The
language labels, engine name, size range and fixed failure reason of this change are of the same kind (closed lists, no content).
They are a small extension of what is described, not a contradiction, but the sentence names only "coarse buckets like a duration
range", so it should be updated before the flag is turned on. The page says nothing about reading the install source or about
fetching a settings file, so those two need their own sentences before a build that does either reaches users.

## Proposed sentences

1. Events (blocked on owner OK; needed before `language_funnel` is turned on). Replace the second sentence of the paragraph with:

   "The app's own code sends Firebase Analytics events such as a recording started or a transcription completed, with coarse
   buckets like a duration range and a few short fixed labels: the language of the app, the language you chose for transcription,
   the name of the speech engine used, a size range and a free-space range when a speech model is downloaded, and a fixed reason
   code when that download fails. These events do not include your audio, transcripts, search or question text."

2. Settings file (blocked on owner OK; needed before any release built with `clearvoice.funnelFlagUrl`, even while the flag is off):

   "To know whether these measurements are switched on, the app may download a small public settings file from GitHub
   (raw.githubusercontent.com). The request carries nothing from your phone; as with any web request, GitHub receives your IP address."

3. Install source (belongs to the install-referrer change; blocked on owner OK; needed before `install_referrer_read` is turned on):

   "When you install the app from Google Play, it reads once, from Google Play, how the install started (for example a search in
   Google Play, or an ad) and keeps only a coarse label such as organic, ads or other and, for a short list of our own campaigns,
   the campaign name. The full text Google Play provides is not stored or sent by our code. The label is attached to the same
   Firebase Analytics events."

## Play Data safety

No new data type is expected: language, engine and size labels and an install-source label are "App activity > App interactions"
(or the existing diagnostics) and are already collected through Firebase Analytics, which is declared. Whether the form needs the
install-source label named separately is for the owner to confirm in the Console; nothing is edited here.

## Not changed

No location permission is added or used. The app does not read the SIM country, network country or device region. Country, where
needed, comes from Analytics on Google's side.
