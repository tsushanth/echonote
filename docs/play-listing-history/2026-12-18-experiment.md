# Store listing experiment, 2026-12-18


| Field | Value |
|---|---|
| Experiment name | `ClearVoice SD test: WhatsApp voice notes 2026-12` |
| Package | `com.kreativekoala.echonote` |
| Current (arm A) | "Voice recorder with on-device speech to text. For dyslexia, ADHD, hands-free." |
| Variant 1 (arm B) | "Share a WhatsApp voice note to ClearVoice and get the text, all on your phone." (78 chars) |
| Evidence for the claims | tsushanth/echonote #47 (share a WhatsApp voice note or any audio to ClearVoice, transcribed on the phone; Play 1.15.6 (55), 100% 2026-12-07); on-device transcription is the current listing's claim |
| Settings | Experiment type "Localized" (the only type that tests text), en-US only; 1 variant (current listing vs variant 1); experiment audience 50%, the most Console allows, which Console splits into the two arms; target metric "Unique user install clicks" (Console no longer offers "First-time installers": the only two choices are unique user install clicks and unique user open clicks); minimum detectable effect 6.0% (the largest offered); confidence 90% (the lowest offered) |
| Traffic | Store listing visitors, last 28 days: 950 in Console (about 34/day; 265 unique user install clicks, about 9.5/day). Play reports bucket, 28 days to 2026-12-12: 922 visitors (32.9/day), 177 acquisitions. |
| Console estimate | 1,363 days and 8,173 unique user install clicks needed at 6.0% / 90% |
| Submitted | 2026-12-18 ~14:05 PST, Publishing overview "Send changes for review" (Play reviews experiment starts). Managed publishing is off, so it starts when approved. |
| Start date | Pending review. Read it from Store listings > Default store listing > Experiments once it shows Running. |
| Decision date | Day 14 = start date + 14 days (2027-01-01 at the earliest, if it started 2026-12-18). |

**Decision rule.** At day 14 (start + 14 days), if Play shows a winner, apply it. If not, stop the experiment and keep the current listing; a difference too small to detect at this traffic is not worth keeping.

- Expect "no winner": Console's own estimate above is far longer than 14 days even at the loosest settings, so only a very large difference would show. Stopping at day 14 is the intended outcome in that case, not a failure.
- Only this change was in the send (Publishing overview listed 1 change).
- Made in Play Console on the Galaxy S22's Chrome over CDP (no API exists for store listing experiments). Current short description read with a read-only Android Publisher edit (edit deleted after reading).

