# ClearVoice Android: owner decisions, 2026-12-14

The bar below was written down on 2026-12-14, before anybody read the numbers: no account used by our tools could read this app's
Firebase Analytics on that day. Do not change the bar after reading the data.

## Decisions

1. **Old subscriptions stay exactly as they are.** The weekly, monthly and yearly plans are not edited, closed to new buyers or deleted.
2. **Paid AI answers are built only if the "coming soon" row passes the bar.** Below it, the app stays free and this idea stops.
3. **If it is built, the price is low:** $3.99 a month, $34.99 a year, a cap of about 100 answers a month per subscriber, and 2 to 3 free
   answers. Everything that runs on the phone stays free.

## The bar (both parts must pass)

Over one 4-week window:

- **Share:** at least 5% of the people who search open the "coming soon" sheet.
- **Volume:** at least 20 openings in total.

| Number | Firebase Analytics events (`service/Funnel.kt`) |
|---|---|
| People who search | distinct users with `find_query` or `ask_query` (count each person once, not the sum of the two) |
| People who open the sheet | distinct users with `premium_sheet_opened` |
| Openings | event count of `premium_sheet_opened` |

Window: 2026-12-15 to 2027-01-11, read from 2027-01-14 so late events are in. The owner set the bar and "4 weeks"; these exact dates were
chosen when this file was written. Filter to the Android app, because the Analytics property also has another app stream.

## What the events do and do not show (checked in the code, 2026-12-14)

- `find_query` is sent when a search settles (typed: at least 2 characters and a 1 second pause; voice: when speech was recognised).
  `ask_query` is sent when a question is submitted. Neither carries the text.
- `premium_sheet_opened` is sent on every tap on the row, so one person can add several openings.
- **The row is only in Ask mode**, under the passages, once there is a transcript to search and only when Google Play billing is available.
  People who only use Find never see it, so the 5% is a stricter test than it looks. The bar stays as set. Also report
  `premium_sheet_opened` users divided by `premium_row_viewed` users, so a miss can be told apart from a row nobody saw; that ratio does not
  decide anything.
- `premium_row_viewed` is sent at most once per fresh opening of the search screen, when the row is drawn.
- Our own test phones running release builds are counted. With a bar of 20 openings, a few test taps matter: do not tap the row on them
  during the window.
