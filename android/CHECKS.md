# ClearVoice release checks (`com.kreativekoala.echonote`)

Run before every Play release, on one phone: S22 (R5CT61VZ33V, 3-button nav) preferred, else Pixel 9 (41111FDAP0005H, gesture nav). About 10-15 minutes.
Test the `.prtest` build (`com.kreativekoala.echonote.prtest`: release config from the same commit as the AAB, built with `-I ~/Documents/reports/release-checks/prtest.init.gradle`). Never touch the owner's Play install of `com.kreativekoala.echonote`. Google sign-in cannot complete on a sideloaded build: use an email or throwaway test account.
Record the result with `~/.claude/scripts/release-check-record.py` (see `~/Documents/reports/release-checks/README.md`). Use the check ids below (F1..F10, C1.., X1..) as the `name` prefix, e.g. `F2 offline on launch`.
Pass everywhere means: no crash or ANR, every tap visibly does something, no raw `HTTP 4xx` / exception text, nothing tappable under the status or nav bar.

```sh
P=com.kreativekoala.echonote.prtest; S=$(~/.claude/scripts/phone-serial.sh R5CT61VZ33V)   # or 41111FDAP0005H
adb -s $S shell cmd connectivity set-chain3-enabled true                 # block THIS app's network (never airplane mode / Wi-Fi off)
adb -s $S shell cmd connectivity set-package-networking-enabled false $P
adb -s $S shell cmd connectivity set-package-networking-enabled true $P   # unblock, then: set-chain3-enabled false
adb -s $S shell cmd uimode night yes                                     # dark mode; 'night no' to undo
adb -s $S shell cmd locale set-app-locales $P --locales de-DE            # German for this app only; omit --locales to reset
adb -s $S logcat -b crash -d | grep $P                                   # must be empty at the end
```

## 1. Fixed matrix (always run)

| id | Check | How | Pass |
|---|---|---|---|
| F1 | Cold start, fresh install | `adb uninstall $P` (the .prtest copy only), install the .prtest APK from the release commit, launch | first screen within 5 s, onboarding reaches the main screen, no crash |
| F2 | Offline on launch | block network, force-stop, launch | Recordings list and playback work; nothing waits on the network; no spinner over 10 s |
| F3 | Offline mid-action | Player > Summarize on a transcript while blocked: a clear failure message, Summarize usable again after unblocking | the message shows within 15 s; the control works again after unblocking; no duplicate or lost data |
| F4 | Permission refused for good | RECORD_AUDIO: Record (list FAB) > mic prompt; also location via Settings > Auto-tag location. Deny twice ("Don't allow" both times), or `pm revoke` + `pm set-permission-flags $P <perm> user-fixed` | the tap says access is off and offers a way to Settings (app info); after allowing, the feature works |
| F5 | No app to open a link | disable browsers: `pm disable-user --user 0 com.android.chrome` (+ `com.sec.android.app.sbrowser` on S22); tap Settings > Privacy Policy; re-enable with `pm enable` | a message such as "No app on this phone can open this", no crash |
| F6 | Expired / invalid session | - | skip: no sign-in |
| F7 | Nav bar (3-button on S22, gesture on Pixel 9) | on every screen visited in this run, look at the bottom and top edges; screenshot the main screen and one sheet/dialog | no button, field or last list row under or behind the nav or status bar; lists scroll clear of it |
| F8 | Dark mode | `cmd uimode night yes`, relaunch, repeat C1 | all text and icons readable, dialogs and paywall included |
| F9 | German (long text) | `cmd locale set-app-locales $P --locales de-DE`, relaunch, open the C-flow screens | no clipped or overlapping button/tab/dialog text; reset afterwards |
| F10 | Random-tap crash sweep (stands in for the pre-launch report) | `adb -s $S shell monkey -p $P --throttle 300 --pct-syskeys 0 -v 1500` on the .prtest package only (`--pct-syskeys 0` keeps it off system settings). Network unblocked. | the run completes; no `CRASH` / `ANR` in its output and `logcat -b crash` has nothing for $P |

## 2. Core flows

| id | Flow | Steps | Pass |
|---|---|---|---|
| C1 | Record and save | Record FAB > speak 10 s > Stop > Save | the recording is first in the list with the right length; it plays back |
| C2 | Transcribe | Open the recording > Transcribe | transcript text appears (or progress, then text) within 60 s |
| C3 | Find | Find > search a word from that transcript > tap the result | the result opens the recording; a deleted recording says "This recording no longer exists." |
| C4 | Share / export | Player > Export transcript TXT, then Share audio | share sheet opens for each; with auto-delete audio on, Share audio says the audio is gone |

## 3. Changed in this release

Filled in by the release agent from the PRs since the last Play release (`git log <last-release-tag-or-sha>..HEAD --merges`). One row per user-visible change; ids X1, X2, ...

| id | PR | Change | Steps | Pass |
|---|---|---|---|---|
| X1 | #180 | Quick record-then-stop no longer crashes (foreground service stop before startForeground) | Record FAB > Stop within 1 s; then Record again at once and Stop after 3 s | no crash, logcat -b crash empty; the second recording saves |
| X2 | #176 | Mic refused for good shows a dialog with Open Settings; failures use plain text | With RECORD_AUDIO user-fixed denied: Record > dialog > Open Settings | dialog shows, Open Settings opens app info; no raw exception text |
| X3 | #176 | Transcription offline shows a plain message | network blocked, Player > Transcribe | a clear message, no exception text; works after unblocking |
| X4 | #139 | Saving a vocals copy after its folder was deleted no longer crashes | Editor > separate vocals, delete the folder meanwhile, save | copy saved without folder (skip if separation is not reachable) |
