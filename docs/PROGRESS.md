# Progress

Claude Code updates this file at the end of every session. Keep entries short and honest:
a reviewer reads it to see what was really done.

## Current state
- Milestone: M2, in progress (S1 to S7 done, 2026-12-21). M1 is closed on the owner's word after a month of daily use; the plan is
  `docs/milestones/M2.md`; the owner's planning questions are answered (see "Decisions").
- M2-S1 (chapters) done on branch `m2-s1-chapters`; schema is v8.
- M2-S2 (decoded audio and loudness) done on branch `m2-s2-decoded-audio-loudness`; schema is v9.
- M2-S3 (skip intro and outro) done on branch `m2-s3-skip-intro-outro`; schema is v10.
- M2-S4 (inbox on Home: dismiss, swipe, Dismiss all) done on branch `m2-s4-home-triage`; schema is v11.
- M2-S5 (ad skipping: modes and publisher ad chapters) done on branch `m2-s5-ad-modes-chapters`; schema is v12.
- M2-S6 (sound templates: capture and matching) done on branch `m2-s6-sound-templates`; schema is v13.
- M2-S7 (sound templates: break rules and corrections, funding links) done on branch `m2-s7-break-rules`; schema is v15
  (v15 from the PR #37 review fixes).
- Three findings left open on PR #37 are fixed on branch `fix-m2-s7-review-followups` (2026-12-21; no schema change).
- The M2 phone checks were run on 2026-12-23, apart from those that need the owner. The first found a file-reading
  bug, fixed in #39. Slow loudness and sound search are fixed for MP3 (#41), and both targets are met in the app on the
  phone (2026-12-24). Open: AAC is still slow, and the show page's first screen has no episodes.
- A sound's matches mark a break from 0.80 up instead of 0.60 (#43, 2026-12-24; no schema change).
- Next: M2-S8, which runs in the private server repository (M2.md), not here. The bug-audit fixes (#23–#28, #30) are merged.
- Build status: `main` green in CI after #37 (2026-12-21).

## Session log
<!-- Newest first. Copy this block for each session. -->
<!--
### M1-S<n> <title> (<date>)
- Done:
- Tests added:
- Deviations from the spec, and why:
- Manual checks for the owner:
- PR:
-->

### Fix: a replayed episode lost its place when the app restarted (2026-12-24)
- Done (PLAY-3; owner's OK, 2026-12-24): an episode marked played that is being played again keeps its place, also after a
  restart or when another episode starts. Marked played, or played to its end, it still starts over.
- How: marking played already set the stored position to 0, so a played episode with a position before 98% was played on
  since (`PlaybackRecord.resumeMs`). No schema change. Two saves by `PlaybackEngine` would have looked like a replay's
  place, so they no longer go over a played mark: the end of an episode whose feed gives too long a length, and a
  position that hasn't moved from the stored one (marked played on its page while paused in the player). Both are
  decided inside the save's own transaction, after the writes before it (`savePosition(…, unlessPlayed)`).
- Consequences: an episode marked played while it plays keeps the place where it is then left. Positions stored earlier
  for played episodes count too, so one that was played on after its mark goes on from there the next time.
- Tests added, each seen failing without its part of the fix: `PlayedRuleTest` +1, `RoomPlaybackStoreTest` +1, `PlaybackEngineTest` +4 (a
  restart and another episode; the end with a feed's length twice too long; a mark while paused, then another episode or
  a controller moving on). `PlaybackEngineTest` +1 guards what worked (a mark taken back while paused keeps the
  position). `aPlayedEpisodeStartsAgainFromTheBeginning` now uses a position at the end.
- PR review (Codex, CodeRabbit), each fixed with a test seen failing first: a pause's save cancelled by the service
  ending counted as saved; a save still on its way, or a mark made just then, changed what "hasn't moved" meant; a
  replay that ended got its end saved when a controller moved on; a position a controller chose in the next episode
  wasn't saved; an episode marked played before it was ever played has no length in its record, so it always started
  over (the library's length counts now); a chosen start counted as saved before its write was done; an episode a
  controller picked could start before a save of it still on its way. `PlaybackEngineOrderingTest` +6,
  `PlaybackEngineTest` +1, `RoomPlaybackStoreTest` +2.
- Deviations from the spec, and why: none; SPEC §10 and §12 now say this.
- Manual checks for the owner (phone): play an episode marked played, pause in the middle, close the app from the recent
  apps, open it again: it is at the same place.
- Questions for owner: none.
- PR: #46.

### Fix: a playback test that failed now and then on CI (2026-12-24)
- Done: `PlaybackEngineOrderingTest.silenceAtASpotThatRecoveredBeforeIsReloadedAgainAfterASeek` lets the fake sound come
  back as soon as each reload is logged. Before, the sound stayed stopped while Media3's test clock ran on by itself; when
  15 s passed before the check, the engine paused, as it should. The test now also plays 20 s on after the second reload.
- Seen failing every time with those 20 s added and the old order. The app is unchanged.
- Deviations from the spec, and why: none.
- Manual checks for the owner: none.
- Questions for owner: none.
- PR: #45.

### M2 phone checks after #41, #42 and #43 (2026-12-24)
- Done on the Galaxy S24 Ultra with the debug build of 0940066 (after #43), installed over the old one and driven over
  adb. Results read from the screen, the media session and a copy of the database. No code changed. The test sound,
  setting, download and queue entry were removed again, and the position the checks moved was put back.
- Speed in the app itself, its background worker included: PASS for MP3. The same Changelog episode as on 2026-12-23
  (1:44 h, `c2.sec.mp3.decoder.mpeg`), one run each, right after the download and right after saving a sound:

  | | 2026-12-23 | Now | Target |
  | --- | --- | --- | --- |
  | Loudness | 17× | 100× (62 s) | 50× |
  | Sound search, CPU per hour of audio | 186 s | 14 s (25 s in all) | under 30 s |

  −16.3 LUFS, heap peak 14 MiB. AAC wasn't measured again.
- Threshold 0.80: PASS for false breaks. The same 2.4 s sting gave 32 matches from 0.60 up; two reach 0.80: the sound
  itself (0.98) and one inside a Sponsor chapter (0.83). With "marks the start and the end" the player shows 4 breaks,
  all of them the show's own Sponsor chapters, where 0.60 showed 9 on 2026-12-23. As expected, the sting's other real
  playing (0.77, at 1:03) is missed, so in this episode the sound adds nothing to the chapters.
- Developer screen (#42): PASS. Loudness, sound searches and sound matches show after two swipes, before the shows.
- Found: a replayed episode loses its place when the app restarts. An episode marked played had been started again and
  was paused at 27:16. After the update the player showed it at 0:00 (`RoomPlaybackStore.startPosition` gives 0 for a
  played episode), and starting another episode then stored 0 over the 27:16. This is PLAY-3 under "Questions for owner",
  now seen in daily use; the code is unchanged.
- Tests added: none (documentation only).
- Deviations from the spec, and why: none.
- Manual checks for the owner: unchanged (see the checks of 2026-12-23).
- Questions for owner: PLAY-3 (below).
- PR: #44.

### A sound needs a match of 0.80 (2026-12-24)
- Done: a sound's matches mark a break from 0.80 up, not 0.60 (`SoundTemplateRules.DEFAULT_THRESHOLD`). A search still
  stores every match from 0.60 up (`MATCH_THRESHOLD`), so the Developer screen shows them and no new search is needed.
  A stored threshold under 0.80 is read as 0.80, so sounds already saved follow, with no schema change.
- Corrections still add 0.05 up to 0.90, so the third now changes only the switch to the button.
- Why: a trial on a computer with the app's matcher: 44 clips of 2.5 s that repeat (found by audio fingerprint) from five
  public shows (Hard Fork, Opening Arguments, Planet Money, Darknet Diaries, 99% Invisible), two episodes each. A match
  counts as true when the waveforms correlate at 0.4 or more; the clip finding itself isn't counted.

  | Threshold | True matches kept (of 118) | False matches | Clips with false matches (of 44) |
  | --- | --- | --- | --- |
  | 0.60 (before) | 118 | 1,428 | 19 |
  | 0.70 | 115 | 286 | 11 |
  | 0.75 | 114 | 124 | 10 |
  | 0.80 (now) | 112 | 42 | 7 |
  | 0.85 | 110 | 14 | 4 |

  107 of the 118 true matches score 0.90 or more. Why the others score lower, and why 7 clips still have false ones at
  0.80, wasn't looked into.
- Known cost: a match under 0.80 marks no break, and nothing in the app lowers a sound's threshold. That includes The
  Changelog's second playing of the test sound (0.77, phone checks below) and, on synthetic audio, a chime over
  continuing talk (about 0.75).
- Tests added: `SoundBreaksTest` +2 (0.79 marks nothing and 0.80 does; a sound saved with 0.6 follows). Tests that named
  the old numbers now use the new ones.
- Deviations from the spec, and why: none (M2.md gives no number).
- Manual checks for the owner (phone): a sound marked in a real show skips its breaks and nothing else.
- Questions for owner: is 0.80 right? (below)
- PR: #43.

### Developer screen: loudness and sounds before the shows (2026-12-23)
- Done: the loudness, sound search and sound match sections (each at most 50 rows) come after the queue and before the
  shows. Under 235 shows they couldn't be reached by scrolling (phone checks below). The other logs stay at the end.
- Tests added: `DeveloperScreenOrderTest` (seen failing with the old order).
- Deviations from the spec, and why: none.
- Manual checks for the owner: the Developer screen shows "Loudness measurements" within a few swipes.
- Questions for owner: none.
- PR: #42.

### Fix: loudness and sound search read audio too slowly (2026-12-23)
- Done, after the phone checks below (the cause is there):
  - `MediaCodecPcmDecoder` puts up to 8 MP3 frames in one buffer, never where `PcmConverter` could find a gap in
    their timestamps and never more than the codec's buffer holds. The first 4 go alone: a decoder gives nothing for its
    first frame, and audio joined to it came out about 45 ms early. Other formats keep one sample per buffer.
  - `PcmReader` fills its read-ahead (64 samples) before each turn of the decoder instead of asking it after every
    frame, reads the file in 64 KiB pieces (the byte limit counts them whole), and waits 1 to 3 ms for a busy decoder.
  - `PcmConverter` takes 16-bit and float PCM in bulk; `MonoResampler` (over half of a sound search's own time) has the
    same filter in tighter loops.
- Measured on the Galaxy S24 Ultra like the checks below (the app's classes in a process of their own), on a 1,556 s MP3
  and the same audio as 96 kbit/s AAC:

  | | Before | After |
  | --- | --- | --- |
  | MP3, decoding only | 15× | 116 to 173× |
  | MP3, loudness | 14× | 86 to 253× |
  | MP3, sound search, CPU per hour of audio | 143 s | 11 to 36 s |
  | AAC, loudness | not measured | 18× |
  | AAC, sound search, CPU per hour of audio | 141 s | 98 s |

  The range is mostly the core and clock speed the phone picks. The decoded audio is the same to the bit (hashes of
  both files), the MP3's block times start and end the same to the microsecond, and loudness and the number of matches
  are the same.
- Not done: AAC stays far from both targets (see "Later"). The app itself, with its background worker, hasn't been
  measured yet: the earlier numbers there were higher than in this kind of test (186 s against 115 to 143 s).
- Tests added: `PcmReaderTest` +9 (frames joined, never past the codec's buffer, never across a gap or steps that add
  up to one (CodeRabbit, Codex), joined and separate frames placed alike for 200 random timestamp lists, times kept when
  the first frame gives nothing, AAC not joined, few calls for output, the byte limit on what is read from the file
  (CodeRabbit)), `PcmConverterTest` (every encoding but 8-bit, cut anywhere), `MonoResamplerTest` +1 (against the
  filter's definition, whatever the block size). The joining, gap, time, call-count and byte-limit tests were seen
  failing without the fix; the others guard what worked.
- Deviations from the spec, and why: none.
- Manual checks for the owner (phone): the Developer screen's loudness speed and sound search CPU for a new MP3 download.
- Questions for owner: none.
- PR: #41.

### M2 phone checks over adb (2026-12-23)
- Done on the Galaxy S24 Ultra with the debug build of ece7f6c (after #39), driven over adb with the owner's library;
  results read from the screen, the media session, the app log and a copy of the database. No code changed. Test
  settings, sounds, downloads, positions and queue entries were removed again afterwards.
- #39's fix: PASS. An Opening Arguments episode with a cover picture measures −17.2 LUFS, not "silent".
- M2-S2, loudness: levels and heap (57 MiB at most) pass, speed fails: 17× and 13× (MP3), 12× (AAC,
  `c2.android.aac.decoder`) against 50×. The cause is below.
- M2-S1, chapters: PASS with a chapters file (10 and 35 chapters): current chapter, marks on the seek bar, next and
  previous (also while paused), the Chapters sheet, the media session's artist line, "Chapter" in the log. Not checked:
  a file's own ID3 chapters, a jump after the episode ended, the lock screen, Android Auto.
- M2-S3, skip intro and outro: PASS for 30 s and 1 min with their Undo, no skip on a resume or after going back to
  0:00, the next episode's intro skipped after an outro, and the "end of episode" sleep timer stopping at the outro.
  FAIL: on both shows looked at, no episode shows on the show page's first screen (at the default text size).
- M2-S4, Home: PASS for swipe left and right, Undo, a second swipe right, the menu, fast flings and "Dismiss all" with
  Undo (72,611 episodes, all back). At 200% text everything reads; only the length on a row is cut off.
- M2-S5, ad chapters (The Changelog, 4 "Sponsor" chapters): PASS for automatic skip and Undo, the skip button in the
  player and the mini player, a slow drag across a band (nothing jumps; letting go inside a break plays it), the bands,
  the seek bar's spoken count of breaks (read from the accessibility tree, not heard in TalkBack) and the Skips log.
- M2-S6, sounds: marking, trimming, naming and saving PASS, and a second show's sound matched only its own show. CPU
  FAILS: 186 s per hour of audio for a 1:44 h MP3 and 216 s for a 46 min AAC episode, against 30 s.
- Threshold: the default 0.60 is too low for this sound (a 2.4 s music sting that ends a sponsor break). It gave 29
  matches in one episode. By waveform correlation only two are the same recording: 0.99 (the sound itself) and 0.77
  (stored 1.1 s early). Two more, 0.76 and 0.83, are at the edges of sponsor breaks. The rest are speech (0.60 to
  0.71) and the closing music (0.60 to 0.76). One show and one sound, so not yet a basis for a new default.
- M2-S7, break rules: "Skip to next chime", "marks the start and the end", "Not an ad", the change to the button after
  three corrections and "Skip by itself again" PASS. With the false matches, automatic skipping marked 9 breaks instead
  of 4 and skipped real conversation; two corrections (0.70) removed all the extra breaks. Funding links PASS (host
  shown, "Open link?" first).
- Cause of the slow loudness and sound search: `PcmReader` makes too many calls to the decoder, not the loudness or
  matching code. Measured by running the app's own classes from the APK on the phone in a separate, non-debuggable
  process, on a 1,556 s MP3 (59,574 frames):

  | | One frame per buffer (now) | 8 frames per buffer (prototype) |
  | --- | --- | --- |
  | Decoding only | 14 to 17× | 40× |
  | With loudness | 14× | 36× |
  | With sound search | 15×, 115 s CPU per hour | 30×, 82 s CPU per hour |

  Queueing one frame takes up to 0.9 ms however little audio it holds. After each extractor read the loop also asks for
  output: 75,000 such calls returned nothing (112,000 in the prototype, 15 of its 39 s). `PcmConverter` reads each
  sample through several `ByteBuffer` calls (about 9 to 12 s). Sound search found the same number of matches both ways.
- Manual checks still open for the owner: a downloaded MP3 with ID3 chapters played offline, a chapter jump after the
  episode ended, chapters on the lock screen and in Android Auto (M2-S1); level and clicks by ear (M2-S2); TalkBack;
  Bluetooth, car and watch controls; a day of triage on Home; a week of Auto-skip; pausing in a sound pre-roll as its
  download finishes (#38).
- Questions for owner: see "Questions for owner".
- PR: #40.

### Fix: MP3s behind a cover picture read wrongly, and the loudness phone check (2026-12-23)
- Phone check (M2-S2, Galaxy S24 Ultra, debug build of 5f0f00c), read from the database and the app log:

  | Episode | LUFS (ffmpeg on the same file) | Length | Speed | Peak heap |
  | --- | --- | --- | --- | --- |
  | 73553 | −16.6 (−16.6) | 4,177 s | 14× | 30 MiB |
  | 73243 | −17.0 (−17.0) | 3,497 s | 13× | 16 MiB |
  | 74377 | −14.0 (−14.0) | 1,556 s | 17× | 25 MiB |

  All with `c2.sec.mp3.decoder.mpeg`, no failures. Levels and heap are fine; the speed misses the 50× target (see
  "Later").
- Found: episode 72905 was logged as "no measurable loudness (silent)" after 1,325 ms. The file isn't silent (−17.6
  LUFS by ffmpeg) and Samsung's decoder isn't to blame: `PcmReader` handed it no audio. The file starts with a 248 KB
  ID3 tag, nearly all cover picture. The extractor that recognised it was then given a new input from byte 0, but
  Media3's MP3 extractor skips the tag while sniffing and expects to carry on from there. From byte 0:
  - a tag over 128 KiB: no audio found at all, and the empty result was stored as silence (no levelling; a sound search
    would have found nothing);
  - a smaller tag: decoded, but its bytes counted as audio, so times were late by tag size ÷ bit rate (up to about 8 s
    at 128 kbit/s): "Mark ad sound" would capture the wrong moment and matches be stored late;
  - `AudioProbe` had the same mistake: 72905's length was stored as 62:13, not 62:01.
- Done: `PcmReader` and `AudioProbe` go on with the input the chosen extractor sniffed (its peek position reset), as
  ExoPlayer does. A whole-file read that gives no audio is a failure (`Unrecognized`, or `DecoderFailed` when the
  decoder was given audio and returned none), not silence; a window may still be empty.
- Tests added (each seen failing on the unfixed code for the finding's reason):
  - `PcmReaderTest` +3: `anMp3BehindACoverPictureIsReadWholeAndOnTime` and
    `aWindowOfAnMp3BehindACoverPictureHoldsTheAudioAtThatTime` (tags of 1,000, 100,000 and 300,000 bytes; frames carry
    their number, so the test knows which audio it got), `aFileThatGivesNoAudioIsAFailureNotSilence`.
  - `AudioProbeTest` +1: `aCoverPictureDoesNotCountAsAudio`.
- Not changed: `FileChapterReader` restarts from byte 0 in the same way. It reads only the tag, which the extractor
  keeps from sniffing, so its chapters aren't affected (from reading the code; no test of its own).
- Deviations from the spec, and why: none. Lengths stored for earlier downloads stay as they are.
- Manual checks for the owner (phone): download an episode with a large cover picture in its file (Opening Arguments):
  the Developer screen shows its LUFS, not "silent".
- Questions for owner: none.
- PR: #39.

### Fix: three review findings left open on PR #37 (2026-12-21)
- Done:
  - Skips log: a skip's sounds are looked up from all it covered, not only the first. It names those not deleted ("from
    the sounds Bell, Gong"), and "Not an ad" stays while any is left. With none left it says the sound was deleted.
  - Engine: when a finished download takes over from a stream that had started (past 0:00), a sound break there plays,
    also in the first 5 s and also when the store delivers it a moment later. The 5 s grace stays for chapters, and an
    episode waiting at 0:00 still skips its sound pre-roll.
  - Corrections: a skip's stored sounds are read up to 100 (`SoundTemplateRules.MAX_TEMPLATES_IN_USE`), not 20, and
    only a show's 100 oldest sounds start breaks (any can end one), so no skip covers a sound that its correction then
    misses. No schema change; adding a sound still stops at 20.
- Review fixes (CodeRabbit on #38; both tests seen failing first): the 100-sound limit left out newer sounds as ends too,
  so an older sound's break could run on (to 660 s instead of 91.5 s); and a sound break where the file took over plays
  whichever comes first, it or a chapter marking the same place.
- Tests added (* seen failing on the unfixed code for the finding's reason; the others guard what had to stay):
  - `SoundRulesUiTest` +2: `aSkipOfSeveralSoundsCanBeCorrectedWhileAnyOfThemIsLeft`*, `aSkipOfSeveralSoundsNamesThemAll`*.
  - `SoundBreakSkipTest` +7: `aFileThatTakesOverInsideAPreRollInTheFirstSecondsPlaysIt`*,
    `soundBreaksThatComeJustAfterTheFileTookOverDontJumpEither`*,
    `aSoundPreRollWhereTheFileTookOverPlaysThoughAChapterMarksItToo`*,
    `aFileThatTakesOverBeforeTheEpisodeStartedStillSkipsItsPreRoll`,
    `chaptersThatComeEarlyStillSkipTheirPreRollAfterTheFileTookOver`,
    `aChapterPreRollWaitingToBeSkippedStillIsWhenTheFileTakesOver`,
    `aSoundThatOnlyOffersTheNextChimeLeavesAnEarlyChapterItsSkip`.
  - `SoundRulesRepositoryTest` +2: `aSkipOfMoreSoundsThanAShowCanBeTaughtCorrectsEveryOne`* (21 sounds),
    `onlyAsManySoundsAsASkipCanStoreMarkBreaks` (seen failing with the new limit removed); the stored-ids test expects 100.
- Deviations from the spec, and why: of a restored show with more than 100 sounds, the newer ones start no breaks (the
  app itself never saves more than 20). A stored skip naming more than 100 sounds is still read only up to 100.
- Manual checks for the owner (phone): stream an episode whose show has sounds, download it, and pause in the first 5 s
  of a sound pre-roll as the download finishes: on Play the break plays, with "Skip ad".
- Local check: the first `./gradlew check` failed only on `EpisodeMergeEquivalenceTest` (see "Later"; code this branch
  doesn't touch); a rerun passed.
- Questions for owner: none.
- PR: #38.

### M2-S7 Sound templates: break rules and corrections (2026-12-21)
Plan (written before the code; the session runs unattended in the owner's `/batch`). Read first: M2.md S7, the M2-S5 and
M2-S6 entries above, LESSONS "Position jumps", "State-dependent actions" and "Storage". Every rule gets a test before
its code.
0. Decisions taken up front:
   - A rule belongs to the sound that starts the break (one per sound): none (the default, so every sound taught in
     M2-S6 starts here), "marks start and end", "starts; sound B ends", "starts; ends at the next sound or after N
     minutes" (N from 1 to 10). A sound that is only some rule's end sound starts nothing by itself.
   - A break runs from the start sound's start to the end sound's end (both chimes inside it). An end is looked for
     only within 10 minutes (`AdBreaks.MAX_BREAK_MS`), so a missed end sound never makes a skip past 10 minutes; such
     a start is "unpaired".
   - Unpaired (a sound with no rule, or a start whose end wasn't found): never skipped by itself; while playback is
     between it and the next sound of the show (10 s to 10 minutes later), "Skip to next chime" jumps to that next
     sound's start (the owner hears it). Any mode but Off.
   - Corrections: an Undo of a sound skip, or "Not an ad" on a sound skip in Settings › Logs › Skips, counts once per
     skip and raises that sound's match threshold by 0.05 (from 0.6, at most 0.9). Stored matches already hold every
     score from 0.6 up, so a raised threshold needs no new search. After 3 corrections the sound's breaks wait for
     "Skip ad" even in Auto-skip mode, and the show page says why, with "Skip by itself again". Corrections live in
     this phone's database (so they travel with backups) and are never sent anywhere; nothing syncs them in M2-S10.
   - Funding links: the feed's `podcast:funding` (already parsed and stored with the show since M1) shown on the
     episode page under "Support this show". Read back through a cleaner, since stored data can come from a restored
     backup: http and https only (`UrlPolicy.checkFeedUrl`), titles without control or direction characters, at most
     80 characters, at most 10 links, no duplicates; a link with no title shows its host. Tapping one shows where it goes
     first (SPEC §5), as show-notes links do.
1. Model (`:core:model`, tests first): `SoundBreaks.kt` (`SoundRuleKind`, `SoundBreakRule`, `SoundCorrections`,
   `SoundBreaks.breaks(matches, templates)`); `SoundTemplate` gains its rule, threshold, corrections and
   `buttonOnlySince`; `AdBreak` and `AdSpan` gain the sound's id and `BreakOffer` (Skip, ButtonOnly, NextChime);
   `AdBreaks.spans` never merges across offers (a button-only or next-chime span loses what an auto span covers);
   `AdBreaks.plan(chapters, soundBreaks, length, config)` (sound breaks clipped to the length); `AdSkipRecord`
   gains the sound's id and `correctedAt`; `CleanText.label` (shared with sound names).
2. Storage (`:core:data`, schema v14, tests first): `sound_templates` + `rule`, `ruleEndTemplateId`, `ruleMinutes`,
   `threshold`, `corrections`, `buttonOnlySince`; `ad_skips` + `templateId`, `correctedAt`; `V13_TO_V14`, the v13
   seed checks the defaults, a v14 seed; `sound_templates.rule` joins the restore checks; reads clamp a damaged
   threshold or minutes. `SoundTemplateRepository`: `setRule` (end sound of the same show; one's own end is "start and
   end"), `delete` resets rules that ended at it, `breaks(episodeId)` (matches of the download on the phone, the
   show's rules), `correctSkip(recordId)` (once per skip; threshold, count, Skip-button switch), `skipByItselfAgain`.
   `LogRepository.addAdSkip` stores the sound's id. `FeedRepository.funding(feedId)` through the cleaner.
3. Engine (`:playback`, tests first in `SoundBreakSkipTest`, real ExoPlayer on `manualClock`): the store's
   `soundBreaks(id)` read ahead with the chapters (loaded and next episode) and followed live; Auto-skip skips only
   Skip spans; `adBreak` offers ButtonOnly and NextChime spans in both modes (with the offer in the session extras);
   "Skip ad"/"Skip to next chime" go through the existing `skipAdBreak` (no new command, so `CommandMatrixTest`
   already covers every state); records carry the sound's id; `RoomPlaybackStore.markAdSkipUndone` also corrects.
4. UI (`:app`): the show page's sound rows get a "Break" menu (the rules, the other sounds by name, minutes) and the
   switched note with "Skip by itself again"; Settings › Logs › Skips gets "Not an ad" on sound skips and a line once
   counted; the player and mini player say "Skip to next chime" for an unpaired sound; seek-bar bands include sound
   breaks (not next-chime guesses); the episode page lists funding links.
5. Tests per step, Compose and accessibility-audit cases; `./gradlew check`; PROGRESS; branch `m2-s7-break-rules`; PR.

- Done: all five steps.
  - `:core:model`: `SoundBreaks.kt` (`SoundRuleKind`, `SoundBreakRule` with 1–10 minutes, `SoundCorrections`: +0.05 per
    correction from 0.6 up to 0.9, the switch to the button at 3; `SoundBreaks.breaks(matches, templates)`: matches
    under the sound's own threshold dropped, near-duplicates within 10 s dropped, an end sound starts nothing, a pair
    or the next sound found only within 10 minutes, an unpaired start becomes a NextChime offer reaching the show's
    next sound 10 s to 10 minutes later, a switched sound's breaks become ButtonOnly; `CleanText.label`, now shared
    with sound names). `AdBreak`/`AdSpan` carry the sound's id and a `BreakOffer` (Skip, ButtonOnly, NextChime);
    `AdBreaks.spans` never merges across offers (Skip first, ButtonOnly minus Skip, NextChime minus both);
    `AdBreaks.plan(chapters, soundBreaks, length, config)`. `AdSkipRecord` carries the sound's id and `correctedAt`.
    `FundingLink`.
  - `:core:data`: schema v14 (`sound_templates` + rule, end sound, minutes, threshold, corrections, `buttonOnlySince`;
    `ad_skips` + `templateId`, `correctedAt`), `V13_TO_V14`, `sound_templates.rule` in the restore checks.
    `SoundTemplateRepository`: `setRule` (end sound of the same show only; minutes 1–10), `delete` resets the rules
    that ended at the deleted sound, `breaks(episodeId)`, `correctSkip` (once per skip), `skipByItselfAgain` (count
    back to 0; the raised threshold stays); damaged stored values read safely. `FundingLinks` cleaner and
    `FeedRepository.funding(feedId)`.
  - `:playback`: the engine reads the store's `soundBreaks(id)` with the chapters (loaded and next episode) and follows
    them live; Auto-skip skips only Skip spans; ButtonOnly and NextChime spans are offered in both modes, with the
    offer in the session extras (`ad_offer`, unknown reads as Skip); records carry the sound's id; an Undo of a sound
    skip corrects the sound through `RoomPlaybackStore.markAdSkipUndone`. No new session command: "Skip to next chime"
    is `skipAdBreak` over the NextChime span.
  - `:app`: each sound on the show page has a "Break: …" menu (no rule, marks start and end, "starts; Gong ends" for each
    other sound of the show, "ends at the next sound or after…" with a 1–10 min menu), "needs a 70% match" once
    corrections raised it, and once switched "Undone 3 times, so its breaks now wait for Skip ad." with "Skip by itself
    again". Settings › Logs › Skips names the sound ("from the sound Bell"), offers "Not an ad" on a sound's skip not
    yet counted, and says "Counted as a correction at …" after. The player and mini player say "Skip to next chime"
    for a NextChime offer. Seek-bar bands include sound breaks but not NextChime guesses. The episode page lists the
    show's funding links under "Support this show" (title or host, with the host under a title); tapping asks first
    through the same dialog as show-notes links. The Settings ad-skip text mentions sounds.
- Tests added:
  - `:core:model`: `SoundBreaksTest` (26: every rule on synthetic matches; a missed end sound never makes a break past
    10 minutes and leaves a Skip-to-next-chime offer; end-only sounds; thresholds per sound; duplicates; the switch to
    the button; minutes clamped; corrections' steps, cap and rounding), `CleanTextTest` (4), `AdBreaksTest` (+7: offers
    never merge, ButtonOnly and NextChime lose what Skip covers, the 4-argument plan, sound breaks clipped and kept
    when chapters are too many, Off plans nothing).
  - `:core:data`: `SoundRulesRepositoryTest` (13), `FundingLinksTest` (5: http/https only, titles cleaned and capped at
    80, duplicates dropped and at most 10, damaged stored value), `MigrationTest` (v13 seed gets the defaults; a v14
    seed), `HostileBackupTest` (+2: unknown rule refused; a known one accepted),
    `BackupRoundTripTest.soundRulesAndCorrectionsTravelWithABackup`.
  - `:playback`: `SoundBreakSkipTest` (9, real ExoPlayer on the manual clock: paired break skipped and recorded with
    its sound; Undo marks it; unpaired offers next chime and never skips by itself; switched sound waits for the
    button in Auto-skip; Skip button mode offers all, Off none; next episode's sound break known before it starts;
    breaks appearing while inside one don't jump; a break gone before playback reaches it; chapter and sound breaks
    together), `RoomPlaybackStoreTest` (+1: breaks follow the matches; an Undo corrects the sound),
    `PlaybackServiceTest` (offer round trip through the extras).
  - `:core:jobs`: `SoundBreakRulesAudioTest` (5, synthetic episodes through `TemplateMatcher` and the rules: start and
    end, A then B, until next or N minutes, a missed end sound, a raised threshold).
  - `:app`: `SoundRulesUiTest` (6, Compose: the show page sets each rule; the switched note and "Skip by itself
    again"; "Not an ad" only on a sound skip, raising the threshold and then showing the counted line; "Skip to next
    chime" on both players; funding links with the confirm dialog; no section without links),
    `PlayerViewModelTest.soundBreaksAreBandedButNextChimeOffersAreNot`, `AccessibilityAuditUiTest`
    `showWithSoundRules`, `playerWithNextChime`, `episodeWithFunding` at 100% and 200%.
- Deviations from the spec, and why:
  - With "marks start and end", a missed end sound lets the next playing of the same sound within 10 minutes close
    the break, so up to 10 minutes of show can be skipped. Nothing in the audio tells an end from the next start; the
    10-minute cap bounds it, the skip is logged and undoable, and an Undo counts as a correction. "Starts; B ends" or
    "next sound or N minutes" avoid it for shows that have them. Since the review fixes, an end chime found again within
    10 s is the same playing and never starts a break of its own, and another sound's break no longer shifts which
    playing of a sound is an end; a truly missed end still pairs as described.
  - Corrections are per sound, and a sound belongs to one show, so "that show's threshold for that template" is the
    sound's own threshold. They stay on this phone and travel only in backups.
  - The switch to the button keeps the raised threshold when the owner taps "Skip by itself again"; only the count
    goes back to 0, so three more corrections switch it again.
  - Tests were written before each rule's code but, in Kotlin, first compile against the finished API.
- Manual checks for the owner (phone): the session's "Done when" is the owner's week of Auto-skip on a show with
  sounds. In particular:
  - On a show with one chime before and after its ads, set the sound's Break to "marks the start and the end" and
    Auto-skip: the break between the chimes is skipped ("Skipped 1:32 · Undo"), and the seek bar shows its band.
  - A sound with no rule: playing past it shows "Skip to next chime" on the player and mini player; it jumps to the
    next chime and never skips by itself.
  - Undo a sound skip (or tap "Not an ad" in Settings › Logs › Skips) three times: the show page then says the sound
    waits for Skip ad and shows "needs a 75% match"; "Skip by itself again" turns auto-skipping back on.
  - An episode of a show with `podcast:funding` (many Podcasting 2.0 shows) lists its links under "Support this show";
    tapping one shows the host before the browser opens.
- Review fixes (Codex and CodeRabbit on PR #37, 2026-12-21):
  - `SoundBreaks.breaks` pairs each sound's rule on its own playings (a start inside that rule's own break belongs to
    it) and leaves overlaps between sounds to `AdBreaks.spans`, which filters by category and puts Skip first. Before,
    one global cutoff hid another sound's start but not its end, so that end could pair with a later start and skip
    real show (Codex: 200 to 601.5 s); a switched-off or button-only pair could also hide a nested Skip pair. Playings
    of a sound less than 10 s after its previous one (kept or not) are dropped before pairing, so a duplicate end chime
    starts nothing. A playing that ended a break still offers no "Skip to next chime".
  - Sound breaks count only while the scanned download plays: not over the stream after a download finishes mid-play,
    nor after a file error falls back to the stream (different inserted ads). The plan cache includes the source; a
    switch to the file inside a break plays that break (no jump), as with late chapters.
  - The engine follows the sound breaks of every episode in the player, so a correction that removes the next episode's
    pre-roll is known before it starts (the read-ahead stays).
  - A span keeps the sounds that started or lengthened it (`AdSpan.templateIds`), so a chapter break a sound made longer
    still names that sound; records store them all (schema v15: `ad_skips.templateIds`, ids joined by commas and read
    back with limits) and a correction counts once against each (`CorrectionResult.Counted.others`). A sound lying
    wholly inside the span changed nothing and isn't counted.
  - `FeedRepository.funding` repairs and retries a row too big to read, as `feed()` does.
  - A failed "Not an ad" says so in Settings › Logs and keeps the button for a retry. The show page's note says
    "Corrected N times" (Undo and "Not an ad" both count).
  - Tests: `SoundBreaksTest` (+3: sounds pair independently, duplicate end chimes, nested rules kept until categories
    and offers), `AdBreaksTest` (+1, and the chapter-and-sound merge now keeps the sound), `SoundBreakSkipTest` (+4: a
    stream never uses the download's breaks; a download finishing mid-stream adds them only once the file plays, without
    a jump; a file error's fallback drops them; a removed next-episode pre-roll isn't skipped; the merged record names
    the sound), `OversizedRowTest` (+1 funding), `SoundRulesRepositoryTest` (+2: several sounds corrected once each;
    stored ids read with limits), `MigrationTest` (v14 check, a v15 seed), `SoundRulesUiTest` (+1 failed "Not an ad";
    the note's wording). The fake store can deliver sound breaks a moment later, as Room does.
  - Second round (Codex on bbafdc9): the seek bar banded a download's sound breaks whenever the episode was in the
    library, also while the stream played (a download finished mid-stream, or a file error's fallback), where the
    session neither skips nor offers them. The engine now publishes which episode's download plays
    (`PlaybackEngine.playingDownloadOf`, from the same check its plan uses); the service puts it in the session extras
    and `PlaybackUiState.playingDownloadOf` carries it, so the player bands sound breaks only while the session plays
    that file, without a rule of its own. Chapter bands are unchanged. Tests: `PlayerViewModelTest`
    (+1 `soundBreaksAreBandedOnlyWhileTheSessionPlaysTheDownload`, seen failing first for the finding's reason: the
    stream still drew the sound band), `SoundBreakSkipTest` (the three source tests also check what screens are told),
    `PlaybackServiceTest` (+1 extras round trip), `PlaybackClientTest` (+1 the extras reach `PlaybackUiState`). The
    matching "Later" line is gone. CI on that commit then failed twice on `UncaughtExceptionsBeforeTest`:
    `LibrarySortUiTest` (the known flake under "Later") and `HomeTabTest`, whose uncaught exception was a
    `PlayerViewModel` collector reading the closed database after `PlayerViewModelTest` ended (its state is shared for
    5 s after the last watcher). `PlayerViewModelTest` now clears its view models before the library closes.
- Questions for owner: none.
- Dependencies: none added; no version catalog, Gradle or verification-metadata change.
- PR: #37.

### M2-S6 Sound templates: capture and matching (2026-12-21)
Plan (written before the code; the session runs unattended in the owner's `/batch`). Read first: ROADMAP M2 layer 2, the
M2-S2 findings above. Every rule gets a test before its code.
0. Decisions taken up front:
   - Matching over the read-ahead cache while streaming is not built. The M2-S2 numbers are from the desktop JVM; the
     platform codec's speed on a phone is unmeasured. The read-ahead "cache" is ExoPlayer's in-memory buffer of
     compressed bytes, so matching it would decode the stream a second time while it plays. Matching runs after a
     download only; the Developer screen shows what a scan costs on the phone, and "Later" says when to revisit.
   - Capture needs a downloaded episode, since `PcmReader` reads files. On a stream, "Mark ad sound" says so.
   - Matches change nothing in playback in S6 (no break, no skip); M2-S7 turns them into breaks.
1. Model (`:core:model` `SoundTemplates.kt`, tests first): `SoundTemplate`, `SoundMatch`, `SoundScan`,
   `SoundTemplateRules` (capture window: 9 s before to 1 s after the position, held inside the episode; a trim of 1 to
   4 s inside it; names cleaned and capped; at most 20 sounds per show; at most 100 matches per sound per episode),
   `SoundCaptureResult`.
2. Features (`:core:jobs` `audio/`, Android-free, plain JUnit tests first): `Fft` (radix-2; against a direct DFT and
   hand-worked values), `MelFilterBank` (HTK mel scale; reference values; triangle shape and placement),
   `LogMelSpectrogram` (16 kHz mono, 32 ms Hann window, 20 ms hop, 32 bands from 100 to 7,600 Hz, log with a
   floor), streaming in fixed memory.
3. Matching (`TemplateMatcher`, tests first): normalized cross-correlation of each sound's log-mel patch (zero-mean, so
   a louder or quieter copy scores the same) against the episode's frames as they stream past; a match is a peak
   above the threshold, at most one per sound length; work counted in multiply-adds so a test can bound it without a
   clock. Synthetic episodes: noise and speech-like beds with a chime at known places, at different volumes and with
   small speed changes; no match in an episode without that chime (another chime, speech, noise, silence).
4. `PcmReader` window (tests first): `read(..., startUs, endUs)` seeks through the extractor's seek map when it can
   (constant-bitrate seeking for MP3s without a seek table), else decodes from the start and drops what comes before;
   it stops at `endUs`. Limits unchanged.
5. Storage (`:core:data`, schema v13, tests first): `sound_templates` (per show, gone with the show: category, name,
   the trimmed sound as 16-bit 16 kHz mono PCM, its length, where it came from), `sound_scans` (per download copy
   and sound: when, CPU time, audio length, problem) and `sound_matches` (per download copy and sound: start, end,
   score), both gone with the download; migration 12→13, a v13 seed, the new enum columns in the restore checks,
   `SoundTemplateRepository` (reads tolerate damaged rows).
6. Jobs (`:core:jobs`): `SoundCapture` (the window around a position, decoded to 16 kHz mono); `SoundScanner` and
   `SoundScanWorker` (one unique chain, battery not low; one episode at a time on the same background thread as
   loudness, so two decodes never run together; cancelable; `PcmLimits` for time and bytes; memory fixed, since
   frames stream and sounds are at most 4 s), queued after each download, after a sound is saved, at start-up and with
   housekeeping. Each scan stores its thread CPU time and the audio length, for the ROADMAP target.
7. UI (`:app`): "Mark ad sound" on the player opens a screen that decodes the window, draws its waveform, trims 1 to
   4 s with a range slider, picks a category and an optional name, and saves; the show page lists its sounds with
   Delete; the Developer screen lists scans (CPU seconds per hour of audio) and matches with their scores.
8. Tests per step, view-model and Compose tests, accessibility-audit cases; `./gradlew check`; PROGRESS; branch
   `m2-s6-sound-templates`; PR.

- Done: all eight steps.
  - `:core:model`: `SoundTemplates.kt` (`SoundTemplate`, `NewSoundTemplate`, `SoundMatch`, `SoundScan`,
    `CapturedSound`, `SoundCaptureResult`, `SoundTemplateRules`, `SoundPcm` 16-bit little-endian storage).
  - `:core:jobs` `audio/`, Android-free except the scanner's CPU clock: `Fft.kt` (own radix-2 complex FFT and a real
    FFT through a half-size complex one), `LogMel.kt` (HTK mel filter bank, streaming `LogMelSpectrogram`: 512-sample
    Hann window, 20 ms hop, 32 bands 100 to 7,600 Hz, natural log over a floor), `TemplateMatcher.kt` (normalized
    cross-correlation of each sound's zero-mean log-mel patch against a running window of frames, peak picking with
    one sound length of suppression, best 100 per sound, multiply-add counter, silent windows skipped).
    `PcmReader.read(..., startUs, endUs)` seeks through the extractor's seek map (constant-bitrate seeking on for MP3s
    without a seek table), else decodes from the start and drops what comes before, and stops at `endUs`.
    `SoundCapture` (the 10 s window of a finished download, 16 kHz mono), `SoundScanner` (every pending sound of a
    download in one decode; thread CPU time and audio length stored per scan), `SoundScanWorker` (unique chain
    "sound-scan", battery not low, never fails), queued after each download, after a sound is saved, at start-up and
    with housekeeping. `AudioThread`: loudness and sound scans now share one background-priority thread, so two decodes
    never run together.
  - `:core:data`: schema v13 (`sound_templates` gone with the show; `sound_scans` and `sound_matches` per download copy
    and sound, gone with either), `V12_TO_V13`, the two new enum columns in the restore checks,
    `SoundTemplateRepository` (add with the 20-sound and 1–4 s checks, list, delete, pending scans newest first,
    `storeScan` only while that copy is the finished download, matches of the current copy, Developer lists).
  - `:app`: "Mark ad sound" on the full player opens a screen (route `MarkSoundRoute`) that decodes the window, draws
    its waveform (shading the trim, TalkBack reads "Sound from 0:52.0 to 0:55.0, 3.0 seconds selected"), starts the
    trim at the 3 s before the position, holds a range slider to 1 to 4 s, offers the four categories and an optional
    name, and saves; a stream gets "Only a downloaded episode can be used…". The show page lists its "Ad sounds"
    (name or "Sound 2", category, length) with Delete. The Developer screen (debug only) lists sound searches (matches,
    problem, CPU seconds per hour of audio) with "Search waiting downloads now", and matches with their scores.
- Tests added:
  - `SoundTemplateRulesTest` (7): capture window and its fit inside the episode, trim bounds, name cleaning (controls,
    bidi and zero-width characters; capped at 60 code points without splitting an emoji), PCM round trip and refusal of damaged blobs.
  - `FftTest` (6, against a direct DFT and hand-worked values), `LogMelTest` (8; HTK scale and band edges against values
    computed separately; triangle shape and overlap; a tone lands in its band; silence is the floor; frames don't
    depend on how the stream is cut; NaN and out-of-range samples).
  - `TemplateMatcherTest` (14, synthetic episodes of speech-like audio with pauses and noise; work in multiply-adds,
    no clock): every chime found at its place (within one frame), at -14 to +6 dB, at ±3 % speed, over talk when it
    stands out, with a loose trim; nothing in talk, noise, silence or another chime; two sounds each only where they
    play; one match per playing and never closer than a sound length; a sound everywhere keeps the best 100; one dot
    product per frame and sound; silence skips the work.
  - `PcmReaderTest` (+4): a window from its start, a window over the end, a file without a seek map cut after decoding,
    an MP3 without a seek table seeking by its constant bitrate.
  - `SoundScannerTest` (8, real WAV downloads at 22.05 kHz): matches stored at the right places with score ≥ 0.85, none
    in an episode without the chime; CPU time from an injected clock; searched once; shows without sounds not decoded;
    a new sound searched in a download already searched; no decoder recorded once with why (log without addresses); a
    file too long for the limits and a file turned to junk; a missing file; stopping leaves it for next time; a damaged
    stored sound recorded while the others are still searched. `SoundCaptureTest` (4): the window's content and start
    from a 44.1 kHz stereo file, near the start, a stream, a missing file. `SoundScanWorkerTest` (3).
  - `:core:data`: `SoundTemplateRepositoryTest` (15), `MigrationTest` (the v12 seed migrates with no sounds; a v13
    seed), `HostileBackupTest` (+2: unknown category and problem refused).
  - `:app`: `MarkSoundViewModelTest` (9: default trim, trim bounds, save stores the trimmed slice with its category,
    cleaned name and source and asks for a search, the 20-sound limit keeps the screen, stream and decode failures,
    the waveform's peaks, tenths text, the show page's list and Delete), `SoundTemplatesUiTest` (4, Compose: the
    player's button opens the screen at the position; save and back; the stream message; the show page's list and
    Delete), `SoundStatsPanelTest` (3, debug), `AccessibilityAuditUiTest` `markSound` and `showWithSounds` at 100% and
    200%.
- Deviations from the spec, and why:
  - No matching over the read-ahead cache while streaming (the session made it optional "if the M2-S2 numbers allow").
    Those numbers are desktop JVM; the phone's codec speed is unmeasured, and matching the stream would decode it a
    second time while it plays. Only downloads are searched. Added to "Later" with what to check first.
  - "Mark ad sound" needs a downloaded episode (`PcmReader` reads files); on a stream the screen says so.
  - Matches change nothing in playback yet; M2-S7 turns them into breaks.
  - Loudness and sound scans decode a download separately (one after the other, on one thread), not in one shared
    decode. Simpler and each can fail alone; "Later" says when to merge them.
  - Global zero-mean normalization of the patch, not per band: per-band normalization was tried and scored talk
    higher. The threshold (0.6) is tuned on synthetic audio only; the Developer screen lists every score for tuning.
  - Tests were written before each rule's code but, in Kotlin, first compile against the finished API.
- Manual checks for the owner (phone):
  - On a downloaded episode of a show with a chime around its ads, play to just after the chime and tap "Mark ad
    sound" under the player. The waveform should show the chime inside the shaded 3 s; trim it to the chime, pick a
    category and save. The show page then lists it under "Ad sounds".
  - Developer screen › Sound searches: each download of that show gets a line once it is searched (tap "Search waiting
    downloads now" to skip the wait for the worker). The ROADMAP target is under 30 s of CPU per hour of audio; please
    note the "per hour of audio" figure for a long MP3 and a long AAC episode.
  - Developer screen › Sound matches: check a few matches by seeking to them; note the scores of real matches and of
    any wrong ones (they decide the threshold).
  - Teach a second sound on another show and check its matches stay on that show.
- Review fixes (CodeRabbit on #36). Each test was seen failing on the unfixed code for the finding's reason; the weak
  restore test was seen failing with the `sound_scans.problem` check removed on purpose, then the check was put back.
  1. Window and match times follow the file's timestamps, not the sum of decoded durations, so a gap between sample
     timestamps (Matroska clusters at 0 s and 10 s) no longer moves everything after it earlier. `PcmDecoder.drain`
     hands over each buffer's presentation time (the codec's, or the raw sample's); `PcmConverter` gives every block
     the file time of its first frame and starts a new block at a gap (over 10 ms ahead). Hostile timestamps: one
     before 0 is 0, one going back carries straight on, one past `PcmLimits.maxDurationUs` stops there, so block
     times only move forward and stay bounded. `PcmSink.pcm(samples, frames, startUs)` carries the time; `SoundCapture`
     gets the right `startMs` from the window. `SoundScanner` had the same offset problem (match start = frame × 20 ms):
     `FileTimeline` maps decoded time to file time with one anchor per gap (at most 4,096; past that the last anchor
     takes the newest offset, so memory stays fixed and times stay in order). Tests: `PcmReaderTest`
     `aGapBetweenTimestampsMovesTheWindowWithIt`, `everyBlockCarriesItsTimeInTheFile`,
     `hostileTimestampsOnlyMoveForwardAndStayBounded` (also seen failing with the backward and bound guards removed);
     `SoundScannerTest.aMatchAfterAGapInTheFilesTimestampsIsStoredAtItsTimeInTheFile` (12.9 s before, 34.9 s now),
     `decodedTimeMapsToFileTimeAcrossGapsInFixedMemory`; `SoundCaptureTest.afterAGapInTheFilesTimestampsTheCaptureIsWhereThePlayerWas`.
     `TestMkv.clusteredPcm` builds the gapped files.
  2. `SoundCapture` resolves the media path inside its `Dispatchers.IO` block (an unsafe path is still "not
     downloaded"). Test: `SoundCaptureTest.theFileIsLookedUpOffTheCallersThread`.
  3. `SoundScanner` builds the sounds' patches (FFT and log-mel) on the audio thread after the CPU clock starts; the
     stored sounds are still read from the database first. Test:
     `SoundScannerTest.soundsArePreparedOnTheAudioThreadInsideTheTimedPart` (a `buildPatch` seam records thread and order).
  4. `HostileBackupTest`: the unknown scan problem now sits over a finished download and a sound that exist, so
     'Gremlins' is the only thing wrong; `aSoundScanOverRowsThatExistIsAcceptedWithAProblemThisVersionKnows` restores
     the same rows with a known problem.
  5. Codex on #36: a show kept aside from a preview can have sounds (its episodes can be downloaded and marked), but
     the show page listed them only when subscribed, so they couldn't be seen or deleted. The list now shows either
     way; automatic downloads stay subscription-only. Test: `SoundTemplatesUiTest.aShowKeptAsideListsItsSoundsWithDeleteToo`
     (failed first: "Bell" never shown).
- Questions for owner: none.
- Dependencies: none added; no version catalog, Gradle or verification-metadata change.
- PR: #36.

### M2-S5 Ad skipping: modes and publisher ad chapters (2026-12-21)
Plan (written before the code; the session runs unattended in the owner's `/batch`). Read first: ROADMAP M2, SPEC §10,
M2.md's gate ("no skip removes real content without the owner noticing"). Every rule gets a test before its code.
1. Model (`:core:model`, `AdBreaks.kt`, tests first in `AdBreaksTest`):
   - `AdBreak` (start, end, `BreakCategory`: paid ad, cross-promo, creator appeal, intro/outro; `BreakSource`: chapter,
     sound template; confidence), `AdSkipMode` (Off, Skip button, Auto-skip), `AdSkipSettings` (the global default
     mode, Off, and one switch per category) and `AdSkipConfig` (one episode's mode and categories, resolved).
   - `AdChapterWords`: a small word list. A title marks a break only when the whole title is an ad phrase ("Ad",
     "Sponsor", "Ad break"), starts with one followed by a separator ("Sponsor: Acme", "Ad - Acme") or a "by" phrase
     ("Sponsored by Acme", "Brought to you by Acme"), or ends with one in brackets ("Acme (sponsor)"). Whole words,
     `Locale.ROOT`, so "Adventure", "Why ads ruin the web" and "Advertising history" are not breaks. Owner-editable later.
   - Explicit ad flags: none of the formats we read has one (the Podcasting 2.0 JSON chapters spec defines `startTime`,
     `title`, `img`, `url`, `toc`, `endTime`, `location`; ID3 CHAP and MP4 chapter tracks have no such field). Recorded
     as a deviation rather than invented.
   - `AdBreaks.fromChapters(chapters, lengthMs)`: every chapter (toc or not) whose title matches; its end is its own end,
     else the next chapter's start, else the episode's length; no length known and no end: no break. Each break must be
     10 s to 10 min, else it is ignored.
   - `AdBreaks.spans(breaks, categories)`: switched-on categories only; overlapping and adjacent breaks merge into one
     span while the span stays within 10 min (a hostile feed titling every chapter "Sponsor" can't skip a whole episode
     in one jump), and an auto-skip never chains into the next span (below).
   - New position-log cause `AdSkip` (Undo reuses `UndoSkip`).
2. Storage (`:core:data`, schema v12, tests first): `feed_settings.adSkipMode` (null = the global default);
   table `ad_skips` (episode, time, break start and end, category, source, auto or button, undone time), kept to
   1,000 rows, so Settings › Logs can list every skip and M2-S7's "this wasn't an ad" has rows to correct;
   `Migrations.V11_TO_V12`, the v11 seed checks the defaults after migrating, a v12 seed; the new enum columns join the
   restore checks (`SqliteFiles.enumColumns`), and reads tolerate unknown values. `FeedSettingsRepository.adSkipMode`,
   `AdSkipLogRepository` (`record`, `markUndone`, `list`). `AppSettings.adSkip` (default mode and category switches;
   default Off, with paid ads and cross-promos on and creator appeals and intros/outros off, since "Intro" chapters
   often hold real content), backed up with the other settings.
3. Engine (`:playback`, tests first in `AdSkipTest`, real ExoPlayer on `manualClock`):
   - `PlaybackStore.adSkip(id)` (the resolved mode and categories, live), `recordAdSkip`, `markAdSkipUndone`. The
     engine reads the stored chapters and the mode of the loaded and the next episode before they reach the player
     (no fetch for the next one), so a break at 0:00 is known when an episode starts.
   - Auto-skip: while playing, a position inside a span jumps to its end, logs `AdSkip`, records the skip and offers
     "Skipped 1:32 · Undo" (the same 10 s offer and serial as M2-S3; an ad skip replaces an intro Undo on offer; an ad
     skip inside an outro skip's move to the next episode keeps the outro's Undo, which undoes both).
   - A span that reaches the end of the episode, or the show's outro, ends the episode through the outro's path
     (played, out of Up Next, next one starts, the end-of-episode sleep timer stops there) and its Undo.
   - Seeking into a span (any seek, a chapter jump, a resume at a saved position, a chosen start) plays it; the next
     span still skips. A jump of our own that lands on the next span's start plays that one too (no chains).
     Chapters or a mode that arrive while the position is already inside a span don't jump either.
   - Undo returns to the span's start and switches that span off for this episode (kept per episode while the
     service runs); the played mark the jump's 98% check set is put back, in order with the other writes.
   - Skip button mode: `adBreak` (the span the position is in, when it isn't being auto-skipped and wasn't undone);
     `skipAdBreak(episodeId, startMs)` jumps with the same Undo, recorded as a button skip; a stale tap does nothing.
   - Scrubbing: our seek bar tells the session while a finger is on it (`setScrubbing`); no ad or outro skip then.
     It ends on release, and by itself after 30 s, so a lost signal can't switch skipping off.
   - Mode Off: no skip, no button, no record, whatever the chapters say; intro and outro skips work as before.
   - Session: the offer's kind Ad with the skipped length in the extras, the break in progress as its own extras and
     `PlaybackControls.adBreak` flow, own-UI-only commands `SKIP_AD_BREAK` and `SET_SCRUBBING`; `CommandMatrixTest`
     gains them in every state.
4. UI (`:app`): the show page gets an "Ad skipping" menu (Default, Off, Skip button, Auto-skip); Settings › Playback
   gets an "Ad skipping" section (default mode, four category switches); the seek bar draws hatched bands for the spans
   in an existing token (`warning`; SPEC's token table can't be edited here) when the mode isn't Off, and TalkBack hears
   how many breaks there are; "Skip ad" on the full player and the mini player while a break plays; the Undo bar says
   "Skipped 1:32"; Settings › Logs gains a "Skips" tab (episode, where, how long, category, source, auto or button,
   undone) and the label for `AdSkip`.
5. Tests listed per step, plus `RoomPlaybackStoreTest`, `PlayerViewModelTest`, `ShowViewModelTest`, Compose tests for
   the button, bands, menus and the Skips tab, and `AccessibilityAuditUiTest` cases. Then `./gradlew check`, PROGRESS,
   branch `m2-s5-ad-modes-chapters`, PR.
- Done: all five steps.
  - `:core:model`: `AdBreaks.kt` (`AdChapterWords`, `AdBreaks.fromChapters`/`spans`/`plan`/`spanAt`, the modes,
    settings and records); `PositionCause.AdSkip`.
  - `:core:data`: schema v12 (`feed_settings.adSkipMode`, table `ad_skips` with an index on `at`, `V11_TO_V12`);
    `FeedSettingsRepository.adSkipMode`/`adSkipModeNow`/`setAdSkipMode`; `LogRepository.addAdSkip`,
    `markAdSkipUndone`, `adSkips` (kept to 1,000 rows, no foreign key, so the record outlives an unsubscribe);
    `AppSettings.adSkip`, `setAdSkipDefaultMode`, `setAdSkipCategory` (one key per category); the three enum columns
    of `ad_skips` and `feed_settings.adSkipMode` join the restore checks.
  - `:playback`: the engine's ad-break section (`rememberAds`, `maybeSkipAd`, `skipAdBreak`, `setScrubbing`,
    `undoAd`, `adBreak` flow); a break that reaches the episode's end or its outro goes through `skipOutro`, whose
    Undo now also switches that break off and marks the record undone. "Landed" rule: the break holding the position
    of the last seek, resume, chosen start or jump of our own plays; an intro skip is ours and chooses nothing, so an
    intro skip into a pre-roll skips it. `RoomPlaybackStore.adSkip` (show mode, else the default, with the global
    categories), `recordAdSkip`, `markAdSkipUndone`. Session extras `ad_*` and `skip_skipped_ms`, commands
    `SKIP_AD_BREAK` and `SET_SCRUBBING` (own UI only), `PlaybackControls.adBreak`, `skipAdBreak`, `setScrubbing`.
  - `:app`: the show page's "Ad skipping: Default (Off)" menu; Settings › Playback › Ad skipping ("For every show",
    four category switches); hatched bands on the seek bar in the `warning` token, and TalkBack reads "Seek. 2 ad
    breaks marked on the seek bar"; "Skip ad" under the seek bar and in the mini player; "Skipped 1:32 · Undo";
    the seek bar reports a drag to the session (start, end, and end on leaving the screen); Settings › Logs › Skips
    (auto or button, where, category, undone time) and the "Skipped ad break" cause.
- Tests added:
  - `AdBreaksTest` (23): word-list positives and negatives ("Adventure time", "Why ads ruin the web", "Ad-free life",
    "AD 1066", "Introduction", "Patreon's new rules explained"), separators, "by" phrases, bracketed suffixes, a leading
    emoji; break ends (next chapter, own end, toc=false, 0:00, to the end, no length), 10 s and 10 min bounds,
    negative and unsorted chapters, 10,000 chapters; categories, merging, the 10 min cap on a merged span, half-open
    `spanAt`, mode Off plans nothing; the settings defaults.
  - `:core:data`: `AppSettingsTest` (defaults, persist, travel with a backup, an unknown stored mode reads Off);
    `LibraryRepositoriesTest` (a show's mode, null for the default, no show no row; the skip log newest first, the
    first Undo time kept, capped at 1,000, outlives an unsubscribe); the v11 `MigrationTest` seed checks the defaults
    after migrating and a v12 seed; `HostileBackupTest` refuses unknown values in the four new enum columns.
  - `AdSkipTest` (34, real ExoPlayer on `manualClock`): auto-skip, its log, record and offer; Undo back to the
    break's start, the break then plays for the episode; a stale second Undo; adjacent breaks in one jump; no chain of
    jumps; a break at 0:00 (playing, waiting paused, after an intro skip that lands in it, in the next episode after a
    natural end); a resume inside a break plays it; a break to the end (next starts; Undo brings the episode back
    unplayed and first in Up Next; the last episode stops; into the outro; the end-of-episode sleep timer); the 98%
    mark set by a jump and put back by Undo; breaks under 10 s or over 10 min ignored; seeks into, across and out of a
    break; chapter jump and skip back into one; chapters or a mode arriving inside a break; mode Off with ad chapters
    (no skip, no button, no record, intro and outro still work); Skip button mode's notice for the break's length;
    the button's skip, Undo and stale taps; the button while paused; scrubbing holds skips, ends by itself after 30 s,
    and holds the outro too; an intro skip and the pre-roll it lands in, made in one player callback (a waiting
    episode started, the next episode after a natural end), each logged with its own cause; chapters fetched in the
    first 5 s still skip a pre-roll, later ones let it play; a rewind after a pause back into a skipped break skips it
    again; a stream the player can't seek in gets no skip and no button. These and the session and client cases ran
    10 times in a row with the test JVM pinned to one busy core: all green.
  - `PlaybackServiceTest` (the Ad offer and the break round-trip through the extras; malformed ones are none),
    `SessionCallbackTest` (Skip ad and scrubbing from our screens only), `PlaybackClientTest` (the break arrives with
    the extras; Skip ad reaches the session), `RoomPlaybackStoreTest` (show mode or default with the categories,
    live; records and Undo), `CommandMatrixTest` (episode 1 now has an auto-skipped 11 s sponsor break; five new
    commands in every state).
  - `:app` (the show page's menu is covered through its screen in `AdSkipUiTest`, not a separate `ShowViewModelTest`):
    `PlayerViewModelTest` (bands by the same rule and length, none while off; Skip ad and scrubbing commands
    name the episode's break; another episode's break is no button); `AdSkipUiTest` (6, Compose: "Skipped 1:32"
    and Undo; the player's Skip ad and the bands' TalkBack count; the mini player's Skip ad; the show page's menu
    including back to Default; Settings' default mode and category switches; the Skips log with its Undo time);
    `AccessibilityAuditUiTest` `playerWithAdBreak` and `shellWithAdBreak` at 100% and 200%.
- Deviations from the spec, and why:
  - No chapter format we read has an ad flag (Podcasting 2.0 JSON chapters: `startTime`, `title`, `img`, `url`,
    `toc`, `endTime`, `location`; ID3 CHAP and MP4 chapter tracks have none), so breaks come from the word list
    only. Nothing was invented.
  - The skip log lives in `LogRepository` (`addAdSkip`, `markAdSkipUndone`, `adSkips`) beside the other logs,
    not in a separate `AdSkipLogRepository` as the plan said.
  - An ad skip at the start of the next episode during an outro skip's move offers no Undo of its own (like the
    intro): the outro's single Undo puts that episode's position back, switches that break off for it and marks its
    record undone (review fix; at first it only put the position back).
  - Undo goes to the break's start even when the skip happened later inside it (after a scrub hold ran out, say).
  - Undone breaks are remembered per episode (the last 50 episodes) while the service runs, not stored; the seek bar
    still bands a break the owner undid.
  - A break that ends the episode needs the player's own length, as the outro does; a length only the feed claims
    never ends an episode. No skip and no button in a stream the player can't seek in (Media3 would start it over).
  - Chapters are fetched when an episode loads (M2-S1), never ahead: on an episode's first play a pre-roll is skipped
    only if its chapters arrive within the first 5 s; after that, late chapters let the break play (no surprise jump).
  - A rewind after a long pause counts as ours, like an intro skip: rewinding into a break that was skipped skips it
    again (a second record and Undo), rather than playing the break's tail.
  - Our seeks' causes are now a queue: two seeks made in one player callback (intro, then the pre-roll it lands in)
    were both reported after the callback, and the second cause overwrote the first.
  - "Skip ad" is on our screens only: no notification, lock-screen or Android Auto button (added to "Later").
  - The bands use the existing `warning` token (SPEC's token table isn't edited by sessions).
  - Tests were written before each rule's code but, in Kotlin, first compile against the finished API. The landed
    rule was checked by breaking it on purpose (only our own jumps counted as landing): four seek tests failed.
- Manual checks for the owner (phone):
  - A pre-roll on an episode's first play is skipped only if its chapters arrive in the first 5 s (they are fetched as
    it starts); on a slow network it plays, with "Skip ad" shown in Auto-skip mode.
  - Few shows title their ad breaks as chapters. On one that does (a chapter list with "Sponsor" or "Ad"), set the
    show page's Ad skipping to "Skip automatically": playback jumps over the break, "Skipped m:ss · Undo" shows, and
    Undo goes back to the break's start and plays it. The seek bar shows the breaks as striped bands.
  - Set it to "Skip button": "Skip ad" appears under the seek bar and in the mini player during the break, and only
    then.
  - Drag the seek bar slowly across a band while playing: nothing jumps until you let go; letting go inside a break
    plays it.
  - Settings › Logs › Skips lists each skip, with "Undone at" after an Undo.
  - TalkBack on the seek bar says how many ad breaks are marked.
- Questions for owner: none.
- Dependencies: none added; no version catalog, Gradle or verification-metadata change.
- PR: #35.
- Review fixes (CodeRabbit, PR #35; each test written first and seen failing for the finding's reason):
  - Planning cost: `AdBreaks.fromChapters` finds each chapter's next distinct start in one backward pass (100,000
    chapters at one start took 7.8 s, now 0.2 s), and `AdBreaks.plan` plans nothing past `MAX_PLANNED_CHAPTERS`
    (1,000, the chapter parsers' and store's limit; rejected rather than cut, since a dropped chapter could stretch a
    break over real content); the engine logs why. Restore validation is unchanged. Tests: `AdBreaksTest`
    `oneHundredThousandChaptersAtOneStartStayQuick`, `equalStartsEndAtTheNextDistinctStart`,
    `planningRefusesMoreChaptersThanTheLimit`; `AdSkipTest.storedChaptersPastTheLimitPlanNoBreaks`.
  - Scrub hold: the seek bar watches its slider's press and drag, renews the session's hold every 10 s while a finger
    is on the bar (moving or still), ends a scrub with no finger and no release after 1 s, and ends it at once when
    the slider leaves the screen (CodeRabbit's unverified stale-hold note); the engine's 30 s limit stays for a lost
    signal. Tests: `AdSkipUiTest` `aDragHeldStillOnTheSeekBarRenewsTheScrubHoldUntilItLifts`,
    `aLongDragRenewsTheScrubHold`, `theSeekBarGoingAwayMidDragEndsTheScrubHold` (on the Compose test clock).
  - Export logs now has an "Ad skip log" section (time, episode, break, category, source, auto or button, record id,
    undone time) through the same capped, redacted writer. Tests: `LogExportTest` `theExportHoldsTheAdSkipLog`,
    `withTheLibraryClosedTheAdSkipLogSaysSo`, and the heading in the every-log test.
  - Outro Undo and the next episode's pre-roll: the pre-roll's `AdUndo` is kept in the outro's `OutroUndo`; its
    Undo (still the only offer) switches that break off for the next episode and marks its record undone, when it puts
    that episode back. Test: `AdSkipTest.undoingAnOutroSkipAlsoUndoesTheNextEpisodesPreRollSkip`.
  - CodeRabbit's two architecture notes and its unverified pre-roll note are under "Later".
  - CI on the review-fix commit failed `ChapterPlaybackTest.aChapterJumpWorksInEveryStateAndIsLoggedAsAChapterJump`
    (Playing: 13.2 s read after a jump to 12 s; M2-S1's test, on Media3's auto-advancing clock, not listed as flaky).
    The whole class now runs on `manualClock`, so nothing plays between the jump and the check.
  - Second CodeRabbit pass (on the first review-fix commit), each test seen failing first for the finding's reason:
    - Outro across a scrub hold: the tick stored the new position while the hold suppressed the outro check, so
      playback that passed the outro's start during a hold lost the skip for good. The engine now keeps the position
      of the last tick the hold didn't suppress and checks the crossing from it once the hold ends; any jump (the
      owner's scrub landing in the outro, which then plays) and loading another episode clear it. Ad breaks have no
      such gap (a break is skipped by where playback is, not by a crossing: one still playing when the hold ends is
      skipped then, one passed during the hold has played), so they are unchanged. Tests: `AdSkipTest`
      `theOutroCrossedDuringAScrubHoldIsSkippedOnceTheHoldEnds`, `aScrubReleasedInsideTheOutroPlaysIt`,
      `aScrubReleasedInsideTheOutroAfterPlaybackCrossedItDuringTheHoldPlaysIt`,
      `aBreakPassedDuringAScrubHoldIsNotSkippedAfterwards`.
    - An ending skip made inside a player callback (Play on an episode paused in its first seconds inside a break
      that runs into its outro, after Auto-skip was turned on there): Media3 reports the move to the next episode only
      after that callback, and `skipOutro`'s `finally` had already cleared `movingUndo` and `skippingOutro`, so
      the next episode's pre-roll replaced the ending skip's Undo. Both now stay until the move's transition is
      handled (`onTransition` ends the move; loading another episode ends a stale one); a move reported at once
      inside `seekTo` works as before. Test: `AdSkipTest.anEndingSkipMadeInsideAPlayerCallbackKeepsItsUndoOverTheNextPreRoll`.
    - A skip whose record can't be written (an exception, or no library) is still made and offered as before; its
      record is kept in memory (at most `MAX_UNRECORDED_AD_SKIPS`, 20, oldest dropped with a log line) and written,
      in order, by the next write of a skip record, an Undo or a position (every 10 s while playing, and on pause,
      seek and release); an Undo that comes first is written with it. A record written on a later try carries the
      time it was written (the repository stamps rows itself). Records still waiting when the process dies are lost.
      The "Later" line about this is gone. Tests: `AdSkipTest` `aSkipWhoseRecordFailsIsRecordedByALaterWriteWithItsUndo`,
      `failedSkipRecordsAreKeptUpToALimit`.

### M2-S4 Inbox on Home (2026-12-21)
Plan (written before the code; the session runs unattended in the owner's `/batch`). Owner (2026-12-20): no separate
Inbox; Home's New episodes is where episodes are triaged.
1. Storage (`:core:data`, tests first): schema v11, `episodes.dismissedAt` (null = not dismissed); `Migrations.V10_TO_V11`,
   the v10 seed checks nothing is dismissed after the migration, a v11 seed. A refresh never writes the column
   (`EpisodeFeedFields` leaves it out, as it does stars), so neither an updated item nor one that leaves the feed and
   comes back brings a dismissed episode back. It travels with backups as part of the database.
2. Rules (`:core:data`, tests first): `repos.newEpisodes` (`NewEpisodesRepository`):
   - `dismiss(id)` and `dismissAll(through)` return a `Dismissal` (its time and how many it took); `undo(dismissal)`
     puts back exactly those episodes. Each dismissal gets a time no other has (later than the newest stored), so
     Undo of one never touches another.
   - "Dismiss all" takes every episode in New episodes listed at or below the newest row the owner saw (by date, then
     id), so an episode that arrives while the owner taps is not dismissed unseen.
   - Dismissing touches nothing else: the episode stays in its show, played or unplayed as it was, with its position,
     queue place, star and download.
   - `episodes.latest` (Home's list, its only user) leaves dismissed episodes out. Started and played episodes stay
     in place, dimmed, until dismissed (M1 decision kept).
3. Home (`:app`, tests first):
   - `HomeViewModel.dismiss`, `dismissAll`, `undoDismiss` through the screen's `WriteGuard`, and a stream of dismissals
     for the Undo snackbar ("Episode dismissed" / "N episodes dismissed" · Undo) in the shell's snackbar host.
   - Each New episodes row: swipe left (end to start) to dismiss, swipe right (start to end) to add to the queue or
     take it out (the same toggle as the queue button elsewhere); the row snaps back after a queue swipe and stays in
     the list, marked as queued. (Changed while building: the swipe only adds; see Deviations.) Swipe backgrounds use theme tokens and name the action.
   - Matching buttons: a "More actions" menu on each row (Add to queue / Remove from queue, Dismiss), as the queue
     screen has, and the same two as TalkBack custom actions on the row, so nothing needs a swipe.
   - "Dismiss all" beside the New episodes heading while the list has rows, with Undo.
   - Compact rows show a queued mark (an icon and "In queue" in the date line) now that a swipe can queue.
4. Tests: `NewEpisodesRepositoryTest` (dismiss, Undo, Dismiss all and its Undo, its cutoff, unique times, nothing
   else touched, refresh never brings one back: updated item, item gone and back, kept-aside and other shows
   untouched); v10 and v11 `MigrationTest` seeds; `BackupRoundTripTest` (a dismissal survives backup and restore);
   `HomeViewModelTest` (dismissed rows leave and stay gone in a new view model, Undo, Dismiss all, a played row
   dismissable, a swipe-queued row stays marked queued); Compose `HomeTriageUiTest` (swipe left dismisses and the
   snackbar's Undo brings it back; swipe right queues and the row stays; the custom actions and the menu do both
   without swiping; Dismiss all with Undo); `AccessibilityAuditUiTest` Home case still passes with the new controls.
   Then `./gradlew check`, PROGRESS, branch `m2-s4-home-triage`, PR.
- Done: all four steps.
  - `:core:data`: schema v11 (`episodes.dismissedAt`, `V10_TO_V11`); `repos.newEpisodes` (`NewEpisodesRepository`:
    `list`, `dismiss`, `dismissAll(cutoff)`, `undo`, returning a `Dismissal` with its own time and count); Home's
    list (`EpisodeDao.observeLatest`, read through `repos.newEpisodes.list`; `episodes.latest` maps the same query and
    now has only test callers) leaves dismissed episodes out. A dismissal travels with backups as part of the database.
  - `:app`: `HomeViewModel.dismiss` (completes false when nothing was dismissed, so a swiped row comes back),
    `dismissAll`, `undoDismiss`, `dismissals`; on Home, each New episodes row swipes left to dismiss and right to add
    to the queue (it springs back and stays, marked "In queue" with an icon in its date line; a queued row doesn't swipe
    right), and has TalkBack custom actions and a "More actions" menu that dismiss and add to or remove from the queue, and "Dismiss all" sits beside the heading. The
    snackbar says "1 episode dismissed" / "N episodes dismissed" with Undo (longer for more than one). The empty list
    now says "Nothing new. Dismissed episodes are still on their show's page." New icon `ic_done` (Material Symbols
    `check`, in THIRD_PARTY).
- Tests added: `NewEpisodesRepositoryTest` (11: dismiss and Undo; nothing else touched (position, unplayed, queue,
  star, download); started and played listed until dismissed; dismissing twice or an unknown id; every dismissal its
  own time, so one Undo leaves another; Dismiss all's cutoff (an episode that arrives after the list was shown stays)
  and its exact Undo; Dismiss all beyond the loaded pages (70 episodes) and back; a kept-aside show untouched; nothing
  to dismiss; a hand-made backup holding the largest time; no refresh brings one back (edited and re-posted, gone and
  back, new GUID with the same file, host move)); the v10 and v11 `MigrationTest` seeds; `BackupRoundTripTest` (a
  dismissal survives backup, wipe and restore); `HomeViewModelTest` (5: a dismissal stays gone in a new view model and
  Undo puts it back in place; started and played rows dimmed until dismissed, keeping their marks; Dismiss all beyond
  the first page and its Undo; a queued row stays listed, marked; a failed dismissal is reported and keeps the row);
  `HomeTriageUiTest` (4, Compose: swipe left dismisses, Undo brings the row back displayed and swipeable again; swipe
  right queues and the row springs back marked "In queue", and a second swipe right leaves it queued; TalkBack actions
  and the menu do both without swiping; Dismiss all with Undo); `EpisodeRowLayoutUiTest` +1 (at 360 dp and the normal
  font size, Home's Play, Download and More actions stay beside the title, which keeps over 150 dp).
  `AccessibilityAuditUiTest.home` (labels, 48 dp targets, nothing clipped at 100% and 200%) covers the new button and
  the "In queue" mark (its library has queued episodes). `HomeTriageUiTest` and `HomeViewModelTest` passed 6 runs in a
  row with Gradle and the test JVM pinned to one core that a busy loop kept loaded.
- Deviations from the plan or the spec, and why:
  - Home rows gain a third button ("More actions") although the owner trimmed them to Play and Download for title
    room (2026-11-16): M2.md asks for buttons matching the swipes. It overlaps Download like Download overlaps Play, so
    the title loses about 36 dp; at large font sizes the buttons move under the title as before. Only Home's rows have
    it; the show page and other lists are unchanged.
  - The plan had swipe right toggle the queue; it only adds (M2.md: "the other to queue"), so no swipe takes an episode
    out of the queue without an Undo. A queued row doesn't swipe right; its menu and TalkBack action remove it.
  - "Dismiss all" takes every episode in New episodes from the top row on screen down, older pages not yet loaded
    included (the whole back catalogue of every subscribed show), so the list is empty afterwards. An episode stored
    after the list was drawn stays, whether newer or older than that row (review fix, below). A row that was on
    screen goes even if a refresh has since dated it above the top row; one not yet loaded that a refresh dated
    above the top row stays (second review fix, below).
  - Dismissing doesn't take an episode out of the queue, delete its download or stop auto-download from fetching a
    new one; it only leaves New episodes (M2.md: "stays in its show, unplayed, with its position").
  - A new dismissal replaces the snackbar, so Undo is offered for the latest one only (as for stars).
  - Tests were written before each rule's code but compile only once the API exists, so each first ran against
    finished code (as in earlier sessions). Three swipe rules were checked by breaking the code on purpose, and the
    named test failed each time: a saved swipe state, so the undone row came back swiped away
    (`swipingLeftDismissesAndUndoBringsTheRowBackReadyToSwipeAgain`); no spring-back after a queue swipe, and a swipe
    right that toggles (both `swipingRightQueuesAndTheRowStaysMarkedQueued`).
- Manual checks for the owner (phone):
  - Swipe a New episodes row left: it goes, "1 episode dismissed · Undo" shows; Undo brings it back in place. Swipe one
    right: it springs back with "In queue" and the queue icon; swiping it right again does nothing (its menu removes it).
  - Swipe right starting at the very left edge of the screen: Android's back gesture may take it; starting a little in
    should queue. Scroll Home quickly up and down: no row should be dismissed or queued by accident.
  - Pull to refresh, or wait for the next check: dismissed episodes don't come back. Open their show: they're there,
    unplayed or played as before, with their positions.
  - "Dismiss all", then Undo within the bar's time: everything is back. Then dismiss all for real and see new episodes
    arrive over the day ("triage Home for a day", M2.md).
  - TalkBack on: on a row, the actions menu (swipe up then right, or the TalkBack menu) offers "Add to queue" and
    "Dismiss"; the "More actions" button offers the same.
  - Titles on Home rows at your usual font size with the new button, and at 200%: still readable, nothing cut off.
- Review fixes (CodeRabbit, PR #34). Failed on the old code first, for the finding's reason:
  `dismissAllLeavesAnOlderEpisodeThatArrivedAfterTheListWasShown` (5 dismissed, not 4), the largest-time backup test
  (both dismissals got the same time) and the newer-episode half of the view-model test (the newer episode was
  dismissed). The other new tests (marked "added with the fix") first ran against the fixed code.
  - "Dismiss all" now uses the list the button was drawn with: `HomeUiState.dismissAllCutoff` is read while drawing
    and passed to `HomeViewModel.dismissAll(cutoff)`, not read from the live state at tap time. Test:
    `HomeViewModelTest.dismissAllTakesTheListTheButtonWasDrawnWithNotANewerOne` (a newer and an older episode
    arrive after drawing; both stay; the older one added with the fix). That the button reads the cutoff outside
    `onClick` is checked by eye only.
  - Its cutoff also holds the highest episode id stored when the list was read (ids only grow), taken in the same SQL
    statement as the list (`EpisodeDao.observeLatest`, `NewEpisodesRepository.list`), so an older episode stored
    after drawing isn't dismissed unseen; older pages that already existed are still covered. No schema change.
    Tests: `dismissAllLeavesAnOlderEpisodeThatArrivedAfterTheListWasShown`,
    `dismissAllStillTakesOlderEpisodesStoredBeforeTheListWasDrawnBeyondTheLoadedRows` and
    `anEmptyListHasNoDismissAllCutoff` (both added with the fix). Not covered: an episode that existed but wasn't listed when drawn (it came
    back to its feed, or its show was subscribed again, between drawing and the tap) can still be taken; Undo
    restores it.
  - A backup holding the largest dismissal time no longer makes dismissals share `now`: the next time is the first
    unused one from now on, found in the write's transaction. Tests: the largest-time backup test now dismisses twice
    and undoes one; `aHandMadeBackupHoldingTheLargestTimeAndNowStillGetsAnUnusedTime` (added with the fix).
  - "Later" now says a dismissed episode can be found and played on its show page but not put back in New episodes
    there.
  - Second round (CodeRabbit on cfba53b, `Daos.kt`): a refresh between drawing and the tap could give a drawn row a
    date above the top row's, and the boundary predicate then left it on screen. `DismissAllCutoff` now also carries
    `listedIds`, the ids of the rows read with the list; `HomeViewModel` trims them to the rows it draws (not the
    extra one read to tell whether more exist), and `NewEpisodesRepository.dismissAll` dismisses them by id
    (`EpisodeDao.dismissListed`, same eligibility: undismissed, in its feed, subscribed show) beside the unchanged
    boundary predicate for rows not loaded, in the same transaction and with the same time, so Undo takes both. The
    ids are only the rows paged in on Home; they go in batches of 500 to stay under SQLite's 999-variable limit on
    old Android versions. Failed on the old code first, for the finding's reason:
    `NewEpisodesRepositoryTest.dismissAllTakesADrawnRowThatARefreshRedatedAboveTheTopRow` (3 dismissed, not 4; the
    redated row is checked to keep its id, so the newest-id guard isn't the cause) and
    `HomeViewModelTest.dismissAllTakesADrawnRowThatARefreshRedatedAboveTheTopRow` (the redated row stayed listed).
    Added with the fix: `dismissAllTakesMoreDrawnRowsThanOneStatementHoldsAfterARefreshRedatedThemAll` (1,200 drawn
    rows, all redated, all taken and undone) and, in the existing Dismiss-all view-model test, a check that the
    cutoff names exactly the drawn rows. Not covered by design: a row never loaded that a refresh dates above the
    top row stays, as the owner never saw it.
- Questions for owner: none.
- Dependencies: none added; no version catalog, Gradle or verification-metadata change.
- PR: #34.

### M2-S3 Skip intro and outro (2026-12-21)
Plan (written before the code; the session runs unattended in the owner's `/batch`):
1. Rules (`:core:model`, tests first): `ShowSkips` (intro and outro seconds, each held to 0–300) and `SkipRules`:
   the intro's end is the place to start from, none when the intro is 0 or the windows overlap (intro + outro ≥ the
   length); the outro's start, none when the outro is 0, the length is unknown or the windows overlap. New position-log
   causes `SkipIntro`, `SkipOutro` and `UndoSkip` (the last one so the log shows an Undo; M2-S5's ad Undo reuses it),
   with labels in Settings › Logs.
2. Storage (`:core:data`): schema v10, `feed_settings` gains `skipIntroSeconds` and `skipOutroSeconds` (0 by
   default); `Migrations.V9_TO_V10`, the v9 seed checks the defaults, a v10 seed; `FeedSettingsRepository.skips/setSkips`
   (clamped on write and on read, since a restored backup can hold anything; a show that's gone is a no-op). The
   settings travel with backups as part of the database.
3. Engine (`:playback`, tests first, one test per rule; real ExoPlayer with fake media as in the other engine tests):
   - `PlaybackStore` gives each episode's show skips (`PlayableEpisode.skips`, read with the episode, and a live flow
     for the loaded episode's show); `markUnplayed` and `playedNow` for Undo.
   - Intro: an episode is "armed" when it is loaded at 0 (never at a saved position); the first time it starts
     playing (our load with Play, Play from any controller, the next episode starting after one ends) it jumps to
     the intro's end if still at 0. Any seek disarms it, so a seek to 0 never skips; a resume never does either.
     The overlap check uses the engine's length at that moment; with no length known the intro is still skipped.
   - Outro: while playing, crossing the outro's start ends the episode there, as if it had ended: played, out of
     Up Next, the next one starts (its own intro skip applies), and the "end of episode" sleep timer stops at that
     boundary as usual. Needs the player's own length (a feed's length alone never cuts audio) and uses the longer
     of the player's and the library's. A seek or resume that lands inside the outro plays it (only crossing it
     while playing skips). The last episode in Up Next ends there (paused at its end, as today).
   - Each skip is logged with its cause and offers Undo for 10 s (engine-owned: a serial number and an expiry on the
     engine's handler; cleared by a seek, another episode, or release). Undo of an intro skip goes back to 0:00.
     Undo of an outro skip (M2.md): the skipped episode comes back where the skip happened with its played mark as
     it was just before the skip (an episode past 98% was already marked played then and stays so) and its
     position, at the head of Up Next; the episode that had started goes back to the next place in Up Next at the
     position it had before; play or pause stays as it is. After Undo the outro isn't skipped again in that load.
     When an outro skip starts an episode whose intro is skipped too, the outro's Undo is the one offered (it
     undoes both).
   - Session: the offer goes into the session extras; an own-UI-only `UNDO_SKIP` command with the serial (a stale
     snackbar can't undo a newer skip). `CommandMatrixTest` gains Undo in every state.
4. UI (`:app`): the show page gets "Skip intro" and "Skip outro" menus (Off, 5 s … 5 min) beside Loudness; a
   shell-wide snackbar "Skipped intro · Undo" / "Skipped outro · Undo" shown exactly while the session offers it.
   `PlaybackControls` gains the offer as its own flow (so it doesn't start position polling) and `undoSkip`.
5. Tests listed per step above, plus `RoomPlaybackStoreTest` cases, `ShowViewModelTest` cases, a Compose test for
   the snackbar, and a session-extras round trip. Then `./gradlew check`, PROGRESS, branch, PR.
- Done: all five steps.
  - `:core:model`: `ShowSkips` (intro and outro seconds, each held to 0–300 s) and `SkipRules` (`introEnd`,
    `outroStart`); causes `SkipIntro`, `SkipOutro`, `UndoSkip`.
  - `:core:data`: schema v10 (`feed_settings.skipIntroSeconds`, `skipOutroSeconds`, 0 by default; `V9_TO_V10`);
    `FeedSettingsRepository.skips`, `skipsNow`, `setSkips` and `updateSkips` (one field changed in one
    transaction), held to range on write and on read.
  - `:playback`: `PlaybackStore.skips(id)` (a live flow of the episode's show's skips), `markUnplayed`, `playedNow`;
    the engine rules as planned (intro armed only when loaded at its start and skipped when it first starts playing;
    outro skipped only when crossed while playing and the player knows the length); `skipNotice` (the offer) and
    `undoSkip(serial)`; the offer in the session extras and an own-UI-only `UNDO_SKIP` command;
    `PlaybackControls.skipOffer` and `undoSkip`.
  - `:app`: the show page's "Skip intro" and "Skip outro" menus (Off, 5, 10, 15, 20, 30, 45 s, 1, 1 min 30 s, 2, 3,
    4, 5 min) beside Loudness; `SkipUndoBar` in the app shell ("Skipped intro" / "Skipped outro" with Undo, shown
    while the session offers it, on any screen); Settings › Logs labels for the three new causes.
- Tests added: `SkipRulesTest` (8); `SkipIntroOutroTest` (24, real ExoPlayer with fake media: intro on a start
  from the beginning, never on resume or after a seek to 0, only once playing, on the next episode after one ends,
  not on a next episode started before; the 10 s offer, a stale Undo, another episode ending the offer, overlapping
  windows, no outro for an unknown length or a length only the feed claims, outro to the next episode, the last
  episode ending at its outro, a seek into the outro playing it, the end-of-episode sleep timer stopping at the
  outro; outro Undo bringing the episode back with its position, mark and Up Next place, the started episode keeping
  its earlier position, past 98% staying played, no Undo after 10 s, Undo on the last episode, outro into an intro
  skip offering the outro's Undo); `LibraryRepositoriesTest` (2); the v9 and v10 `MigrationTest` seeds;
  `RoomPlaybackStoreTest` (2); `PlaybackServiceTest`, `SessionCallbackTest`, `PlaybackClientTest` (1 each: the
  offer round-trips through the session extras, only our screens can Undo, the client sees the offer and sends
  Undo); `CommandMatrixTest` gains Undo and a stale Undo in every state; `ShowViewModelTest` (1);
  `SkipUiTest` (2, Compose: the bar shows and goes with the offer and Undo names it; the show page's menus store
  the skips). `StarUiTest` and `PullToRefreshUiTest` now scroll to, or wait for, what the two new menus pushed
  below the fold of their small test screen.
- Deviations from the plan or the spec, and why:
  - An owner seek does not end the Undo offer (the plan said it would): the spec says the snackbar offers Undo
    "for 10 s", and a seek right after a skip (to hear what was skipped, say) is when Undo is most wanted. The offer
    ends after 10 s, when another episode loads, or on release; the serial keeps a stale tap from undoing a newer
    skip.
  - The skips come as a live flow per episode (`PlaybackStore.skips(id)`) for the loaded and next episodes, not as a
    field read with the episode, so a change on the show page applies to the episode already playing.
  - Undo of an outro skip keeps play or pause as it is, except: on the last episode in Up Next (which the skip left
    paused at its end) it plays on if it was playing before the skip; when the end-of-episode sleep timer stopped
    at the outro, it stays paused and the timer stays off.
  - Un-marking played on Undo writes no episode action, as the app's own "mark unplayed" does today.
  - The extra cause `UndoSkip` (not in the spec) makes an Undo visible in the position log; M2-S5's ad Undo can reuse it.
  - Undo is offered only in the app (the snackbar), not as a notification, Android Auto or widget button. Added to "Later".
  - Tests were written before each rule's code, but in Kotlin they compile only once the API exists, so each first
    ran against finished code (as in earlier sessions). Three rules were checked by breaking the code on purpose
    (seek not disarming the intro, outro without the player's length, saves of the started episode not held during
    Undo): the tests failed each time.
- Manual checks for the owner (phone):
  - On one show, set Skip intro to 30 s and Skip outro to 1 min. Play a new episode from its start: it starts at
    0:30, and "Skipped intro · Undo" shows for about 10 s; Undo goes back to 0:00.
  - Resume an episode you've started, or seek back to 0:00: no intro skip.
  - Let an episode play into its last minute: it ends there and the next one in Up Next starts (its intro skipped if
    its show has one). Undo brings the first back where it was, unplayed if it was before, first in Up Next, and the
    second goes back to second at its old position.
  - With the "end of episode" sleep timer on, playback stops at the outro.
  - Bluetooth or car controls during a skip: playback keeps going as expected and the notification follows.
  - The show page with its three menus (Loudness, Skip intro, Skip outro): the first episodes should still show on the
    first screen on the phone (the small Robolectric test screen needed a scroll).
- Questions for owner: none.
- Dependencies: none added; no version catalog, Gradle or verification-metadata change.
- PR: #33.
- Review fixes (Codex and CodeRabbit on #33, 2026-12-21). Each has a test in `SkipIntroOutroTest` that failed for the
  finding's reason before the fix:
  1. Undo of an outro skip reloads at the skip position the player reached, not held to the feed's length (a file
     longer than its feed says): `undoOfAnOutroSkipPastTheFeedsLengthGoesBackToTheSkip`.
  2. A Pause while Undo reloads the episode wins (the Pause count is taken when Undo is tapped):
     `aPauseWhileUndoReloadsTheEpisodeWins`.
  3. Only a start at exactly 0:00 arms the intro skip; a saved 500 ms is a resume, on load and on the move to the
     next episode. The 1 s tolerance stays only for a play callback that comes a moment late:
     `aSavedPositionJustPastTheStartIsAResume`, `aNextEpisodeSavedJustPastItsStartResumes`.
  4. Undo puts back the started episode's played mark with its position (it can cross 98% within the 10 s):
     `undoPutsBackTheStartedEpisodesPlayedMarkToo`.
  5. A controller's seek to an explicit position in another item (`seekTo(index, 0)`) plays that episode's intro;
     the move to an item's default position still skips a never-started episode's intro:
     `aControllersSeekToTheStartOfTheNextEpisodePlaysItsIntro`, plus
     `aControllersMoveToTheNextEpisodeWithoutAPositionStillSkipsItsIntro` (passed before too; guards that path).
  6. CodeRabbit's second pass on these fixes: while Undo waits for its writes, the started episode's 98% mark is
     held too, so it can't land after Undo put back its position and unplayed mark:
     `theStartedEpisodeCrossingNinetyEightPercentWhileUndoWaitsStaysUnplayed`.
  - Manual check for the owner: from a watch or car, "play from the start" of the next item plays its intro.
- Test fixes (CI run 50800502131 failed although `check` passed here):
  - `SkipIntroOutroTest` (3 tests) and `LoudnessStartTest` used Media3's auto-advancing fake clock, which the player's
    thread moves on by itself, in real time, while the test thread checks. In one `idle()` the main looper kept
    running the engine's ticks as the player's thread posted them, so seconds of playback could pass before a check
    (the 10 s Undo offer expired; positions left their windows). In `LoudnessStartTest`, Media3's wake and Wi-Fi
    lock managers post a message 1 s ahead; when the clock jumped to it, it moved Robolectric's clock too and the
    engine's 500 ms wait for the gain (a coroutine timeout) ran out before the check. Both now use a clock that moves
    only when the test moves it (`manualClock`, `advanceClockUntil`, `Harness.advanceUntil`), and the skip tests
    check exact positions instead of 4 s drift windows. Reproduced here only with the test JVM pinned to one busy
    core: 4 of 10 runs failed before, 0 of 12 after.
  - `ShareIntoAppUiTest` (red on main since 2026-12-21): the list importer's state waited for a library query
    before showing the shared text it already held; fixed in `ListImportViewModel` with a unit test (own commit).

### M2-S2 Decoded audio and loudness (2026-12-21)
Plan (written before the code; the session runs unattended in the owner's `/batch`):
0. Spike first, findings written here before building on them: can Media3 1.11.1's allowlisted artifacts decode a
   downloaded file offline into PCM (no Transformer, nothing outside SPEC §2)? Measure what this machine can
   measure, labelled as such: Media3 extractor throughput, the loudness meter and the 16 kHz resampler as × real
   time on the JVM. There is no phone and no emulator (no AVD exists; none is created), and Robolectric's
   `MediaCodec` is a stand-in, so codec speed is left to the owner's phone (Developer screen shows decode time).
1. Rules (`:core:model`, tests first): `LoudnessGain` (target −16 LUFS; gain = target − measured + show
   offset, at most +10 dB, at least −20 dB; mono files count 3 dB louder, since a phone plays them on both
   channels; no gain for a missing, non-finite or absurd measurement, for a show set to Off, or with the global
   switch off) and `LoudnessProblem` (why a measurement failed).
2. Meter and resampler (`:core:jobs` `audio/`, Android-free files, plain JUnit tests first): `LoudnessMeter`,
   ITU-R BS.1770-4 integrated loudness with EBU R128 gating (K-weighting derived for each sample rate, 400 ms
   blocks with 75% overlap, −70 LUFS absolute and −10 LU relative gates, channel weights, LFE left out; all
   blocks gated out gives "no value", never −∞), plus the sample peak; `MonoResampler` (downmix and windowed-sinc
   low-pass to 16 kHz mono, for M2-S6). Reference signals: stereo and mono 1 kHz sines at known levels (48 kHz,
   44.1 kHz, 22.05 kHz), EBU Tech 3341-style gating sequences, gated silence, opposite-phase stereo; ±0.5 LU.
3. `PcmReader` (`:core:jobs` `audio/`): Media3's JVM extractors driven directly (as `AudioProbe` does), the audio
   track's samples fed to a small decoder seam: `audio/raw` (WAV and friends) converted in Kotlin, everything
   else through Media3's `MediaCodecUtil` + `SynchronousMediaCodecAdapter` (platform codecs). Float PCM in the
   source's channels and rate (taken from the codec's output format, which may change mid-stream), delivered in
   blocks to a sink; a 16 kHz mono tap. Limits: bytes read, one sample's size, decoded duration, wall time,
   cancellation; memory bounded by fixed blocks. Every failure, including codec exceptions, out-of-memory and stack
   overflow, is a typed `PcmResult`. Tests: WAV end to end (8/16/24/32-bit, float, mono, stereo, 5.1) into the
   meter; the codec path against Robolectric's shadow codec (plumbing only: end of stream, format, limits);
   huge, truncated, wrong-codec (no decoder), random, empty and missing files; time and duration limits.
4. Storage (`:core:data`): schema v9, table `loudness` (one row per finished download: the download it measured
   (`completedAt`), integrated LUFS or null, peak, channels, rate, duration, decode time, peak heap, decoder name,
   problem, when), gone with the download; `feed_settings` gains `loudnessOff` and `loudnessOffsetDb`; global
   `AppSettings.levelLoudness` (on by default, backed up). Migration 8→9, a v9 seed, the new enum column in the
   restore checks, `LoudnessRepository` (stores a result only if the download is still the same finished one).
5. Measuring (`:core:jobs`): `LoudnessMeasurer` + `LoudnessWorker`, one unique chain (one file at a time), queued
   when a download completes and by a catch-up pass at start-up and with housekeeping (downloads finished before
   this version, or re-downloaded). Low priority: battery not low, background thread priority. WorkManager can only
   require charging or idle, not prefer it, and requiring it would leave an episode played right after its download
   without gain, so neither is required (recorded as a deviation). No per-episode lock held while decoding.
6. Playback (`:playback`, tests first): `LoudnessProcessor`, a Media3 `AudioProcessor` in the ExoPlayer sink
   (`buildAudioSink` override), always active on 16-bit and float PCM: gain ramped over 50 ms (so switching off
   mid-episode is smooth and needs no flush), a peak limiter (−1 dBFS ceiling, instant attack, 150 ms release,
   channels linked) whenever the gain is above 0 dB. The gain follows the item whose samples it is processing
   (`onFlush(StreamMetadata)`: period → item → `ItemSource`), not the engine's transition callback, which comes
   late; only file items get gain, streams and part-downloads none. The engine keeps a thread-safe table of gains
   for the loaded and next episodes from `PlaybackStore.loudnessGainDb` (measurement × show setting × switch).
   Tests: gain applied and capped, never clips, ramps, switches off cleanly mid-episode; a two-item playlist
   switches gain at the item boundary.
7. UI (`:app`): Settings › Playback "Level loudness" switch; the show page's Loudness choice (Off, −6, −3, 0,
   +3, +6 dB); Developer screen: per download, measured loudness, peak, decode time and speed, peak heap, decoder,
   or why it failed.

- Spike findings (step 0; measured on this machine, not a phone: JVM in the Robolectric test JVM, HotSpot, xps17
  with 16 cores; opt-in `PcmSpikeTest`, `PODPLAYER_SPIKE=1 ./gradlew :core:jobs:testDebugUnitTest --tests '*PcmSpikeTest'`):
  - Media3 1.11.1's allowlisted `media3-exoplayer` is enough: its JVM extractors (driven directly, as `AudioProbe`)
    plus `MediaCodecUtil` and `SynchronousMediaCodecAdapter` (platform codecs) decode a file offline. No Transformer
    and nothing outside SPEC §2 is needed, and the choice doesn't depend on the phone's numbers.
  - Extractor alone, a 1 h synthetic 128 kbit/s MP3: about 15,000 to 22,000× real time (0.16 to 0.24 s).
  - WAV read + BS.1770 meter + 16 kHz mono tap, 10 min of 44.1 kHz stereo: about 330× (1.8 s); without the tap about
    810× (0.74 s); the meter alone about 1,300×; the resampler alone about 620× (a first direct-sinc version ran at
    49×, so it became a polyphase filter bank).
  - Not measured: the platform codec's own speed. Robolectric's `MediaCodec` is a stand-in and there is no emulator
    (no AVD exists; none was created). The 50× target is the owner's phone check (Developer screen). Peak heap is
    approximate (the app's heap after GC noise; a codec's memory is in its own process).
- Done: all seven steps after the spike.
  - `:core:model`: `LoudnessGain` (target −16 LUFS, +10/−20 dB caps, mono +3 dB, show offset ±6 dB, no gain when
    off, unmeasured or absurd), `LoudnessMeasurement`, `ShowLoudness`, `DecodeProblem` (the plan called it
    `LoudnessProblem`; it says why decoding failed, which M2-S6 will reuse).
  - `:core:jobs` `audio/`: `LoudnessMeter` (BS.1770-4, EBU R128 gating, exact energies in 0.01 LU bins, K-weighting
    for any rate from 4 to 384 kHz, up to 8 channels, LFE 0 and surrounds 1.41), `MonoResampler` (Kaiser-windowed
    sinc, polyphase, any rate to 16 kHz mono), `PcmReader` (extractors driven directly; first audio track; `audio/raw`
    in Kotlin for all eight Media3 PCM encodings, everything else through the platform codec; output format taken
    from the codec; float blocks of 4,096 frames to a sink; limits: 2 GiB read, 1 MiB per sample, 12 h decoded,
    20 min wall time, 10 s without progress, cancellation; out-of-memory, stack overflow and every codec exception
    become a typed `PcmResult.Failed`; a damaged tail after some audio ends the input), `MonoTap` (the 16 kHz stream
    for M2-S6), `LoudnessMeasurer` and `LoudnessWorker` (one unique chain, battery not low, background thread
    priority; queued after each finished download, by a catch-up pass at start-up and with housekeeping). The log
    line names the episode id, LUFS, time and × real time, never a path or address.
  - `:core:data`: schema v9 (`loudness`, one row per finished download, cascading with it; `feed_settings`
    `loudnessOff`, `loudnessOffsetDb`), `Migrations.V8_TO_V9`, `LoudnessRepository` (stores a result only while that
    very download is the finished one), `FeedSettingsRepository.loudness/setLoudness`, `AppSettings.levelLoudness`
    (on by default, travels with a backup), `DecodeProblem` in the restore checks.
  - `:playback`: `LoudnessProcessor` in the sink (`NoImageRenderersFactory.buildAudioSink`, Media3's own
    `DefaultAudioSink` plus our processor), always active on 16-bit and float PCM; 50 ms linear ramp on any change;
    limiter at −1 dBFS (instant attack, 150 ms release, channels linked) while the gain is above 0 dB. The gain
    follows the episode whose samples are processed: the sink's `onFlush(StreamMetadata)` names the period, hence
    the item and its `ItemSource`; a new episode starts at its own gain, a seek keeps it. Only file items get gain.
    `LoudnessGains` (thread-safe table) is kept by the engine for every episode in the player from
    `PlaybackStore.loudnessGainDb` (`RoomPlaybackStore`: measurement × show setting × switch, live).
  - `:app`: Settings › Playback "Level loudness" switch; the show page's "Loudness" menu (Off, −6, −3, Normal, +3,
    +6 dB) beside its speed; Developer screen "Loudness measurements" (per download: LUFS and sample peak or why it
    failed, decoded length, decode time, × real time, decoder name, channels, rate, peak heap) and a "Measure waiting
    downloads now" button.
- Tests added: `LoudnessGainTest` (7); `LoudnessMeterTest` (13: the 48 kHz K-weighting coefficients against
  the standard's, a −23 dBFS stereo 1 kHz sine at −23 LUFS, other sample rates, mono, opposite-phase stereo, the
  relative and absolute gates, all silence giving no value, 5.1 weights with LFE left out, the sample peak, a format
  change mid-file, non-finite and huge samples, absurd formats refused; ±0.5 LU or tighter); `MonoResamplerTest` (5, including 44,099 Hz on the
  interpolated path); `PcmReaderTest` (17: WAV end to end in all encodings, 5.1, through the meter to −23 LUFS, the
  16 kHz tap, MP3 through a shadow codec, no decoder for ADTS AAC, a codec that throws, junk, empty, missing, PNG,
  absurd and truncated headers, truncated MP3, each limit, cancellation, stats); `LoudnessMeasurerTest` (6);
  `LoudnessWorkerTest` (3); `LoudnessRepositoryTest` (11); the v8 and v9 `MigrationTest` seeds; a
  `HostileBackupTest` case (unknown problem name refused); an `AppSettingsTest` case; `LoudnessProcessorTest` (10:
  gain applied from the first sample, streams and unmeasured episodes untouched, limiter keeps a +10 dB sine under
  −1 dBFS and releases, float output, ramp bounded per sample, switching off mid-episode ramps back to the exact
  input with no flush, next episode at its own gain, seek keeps it, other encodings bypassed);
  `LoudnessBoundaryTest` (3: a real ExoPlayer with the production sink names episode 2 exactly after episode 1's
  44,100th frame for WAV, and after its 46,080th decoded frame for MP3 through a shadow codec; a stream after a
  download gets none); `LoudnessEngineTest` (3); a `RoomPlaybackStoreTest` case; `SettingsViewModelTest` and
  `ShowViewModelTest` cases; `LoudnessStatsPanelTest` (2, debug).
- Deviations from the spec, and why:
  - The worker requires only "battery not low", not charging or idle: WorkManager can only require those, not prefer
    them, and requiring them would leave an episode played soon after its download without gain. It runs at
    background thread priority, one file at a time.
  - Target −16 LUFS (common for podcasts on phones; M2.md names no number); mono files count 3 dB louder because a
    phone plays them on both channels. Both are constants in `LoudnessGain`.
  - Gain cut is capped at −20 dB as well as boost at +10 dB, so a broken measurement can't silence an episode.
  - The codec path ran only against Robolectric's stand-in codec (plumbing: formats, end of stream, failures,
    limits). Real decode speed and real codec output are the owner's phone check.
  - Tests were written before each step's code, but in Kotlin they compile only once the API exists, so each first
    ran against finished code (as in earlier sessions).
  - Episodes without a measurement (not downloaded yet, still waiting, or failed) play without gain; "on by default
    once measured" is read as the switch being on by default.
  - No accessibility-audit case was added: the switch reuses Settings' `SwitchSetting` and the Loudness menu is the
    same control as the speed menu beside it.
- Manual checks for the owner (phone):
  - Download a long episode, then open the Developer screen: its row should show LUFS and at least 50× real time,
    with heap peak in the tens of MiB at most. Note the decoder name (`c2.android.*` or a vendor codec).
  - The "done when": three shows recorded at clearly different levels, downloaded, played one after another, sound
    about equally loud; listen at the join between two queued downloads with different gains (no jump, no click).
  - Settings › Playback › Level loudness off while playing: the level glides back within a moment, no click.
  - A show's Loudness set to +6 dB on a loud show: no clipping or pumping you notice; Off: plays as before.
  - A streamed episode sounds exactly as before.
- Questions for owner: none.
- Dependencies: none added; no version catalog, Gradle or verification-metadata change. `:core:jobs` already had
  `media3-exoplayer`; `:playback` tests use the existing `media3-test-utils-robolectric` (`ShadowMediaCodecConfig`).
- PR: #32.
- Review fixes (CodeRabbit on #32). Each reproduction was seen failing first, on the unfixed code; for the test-only
  findings the strengthened tests were seen failing with the code broken on purpose (PCM swallowed at unity: the new
  output-size checks fail; ramp replaced by a jump: the boundary checks fail; meter bins cleared on a format change:
  the two-level test fails), then the code was put back. Three new tests are guards that passed before the fix too:
  `aLacedMatroskaBlockIsReadWhole`, `theLimiterStillHoldsTheCeilingWhileTheBoostRampsDown`,
  `aGainThatNeverComesHoldsPlaybackUpOnlyBriefly`.
  - `PcmReader`: one extractor read can commit many samples (a laced Matroska block), so the queue's limits are now
    hard limits checked before each sample is copied (`PcmLimits.maxQueuedBytes` 8 MiB, `maxQueuedSamples` 1,024;
    reading still pauses at 4 MiB or 64 samples, as before): over them is `TooLarge`. Sniffing rethrows our own
    limits (`Stop`), so a byte limit hit while sniffing is `TooLarge`, not `Unrecognized`.
  - `MediaCodecPcmDecoder.drain`: the PCM callback runs outside the codec guard, so the reader's `TooLong` (and
    `Cancelled`) from compressed audio is no longer reported as `DecoderFailed`.
  - `LoudnessProcessor`: a gain change folds the limiter's hold into the gain before the 50 ms ramp, and once not
    boosting the limiter lets go within one ramp, so switching off while the limiter holds leaves the sound untouched
    once the ramp ends (a loud peak during the ramp itself can engage the limiter again; it then lets go within one
    more ramp, 50 ms, instead of 150 ms); while ramping towards a boost the −1 dBFS ceiling still holds.
  - `PlaybackEngine`: waits for the episode's first gain before a downloaded file reaches the player, in `load` and
    in the items handed to controllers (`resumptionItems`, `itemsStartingWith`), at most `LOUDNESS_WAIT_MS`
    (500 ms; after that it plays and the gain follows), so a measured download is at its gain from its first sample.
    Items a controller adds (`itemsFor`) go after the playing one, by which time the engine's collector has them.
  - Developer screen: "Measure waiting downloads now" passes the launch's cancellation as the stop signal, so leaving
    the screen stops the decode and frees the measurer for the worker.
  - Tests: `PcmReaderTest` +4 (laced Matroska read whole; one read can't pass the byte or sample-count limit; MP3
    duration limit is `TooLong`; byte limit while sniffing), with a `TestMkv` builder; `LoudnessProcessorTest` +2
    (switch-off while the limiter holds is exact after the ramp; ceiling holds while a boost ramps down), output
    sizes asserted in `run16`/`runFloat`, the ramp checked across the buffer boundary both ways;
    `LoudnessStartTest` (2: real ExoPlayer, delayed first gain gives boosted first PCM and no prepare before it; a
    gain that never comes delays playback only by the bound); `LoudnessEngineTest` +2 (resumption and a controller's
    choice hand their items over only once the gain is in the table); `LoudnessMeterTest` format change at −20 and
    −26 LUFS against their energy mean; `MeasureLoudnessNowTest` (debug).

### M2-S1 Chapters (2026-12-21)
Plan (written before the code; the session runs unattended in the owner's `/batch`):
1. Model (`:core:model`): `Chapter` (start, optional end, title, link, `toc`), `ChapterSource` (Feed, File), pure
   helpers for the current, next and previous chapter, the list (toc chapters only) and the marks (inside the
   episode's length), and the position-log cause `Chapter`.
2. Rules and the JSON parser (`:core:feed`, `chapters/`): limits (5 MB, 1,000 entries, 2 s, titles 200 characters,
   links 2,048); one normaliser for both sources (negative, non-finite and past-the-end starts dropped at use, sorted,
   the first of equal starts kept, an end kept only after its start, titles cleaned of control and bidi characters
   and capped, only `http`/`https` links through `UrlPolicy`); `ChaptersJson.parse` over kotlinx-serialization's
   JSON tree (allowlisted, already in the catalog). Over a limit: rejected, the last good chapters kept.
3. Storage (`:core:data`): schema v8 with `chapters` (episode, source, index: start, end, title, link, toc) and
   `chapter_sources` (episode, source: address fetched, validators, the download it was read from, last attempt,
   last success, problem, chosen). Migration 7→8 and a v8 seed; `ChapterRepository` stores a result and records
   the choice (feed chapters win over file chapters) in `chosen` and the app log. New enum columns join the
   backup checks.
4. File chapters (`:core:jobs`, `chapters/FileChapterReader`): Media3's JVM extractors (as `AudioProbe`, artwork
   off) read up to the first audio sample; Media3 1.11.1 puts ID3 `CHAP` frames, MP4 QuickTime chapter tracks and
   Nero `chpl` chapters in the audio format's metadata as `Chapter` entries (checked in the 1.11.1 classes); `CTOC`
   decides `toc`. Limits: an ID3 tag size check before the extractor allocates it, bytes read, 10 s, out-of-memory
   caught; same normaliser.
5. Loading (`:core:jobs`, `chapters/ChapterLoader`, `Jobs.chapters`): `ensure(episode)` runs when the episode page
   opens, when the player loads an episode and when its download finishes; one at a time per episode, never in
   bulk. Feed chapters through `NetGate.fetch` (`BodyLimit.CHAPTERS`, the feed's approved host), conditional GET
   with the stored validators, checked again at most every 7 days (1 hour after a network failure); file chapters
   read once per finished download and dropped when the download is gone.
6. Playback (`:playback`): `PlaybackStore.chapters`/`loadChapters`; the engine follows the loaded episode's
   chapters; `jumpToChapter`, `nextChapter`, `previousChapter` (custom commands from our screens) valid in every
   player state and logged with cause `Chapter`; `PodPlayer.getMediaMetadata()` carries the current chapter's
   title, so the notification and lock screen show it, without replacing the item (no audio glitch).
7. Player screen (`:app`): the current chapter under the episode title, marks on the seek bar, previous/next
   chapter buttons when the episode has chapters, a Chapters sheet (toc chapters, the current one marked, tap to
   jump). A chapter's image is not shown (the episode artwork stays; "Later").
8. Tests first for each step: a chapters corpus in `:core:testing` with a test per file and a Jazzer target
   (`fuzzChapters`, replayed by `check`); rules tests (empty, overlong, unsorted, overlapping, negative and
   past-the-end times, 10,000 entries, hostile links and titles); the v8 migration seed; the choice rule; ID3 and
   MP4 fixtures built in code; the loader against MockWebServer (no bulk fetch, validators, limits, failure keeps
   the last good copy); chapter jumps in idle, buffering, playing, paused, ended and error with cause `Chapter`,
   plus the command matrix; the session metadata; the player view model and screen.

- Done: all eight steps, as planned.
  - `:core:model`: `Chapter`, `ChapterSource`, `ChapterProblem`, `ChapterList` (listed, current, next, previous
    with a 3 s "restart this chapter first" rule, seek-bar marks), position-log cause `Chapter` (Settings › Logs
    shows it).
  - `:core:feed`: `ChapterRules` (one normaliser for both sources) and `ChaptersJson`. Before building the JSON tree a
    scan outside strings counts nesting depth (32) and structural tokens (100,000), so a 5 MB `[[[[` or a million
    `{}` is refused without being built; the tree is kotlinx-serialization's, catching its exceptions and stack
    overflow. Over a limit: `TooLarge`, `TooMany`, `Malformed` or `TooSlow`.
  - `:core:data`: schema v8 (`chapters`, `chapter_sources`, both cascading with their episode), `Migrations.V7_TO_V8`,
    `ChapterRepository` (store a read, "not modified", a failure that keeps the last good chapters and, for the same
    address, the validators; drop a source; the choice recorded in `chosen` on every write); the three new enum
    columns are in the restore checks.
  - `:core:jobs`: `FileChapterReader` (Media3 `DefaultExtractorsFactory`, artwork off, reads until the first audio
    sample; ID3 tag size checked from its header before any extractor runs (16 MiB), 64 MiB read and 10 s limits,
    out-of-memory and runtime failures caught; `CTOC` reachable from the root table, through nested tables and
    loops, decides `toc`; `TIT2` title, the first URL link frame as link), `ChapterLoader` (`Jobs.chapters`): `ensure` (feed file
    when due, then the download's chapters if that download wasn't read yet) and `afterDownload` (file only, from
    `DownloadRunner`'s new `onComplete`). A change of choice goes to the app log ("Episode 12 now uses 8 chapters
    from the feed's chapters file"), never an address.
  - `:playback`: `PlaybackStore.chapters`/`loadChapters` (default no-ops), the engine follows the loaded episode's
    chapters and loads them when it loads (never the preloaded next one's); `jumpToChapter`/`nextChapter`/
    `previousChapter` name the episode and are ignored unless it is loaded; custom commands `JUMP_TO_CHAPTER`,
    `NEXT_CHAPTER`, `PREVIOUS_CHAPTER` (own UI only, like the others). A car's or headset's next/previous stay skips.
  - Session metadata (checked in the media3-session 1.11.1 classes: the notification reads `player.getMediaMetadata()`
    title and artist; the platform session's metadata comes from the same call, title/displayTitle and
    subtitle/artist): `PodPlayer.getMediaMetadata()` returns the item's metadata with artist and subtitle set to the
    current chapter's title, and a chapter change is sent to the session's listeners as `onMediaMetadataChanged`.
    The media item is untouched (no reload, no glitch), so our screens, which read the item, keep the show's name.
  - `:app`: the current chapter under the show's name, chapter marks cut into the seek bar's track (background
    token), previous/next chapter buttons and a Chapters button beside the sleep timer, only when the episode has
    chapters; the Chapters sheet lists toc chapters with start time and title ("Chapter 3" when untitled), current
    one selected, tap to jump. Opening an episode's page loads its chapters (process scope).
- Tests added: `ChapterListTest`, `ChapterRulesTest`, `ChaptersJsonTest`, `HostileChaptersCorpusTest` (one test per
  corpus file in `core/testing/.../corpus/chapters/`, plus 10,000 entries, 5 MB of `0,` and of `{}` under 2 s and
  64 MiB of heap, 100,000-deep nesting, the time limit), the Jazzer target `ChaptersParserFuzzTest`
  (`./gradlew :core:feed:fuzzChapters`; seeds replayed by `check`; CI's `:core:feed:fuzz` step fuzzes it 60 s), `FileChapterReaderTest` (ID3
  v2.4 tags with TIT2, WXXX, APIC, CTOC built in code; an M4A with a QuickTime chapter track and one with Nero
  `chpl`, built in code; hostile titles and links, a tag declaring 200 MiB, the read and time limits, truncations and
  random bytes), `ChapterRepositoryTest`, the v8 `MigrationSeeds` entry, two `HostileBackupTest` cases,
  `ChapterLoaderTest` (MockWebServer: a refresh fetches no chapters; once per week; validators sent; a 503 keeps the
  last good chapters and retries after an hour; 6 MB, HTML and deep JSON refused; another private host refused with no
  request; a new address fetched at once without the old validators; five finished downloads make no chapter request;
  feed over file, logged; a download read once and its chapters dropped with it), `ChapterPlaybackTest` (a jump in
  idle, buffering, playing, paused, ended and error, logged as `Chapter`; a jump for another episode does nothing;
  next/previous; only the loaded episode loads chapters; a load that hangs or fails holds back no stored chapters; the session's metadata through a real `MediaController`),
  six chapter commands in `CommandMatrixTest`, `PlayerViewModelTest` and `PlayerScreenUiTest` cases, and
  an `EpisodeViewModelTest` case (opening a page loads its chapters, the show and Home lists load none), and
  `AccessibilityAuditUiTest` cases for the player with chapters and the Chapters sheet's list.
- Deviations from the spec, and why:
  - Media3 drops an ID3 `CHAP` whose end is before its start, so a chapter with an end of `0xFFFFFFFF` ("no end",
    read as -1) never reached us. Since the review fixes, a bounded pre-scan (`Id3ChapterEnds`) finds those ends and
    the reader shows Media3 the chapter's start there, so the chapter is kept with no end. Still lost: such chapters
    in a v2.3 tag that is unsynchronised as a whole, in frames that are compressed, encrypted, unsynchronised, grouped
    or carry a data length (their bytes on disk aren't the frame's), and in a second ID3 tag after the first. A
    `0xFFFFFFFF` start (read as -1) is dropped by our rules.
  - The current chapter sits under the show's name, not directly under the episode title as M2.md words it: the
    show's name stays next to the title it belongs to, and the chapter changes most often, so it is last.
  - A feed whose `podcast:chapters` type isn't JSON (none other is defined) is skipped rather than fetched.
  - The chapter's title replaces the show's name on the notification's second line while a chapter is current
    (Media3's notification has two text lines: title and artist). Without chapters it is the show's name as before.
- Manual checks for the owner (phone): a Podcasting 2.0 show with chapters (open an episode, play it: the current
  chapter under the show's name, marks on the seek bar, previous/next chapter, the Chapters sheet; the notification
  and lock screen show the chapter); a downloaded MP3 with ID3 chapters (download it, play it offline); a jump while
  paused and after the episode ended; Android Auto (when it is set up) shows the chapter on the artist line, where
  the show's name was; Settings › Logs shows "Chapter" for jumps and the choice line in the app log.
- Questions for owner: none.
- Dependencies: `:core:feed` now uses `kotlinx-serialization-json` (allowlisted; the catalog entry already existed and
  `:core:data` used it). No version or catalog change; no new verification-metadata entry was needed.
- PR: #31.
- Review fixes (CodeRabbit and Codex on #31), each with a test written first that failed for the finding's reason:
  1. The chapters source address is stored whole (up to `UrlPolicy.MAX_URL_LENGTH`, 8,192, what the episode row
     keeps), not cut to the 2,048 link limit, so the weekly recheck, the validators and the one-hour backoff match
     long addresses (`ChapterRepositoryTest`, `ChapterLoaderTest`: a 2,100-character address).
  2. A chapter link is checked after percent-encoding and dropped (title and start kept) when too long; the repository
     drops an over-long link instead of cutting it (`ChapterRulesTest`, `ChapterRepositoryTest`).
  3. Titles judge whole code points, so formatting characters outside the BMP (U+E0001) are dropped too; emoji stay
     (`ChapterRulesTest`).
  4. A 304 counts as "still good" only when we sent validators; otherwise it is a failed try (`Network`, so the hour's
     wait applies) instead of nothing recorded and a fetch on every open (`ChapterLoaderTest`).
  5. `FileChapterReader` checks the deadline after the last extractor read and after normalising (`TooSlow`); the
     extractors can be injected for that test.
  6. A tap in the Chapters sheet sends the episode id from the same state that drew the rows
     (`PlayerViewModel.jumpToChapter(episodeId, chapter)`; `PlayerViewModelTest`).
  7. `PodPlayer.showChapter` sends `onEvents` with `EVENT_MEDIA_METADATA_CHANGED` after `onMediaMetadataChanged`, on
     the application looper (`ChapterPlaybackTest`: an onEvents-only listener while paused).
  8. ADTS AAC files: the ID3 tag Media3 hands to a metadata track's samples is kept (16 MiB, 8 tags at most) and
     decoded with Media3's `Id3Decoder` (pictures skipped); audio is still discarded (`TestAdts` fixture built in code).
  9. ID3 chapters with no end (`0xFFFFFFFF`): `Id3ChapterEnds` (`:core:feed`, plain Kotlin) walks the tag's frame
     headers as Media3 does (v2.3/v2.4, synchsafe then plain v2.4 sizes) within 10,000 frames, 1,000 ends, 4 MiB read
     and the reader's deadline (a breach rejects the file), and the reader overlays only those four bytes per chapter
     with its start. Tests: `Id3ChapterEndsTest` (hostile tags, every limit, random bytes, every truncation, the
     corpus), `FileChapterReaderTest` (MP3 and ADTS), seeds in `core/testing/.../corpus/id3/`, and the Jazzer target
     `Id3ChapterEndsFuzzTest` (`./gradlew :core:feed:fuzzId3Chapters`, in `fuzz` and CI; seeds replayed by `check`).
  The chapters fuzz target now also checks link length and code-point formatting. No dependency or catalog change.
- Review fixes, second round (CodeRabbit on 8628da7), each test seen failing for the finding's reason first:
  10. Nested chapter frames: Media3's ID3 decoder calls itself for the frames inside a `CHAP` or `CTOC`, so a deep
      nest overflowed the stack and the `StackOverflowError` escaped `FileChapterReader` (the overlay of item 9 only
      widened an old gap: any valid outer `CHAP` recursed). `Id3ChapterEnds` now walks into every `CHAP`/`CTOC` Media3
      decodes in place (grouped and data-length frames too; inner frames bounded by the tag, as Media3 bounds them),
      counted in the same frame, byte and time limits, and rejects the file as `Malformed` past 4 levels
      (`Id3ScanLimits.maxNesting`; real tags have 1). What it can't follow (a v2.3 tag unsynchronised as a whole, an
      unsynchronised v2.4 frame, a second tag) is caught: the reader turns a `StackOverflowError` from sniffing or
      reading into `Malformed` (extractors released), so the last good chapters stay. `AudioProbe`, which reads a
      finished download before its chapters are, overflowed on the same file and ended the download worker; it now
      refuses it (`Unrecognized`, extractors released). Tests: `Id3ChapterEndsTest`
      (limit and limit + 1, v2.3, inside a `CTOC`, a grouped outer frame, a 1,000-byte element id, 200,000 levels
      refused reading at most 4 KiB, 1,000 real chapters with their frames still pass), `FileChapterReaderTest`
      (200,000 levels in MP3 and ADTS, and the unsynchronised v2.3 nest that really overflows inside Media3, all
      `Malformed`; an extractor that overflows in sniff or read), `AudioProbeTest` (the 200,000-level MP3 refused, a
      3-level one still audio), and the seed `corpus/id3/nested-chapters.id3`.
  11. `Id3ChapterEnds` asks the deadline once more after the walk, so a deadline that passed during the last read is
      `TooSlow`, not `Found` (`Id3ChapterEndsTest`).
  12. One length for the screen and the engine: `PlaybackRecord.lengthForRules` (`:core:model`, the longer of the
      player's and the library's, the probe's else the feed's) is what `PlaybackEngine.durationForRules` and
      `PlayerViewModel` use, so the chapter list, marks, current chapter and seek bar match what Next and Previous
      reach. The seek bar's total and remaining time use the same length, on every episode (before, the player's
      estimate won when known); only when neither length is known does the seek bar fall back to the saved one (the
      chapters don't, as the engine doesn't). Left: the engine reads the library's length when it loads the episode,
      while the screen follows it live, so a probe finishing mid-play reaches the screen first. `PlayedRuleTest`,
      `PlayerViewModelTest` (player 20 min, feed 30: a chapter at 25 min is listed and marked).
  13. At widths under 304 dp of content (a 320 dp phone) the previous/next chapter buttons get their own row under
      the transport; at 360 dp nothing changed. `PlayerScreenUiTest` at `w320dp`: every transport control's target
      is 48 dp, inside the screen and unclipped (the next-chapter button measured 16 dp before); the accessibility
      audit still passes.
  No dependency or catalog change.

### M2 planning (2026-12-20)
Owner: "I have been using it for a month, lets do M2." The sync server goes on the owner's existing host.
- Done: `docs/milestones/M2.md` (sessions S1–S11, batching table, acceptance checklist), from ROADMAP's M2
  outline, the code as built, the gpodder.net API 2 reference and a read-only look at the host.
- M1 close-out: the owner reports a month of daily use. The REVIEW.md milestone review wasn't run as such; the
  whole-codebase review (2026-11-19 to 12-01) and the bug audit (`BUG_REPORT.md`, 2026-12-20, fixes in #23–#28)
  are the closest equivalents. Still open on the M1 checklist: first launch dark, phone call and navigation
  prompt, resume after a reboot. Nothing was noticed lost (owner).
- Deviations from the plan in ROADMAP, and why: the server can't use Caddy, because the host is shared and its
  existing nginx already serves HTTPS; M2-S8/S9 put the service behind it (owner agreed). Every privileged step
  on the host is run by the owner (M2-S9).
- PR: branch `m2-plan`.

### Fix: the whole-codebase bug audit (2026-12-20)
Owner: fix every bug in the audit's report (64 findings on `d2d5420`: 1 critical, 3 high, 20 medium, 40 low; the report
itself, `BUG_REPORT.md`, is not committed; whether to add it is a question below). Six branches from `main`, one per group of files, plus this one, which
merges them and does the fixes that needed two of them at once.
- Done: 61 findings fixed, 6 of them only in part (below); 3 deferred to the owner (PLAY-3, FEED-9, JOBS-7; see
  "Questions for owner"). Every fix has a regression test, and nearly all failed for the finding's reason before the fix. Exceptions: five
  backup tests could only fail to compile against the old code, so each was shown to fail by breaking its fix; two
  DATA-1 tests were added after the fix; a failed Library sort write, UI1-5's cancel-on-share path and SBX-2 on a device
  have no test.
  - `fix-audit-playback`: PLAY-1 (a controller's clear, remove, replace, move or empty set no longer ends, marks played
    or unloads the episode), PLAY-2 (moving to another item starts it at its saved position), PLAY-4 to PLAY-9, DATA-5,
    UI2-10 (the client polls only while a screen watches a playing episode).
  - `fix-audit-data-feeds`: DATA-1 (rows capped at 1 MiB on store; refresh reads its target inside the try; library
    Flows repair an unreadable row and retry other read failures; schema v6 cuts existing oversized rows), NET-2,
    UI1-4 (schema v7: `feed_previous_urls`), FEED-2, FEED-8, DATA-7.
  - `fix-audit-ui`: UI1-1 (text holding an address, or an OPML file, is never sent to Apple search), UI2-1 to UI2-4,
    UI2-6 to UI2-9, UI1-5 to UI1-8, SBX-1 (debug manifest removes ui-tooling's exported PreviewActivity), SBX-2, SBX-3,
    the app half of FEED-7.
  - `fix-audit-feed-net`: NET-1, NET-3, FEED-1, FEED-3 to FEED-7.
  - `fix-audit-jobs`: JOBS-1, JOBS-2, JOBS-4 to JOBS-6, JOBS-8, DATA-3, DATA-4.
  - `fix-audit-backup`: BAK-1 to BAK-7, BAK-9 to BAK-11, the data half of BAK-8, UI1-3, the backup half of UI1-8,
    TOOLS-1.
  - `fix-audit-followups` (this branch): NET-1's known-size check wired into `DownloadRunner`; UI1-4's old addresses in
    the show preview and list import; a restore cuts oversized rows down instead of refusing the backup (DATA-1 with
    BAK-4); playback waits for the library before reading the current episode (BAK-8); a show being unsubscribed can't
    have downloads queued (JOBS-8); row repairs go to the app log.
  - Fixed only in part: JOBS-2 (an OutOfMemoryError is caught and the file refused, but a hostile atom size that fits in
    memory is still allocated briefly); JOBS-8 (no sweep of `media/<id>` folders left by a killed process); DATA-7 (list
    queries skip notes and descriptions, but download progress still re-reads list rows); NET-3 (only the /96 layout of
    `64:ff9b:1::/48` is decoded); BAK-4 (generic schema and size checks only; CHECK constraints, defaults and
    collations aren't compared); UI2-8 (the seek bar is disabled when the stream can't seek; the feed-duration fallback
    is unchanged).
- Tests added: `./gradlew check` went from 1,576 to 1,774 test runs (app tests run twice, debug and release), across `ControllerPlaylistEditsTest`, `ControllerNextItemTest`, `ControllerPlaylistOrderTest`,
  `ControllerRepeatModeTest`, `PlaybackClientTest`, `PlaybackUiStateTest`, `OversizedRowTest`, `OversizedRowRestoreTest`,
  `MovedFeedAddressTest`, `ListColumnsTest`, `EpisodeMergeEquivalenceTest`, `ExportedActivitiesTest`, `SharedTextTest`,
  `AppScopeTest`, `BackupWorkTest`, `ReconcileWithDiskTest`, `PlayerScreenUiTest`, `FilePickerMissingUiTest`, new cases
  in existing suites (`PlaybackEngineTest`, `RoomPlaybackStoreTest`, `FeedRefresherTest`, `MigrationTest`,
  `HostileBackupTest`, `BackupRoundTripTest`, `DatabaseOpenerTest`, `AppLogTest`, `RangeDownloaderTest`,
  `AddressClassifierTest`, `FeedDatesTest`, `ShowNotesTest`, `WorkersTest`, `DownloadRunnerTest`, `AudioProbeTest`, the
  view-model tests) and one Python test in `tools/`.
- Deviations from the spec, and why:
  - Repeat and shuffle are pinned off and no longer offered to controllers (PLAY-7): SPEC §10's "finishing marks played,
    removes and advances" can't hold with repeat on.
  - A feed row over the size cap is cut down and logged rather than refused with the last good copy kept (DATA-1),
    like the parser's per-field caps.
  - `appScope` now has an exception handler: in release builds a failed background coroutine is logged instead of
    ending the process; debug builds still crash on anything that isn't an I/O or database error (BAK-1).
- Manual checks for the owner:
  - From a watch or another media app, skip to the next Up Next item: it starts at its saved position, and "clear
    playlist" leaves the episode loaded and unplayed.
  - Paste "Your RSS link: https://…" into Discover or Import a list: it is refused, not searched.
  - Settings › Back up, then rotate the phone mid-backup: the buttons stay disabled until it ends.
  - Play an episode until it fails (for example airplane mode on a stream): the player shows Play and says why.
  - The library moves to schema v7 (v6 cuts oversized rows, v7 adds `feed_previous_urls`): an older build, or a branch
    still on v5, can't open it afterwards. Take a backup first.
  - The debug build still shows Compose previews in Android Studio (only the exported PreviewActivity was removed).
- Build: `./gradlew check` green on `fix-audit-followups-main` (1,787 test runs), 2026-12-21.
- Review fixes before merging: CodeRabbit and Codex findings fixed with tests on #23 (repair retry after a failed
  repair, FEED-2's cutoff no longer skips dated episodes, row budget reserves room for later writes), #27 (a hard cap
  of 52 runs so a trimmed download log can't keep retrying forever) and #28 (a staged restore that can't be checked
  now is kept, not discarded; an interrupted discard can't look installed; non-UTF-8 backups refused; the restore's
  clear of the loaded episode must succeed).
- PR: #23 to #28 (merged 2026-12-20), then this branch, `fix-audit-followups-main`: the fixes that needed two of them,
  rebuilt on `main` after the six merged.

### Fix: the Home tab reopened the episode (2026-12-02)
Owner: from an episode or any other page, the Home button in the bottom bar must always go back to Home.
- Done: the Home tab used the shared tab navigation, which saves and restores each tab's pages, so after opening an
  episode (or show, Starred) from Home, tapping Home showed that page again. Home now drops its own pages and lands on
  Home itself (`navigateHome` in `AppShell.kt`); pages on another tab are still saved for that tab.
- Tests added: `HomeTabTest` (5 cases: episode/show opened from Home, from another tab, after leaving Home from an
  episode, other tabs keep their pages). Three failed before the fix.
- Manual checks for the owner: open an episode from Home, tap Home: Home's list shows; Back then leaves the app.
- PR: branch `fix-home-tab`.

### M1-S18 Download resilience, part-download playback, buffering stats (2026-12-01)
Owner: buffering stats in developer mode; play a partial download and switch to streaming when it runs out; resume
failed downloads and clean them up like finished ones; failure notifications that stack up (retry instead); accurate,
smooth, green progress rings. Branch `m1-s18-download-resilience`, from `main`.
- Done:
  - Failure messages: the "notifications" were the in-app snackbars (`DownloadFailureBar`). Every dropped transfer
    logged `Failed` ("It will be tried again") and each queued its own long snackbar. Dropped transfers now log the
    new `DownloadEvent.Interrupted` ("Interrupted, will retry" in Logs) and are never shown. A failure that arrives
    while one is on screen replaces it with a count ("Couldn't download 3 episodes…"), so there is one to close.
  - Retry: `DownloadWorker.MAX_ATTEMPTS` 5 → 13, about 23 hours of exponential backoff (1 min doubling to
    WorkManager's 5-hour ceiling) instead of about 15 minutes. Each retry resumes from the bytes on disk (Range +
    If-Range, as before). Given up: Failed, bytes kept, one message; Download resumes it.
  - Resume: already worked (Paused/Failed keep bytes; `queue` keeps the count; the engine resumes with If-Range).
    What looked like restarting was the UI: a paused download showed a plain Download icon. It now shows the kept
    share as a thin green ring around the Download icon.
  - Clean-up: kept bytes of Paused/Failed downloads (bytes > 0) are clean-up candidates on the same rules, counted
    from their last change (`updatedAt`). Logged "Part-downloaded (n MiB): …"; no `Deleted` episode action (as
    `delete()`: only a finished download records one). No schema change.
  - Progress ring: new `progress` colour token (green, #6BD88B dark / #1A7A36 light, AA on every surface); the ring
    glides between samples (snaps back on a restart) and a queued download with bytes shows its share. Progress is
    saved once a second (was 2 s).
  - Part-download playback: `PartialFileDataSource` reads the file, then in the same read opens the gated stream at
    the next byte with the download's validator in `If-Range`; only a 206 from that byte (same total) is joined,
    else `PartialDownloadMismatchException` (final, not retried) and the engine plays the plain stream from the same
    position. `RoomPlaybackStore` offers one for any unfinished download with bytes and a validator. The item counts
    as streaming (network wake mode; moves to the finished file at the next pause).
  - Buffering stats (debug builds): `BufferStatsReporter` in the service publishes source, buffered ahead, resume
    threshold, buffer goal, network bytes, recent rate (own `LoadMeter`; Media3's estimate only updates when a
    transfer ends), bitrate and an estimated wait, once a second while buffering, in the session extras.
    `BuildTypeSetup.bufferStatsPanel` shows them under the seek bar; the Developer screen's player too. Release: null.
- Tests added: `DownloadFailuresTest` +2 (Interrupted never reported; several failures make one message);
  `WorkersTest` (still retried after 5 attempts; retries span 20–30 hours); `DownloadRulesRepositoryTest` +1 and
  `CleanUpTest` +1 (kept bytes are candidates and go on the same rules, no Deleted action);
  `DownloadFractionTest` (4); `ColorTokensTest` covers `progress`; `PartialFileDataSourceTest` (9: file then rest,
  end of file never end of input, seeks either side, changed file / different total refused, growing file read,
  unknown total, close); `GatedMediaSourceFactoryTest` +2 (real player: one request for the rest only, through the
  gate, with If-Range; a changed file fails once with no retries); `PlaybackEngineTest` +3 (spliced item; fallback
  to the plain stream at the same position; switch to the finished file at the pause); `BufferStatsTest` (5);
  `BufferStatsPanelTest` (debug); the release twin test checks the panel is absent.
- Deviations from the spec, and why: none; SPEC §9, §10 and §12 updated as owner decisions.
- Not done / limits: a first download attempt saves its validator only when it ends, so an episode downloading for
  the first time (never interrupted) streams instead of splicing. A splice that fails once streams for the rest of
  the session. The failed-downloads list isn't in Library › Downloads (it lists waiting and finished ones only).
- Manual checks for the owner: (1) Start a download, turn on airplane mode: no message; Settings › Logs shows
  "Interrupted, will retry"; the ring stays green at its share; airplane off: it continues from there. (2) Several
  downloads refused at once: one message with a count. (3) Stop a download half-way, then Play it: it starts at once
  from the phone, keeps playing past the half (debug: the panel says "on the phone, the rest streamed" if it
  buffers), no glitch at the join. (4) Debug build, stream something on a slow network: the panel under the seek bar
  while buffering. (5) Rings are green and move smoothly.
- Review (PR #18): Codex 3 and CodeRabbit 5 findings, all fixed with tests: a restarted download now writes a new
  file (`FileDownloadSink.truncate`), and a part-download is checked by file key, length and its last 4 KiB (CI
  reused the inode number); a complete file ends without a request, a failed stream open is closed, a 416 at the
  end is the end, a replaced file streamed from zero uses the stream's length, clean-up cancels a partial's waiting
  retry, and the debug stats take their timing from player events.

### Whole-codebase review by CodeRabbit and Codex (2026-11-19 to 2026-12-01)
The repo moved to a new public `AlanRockefeller/podplayer` (history rewritten to the noreply address; old PRs #1–31
are in the private `podplayer-archive`, so "(#NN)" in older commit messages refers to the archive). Six review-only
PRs (#1–#6, closed) made every file look new so CodeRabbit (OSS plan, under 100 files each) and Codex reviewed the
whole codebase; the CodeRabbit CLI then reviewed every fix branch, and CodeRabbit's PR reviews of the fix PRs were
triaged too.
- Done (all merged, each fix with a test that failed before it):
  - #7, #17, #19: three flaky tests (Media3's test clock advances on its own; a test's collectors outlived its library).
  - #8 Home, lists, links; #9 player, queue, download and backup settings; #10 (+#16) recovery after Start fresh,
    OPML/list imports, `tools/podbean_export.py` (now with `tools/test_podbean_export.py`); #11 app tests;
    #12 `core:data` (backup deadlock, crash-log redaction before cutting, a misrouted import file could send feed
    URLs to Apple search, moving a damaged library aside with a marker and roll-back); #13 `core:feed`/`core:net`
    (unknown-total range downloads, validators always describe the bytes on disk, 198.18/15 blocked, redaction
    holes and a quadratic scrub, redirect userinfo only over https, parser and OPML deadlines); #14 `core:jobs`,
    image sandbox, playback (storage cap across downloads, Pause during load, position-save ordering, controller
    queue additions, image renderers off); #15 build, docs, CI (forbidden-API rule `media3-ungated-http`, CI cache
    `cache-provider: basic`, SPEC/IMPORTING/THIRD_PARTY corrections); #20 the 24 review comments on #8–#14.
  - Each PR body has one row per finding with its verdict (fixed / already fixed / not a bug / question) and test.
- Deviations from the spec, and why: SPEC §3 gained 198.18.0.0/15 (benchmarking) as blocked; SPEC's refresh
  defaults, kept-aside shows and list imports, and IMPORTING.md, now describe what the code does (#15).
- Manual checks for the owner: none beyond normal use; behaviour changes worth noticing are in #13 (userinfo in a
  redirect becomes Basic auth, https only) and #20 (re-subscribing a show with no episodes refreshes it).
- Not done: `tools/test_podbean_export.py` isn't run in CI yet (`python3 -m unittest discover -s tools`).

### M1-S17 Listen without subscribing (2026-11-18)
Owner: "It looks like we need to subscribe to a podcast to be able to listen to it - can we make it so we can listen
without subscribing?" Branch `m1-s17-play-before-subscribe`, stacked on `m1-s16-title-share`.
- Done: the S15 "could follow". In a search result's Preview each episode has a Play button, and tapping the row opens
  its episode page (notes, play, queue, download, star). Either stores the show "kept aside" from the feed the preview
  already fetched (`FeedRepository.keepAside`, no new request, not owner-typed), so playback, positions and the queue
  go through the usual database path. Schema v5: `feeds.subscribed` (default 1; migration and seed). A kept-aside show
  is left out of Library, Home's shows and New episodes, Discover's "already subscribed", refresh-all and due
  refreshes, and auto-download; lists that name an episode's show (Queue, Starred, Downloads, Home's Continue) still
  find it (`FeedRepository.allFeeds`). Its show page says "Not subscribed" with Subscribe instead of Unsubscribe and
  no auto-download switch. Subscribing from anywhere (`FeedRepository.subscribe`) turns the same row into a
  subscription, keeping episodes, positions and queue. Housekeeping (the clean-up worker, daily and soon after an
  episode is marked played, after download clean-up) removes a kept-aside show once it was kept aside and last played
  more than a week ago and none of its episodes is queued, downloaded (any state, so no file is left behind), starred,
  started and unfinished, or loaded in the player. A subscription whose feed moves (301/308) to a kept-aside show's
  address takes that address, and the kept-aside row goes, unless it holds a download (then the move is refused as
  for any duplicate). Opening a preview still stores nothing.
- Tests added: `KeptAsideShowTest` (13: stored but not subscribed or owner-typed; never refreshed, on Home, or
  auto-downloaded; subscribe promotes keeping position and queue; typed address approves its host; keeping aside again
  reuses the row and leaves a subscription alone; bad address refused; clean-up spares in-use shows and anything
  opened or played within a week, removes the rest, never touches subscriptions; the playback store's lookups and
  position saving work; a moving subscription takes a kept-aside address unless it holds a download);
  `HomeViewModelTest` +1 (a kept-aside episode is on Continue with its show's name, the show is not in Your shows or
  New episodes); `MigrationTest` v5 seed (and v4 checks the flag); `ShowPreviewViewModelTest` +4 (Play
  keeps aside and plays with no new request or refresh; row opens the episode; subscribe after playing promotes the
  same row; a kept-aside show still previews); `ShowViewModelTest` +1 (Subscribe from a kept-aside show's page);
  `PreviewPlayUiTest` (Play button and row tap). The accessibility audit covers the new preview rows.
- Deviations from the spec, and why: none; SPEC §7, §8 and §12 updated as owner decisions. The network question under
  "Questions for owner" gained a line about it. A kept-aside show is never refreshed in the background, but a starred
  episode of one is downloaded when "Keep starred episodes downloaded" is on, as starring asks for.
- Not done: the typed-URL preview in Discover (a pasted feed address) has no Play; it subscribes as before. The play
  path is covered at the database level (`RoomPlaybackStore` reads by episode and feed id only) and with the fake
  player in the app tests; `:playback` has no real-database harness, so there is no engine test with a kept-aside
  show.
- Manual checks for the owner: Discover › search › tap a show › Play on an episode: it plays, the mini player shows it,
  and the show is not in Library. Tap another episode's row: its page opens; Back returns to the preview. Kill and
  reopen the app: the episode resumes where it was. Then Subscribe (in the preview or on the show's page): the show
  joins Library with the played position kept.

### M1-S16 Long episode titles; copy or share a link (2026-11-18)
Owner, with two screenshots of an episode page: "There must be a better way to display this long podcast title"
(17 lines in a narrow column between the artwork and the star); "is it possible to copy a shareable link to any
podcast episode, or any podcast". Branch `m1-s16-title-share`, stacked on `m1-s15-search-preview`.
- Done: (1) Episode page header: artwork (72 dp, was 96), show name (two lines at most), date and length, share and
  star in one row; the title below at full width, four lines with More / Less (screen readers get all of it; it is a
  heading). (2) `ShareLinks` and `ShareMenu`: a share icon on the episode page and the show page with Copy link and
  Share…. An episode uses its item link, else the show's website ("Copy the show's website (no episode page)"); a show
  uses its website. Never the feed or enclosure address (same host and path is refused, query or not), only
  http/https, user names and passwords removed. With no web page the menu says "This feed gives no web page to link
  to". Copy confirms with a toast before Android 13 (13+ confirms itself).
- Tests added: `ShareLinksTest` (5), `EpisodeHeaderUiTest` (title spans the page and More opens it; Copy link puts the
  episode page on the clipboard; without one, the show's website and no token). The accessibility audit (episode and
  show pages at 360 dp, 100% and 200% font) passes with the new row.
- Deviations from the spec, and why: none; SPEC §12 updated as owner decisions. A show's feed address is never
  offered, so a podcast whose feed names no website has no link to share; an Apple Podcasts link would need a lookup
  (not done).
- Manual checks for the owner: the Ship It Weekly episode from the screenshot: title across the page, More/Less;
  share icon → Copy link, paste somewhere; a show page's share icon.
- Also 2026-11-18: a debug APK of `m1-s15-search-preview` was attached to a draft GitHub release (private repo,
  drafts visible to collaborators only) for the owner to install while away from home.

### M1-S15 Preview a search result before subscribing (2026-11-18)
Owner: "In discover, once we search for a show, shouldn't we be able to click on it and see the episodes before we
subscribe?" Branch `m1-s15-search-preview`, stacked on `m1-s14-downloads-buffer`.
- Done: tapping a search result's row opens a Preview page (new `ShowPreviewRoute`, `ShowPreviewViewModel`,
  `ShowPreviewScreen`): artwork (the search result's), title, author, episode count, the sanitized description (More
  / Less, links through the usual confirm dialog), Subscribe, then every episode with audio with its date and
  length. Subscribe applies the fetched episodes at once and opens the show page in the preview's place, so Back
  returns to the results. The row's own Subscribe button still subscribes without opening anything. A subscribed
  result still opens its show page. Failures (offline, network, not a feed) say why, with Try again.
- Trust: the feed is fetched with `AddressPolicy.Default` and subscribed with `ownerTyped = false`, as subscribing
  from a result always was; the route carries only the feed URL and Apple's artwork URL. The feed's own image is not
  fetched for the preview, so a tap contacts one new host only (the feed's).
- Tests added: `ShowPreviewViewModelTest` (all episodes listed, default address policy, nothing stored; subscribe is
  not owner-typed and keeps the episodes; a subscribed show opens with no request; offline sends nothing; network
  and not-a-feed failures; Try again), `ResultTapUiTest` (row tap previews, Subscribe still subscribes),
  `AccessibilityAuditUiTest` +1 (Preview at 360 dp, 100% and 200% font). `BrowseTestEnv` now records each request's
  address policy.
- Deviations from the spec, and why: none; SPEC §12 records it as an owner decision. A question about CLAUDE.md's
  network list is under "Questions for owner".
- Not done (could follow): playing an episode from the preview before subscribing (done in M1-S17).
- Manual checks for the owner: search Discover, tap a show (not its Subscribe button): the Preview lists its
  episodes; Back returns to the results; Subscribe there opens the show with its episodes; Back from the show returns
  to the results.

### M1-S14 Buffered mark on the seek bar, Downloads list (2026-11-18)
Owner feedback: "some blue waves to the left of the play bar looks silly"; "would be nice if we could see how far we
have buffered"; "if there isn't a place to see downloaded episodes, there should be". Branch
`m1-s14-downloads-buffer`, stacked on `m1-s13-later-fixes` (PR #27).
- Done:
  1. Waves: not ours. Nothing in the app draws waves (no wavy component in Material 3 1.4.0, no wave drawable or
     code in `:app` or `:playback`). Android 13 and later draw a wavy line on the played part of the seek bar in the
     system media controls (notification shade and lock screen) while playing; apps can't restyle it. No change.
  2. Seek bar: the part buffered ahead of the position is drawn in the played colour, faded. It comes from the
     session (`PlaybackUiState.bufferedPositionMs`, the controller's `bufferedPosition`); streams keep 10 to 15
     minutes ahead (`PlayerFactory.Buffers`), so on an hour-long episode it is a visible stretch. A downloaded
     episode shows as fully there (the player keeps only 60 s of a local file in memory, which would mislead).
     Drawn in the Slider's track slot (Material marks that slot experimental, so `SeekBar` opts in), painted with
     `SrcAtop` only over the track the slider drew, so the gap around the thumb and the rounded end stay.
  3. Library › Downloads (icon button beside Starred, labelled "Downloads"): downloads on their way first, then
     finished ones newest first; failed ones are left out. A line says how many are ready to play offline and the
     space they take. Rows are the usual episode rows (play, queue, star, delete download). No schema change: one
     new query (`EpisodeDao.observeDownloaded`, capped at 2,000).
- Tests added: `AvailableTest` (buffered share: clamped to position and end, null without a length, 1 for a
  download); `PlayerViewModelTest` +1 (the session's buffered position reaches the screen, a download fills the
  bar); `DownloadedListTest` (order, failed ones left out, delete, cap); `DownloadsViewModelTest` (offline: listed
  with show names, ready count and bytes, play is a command; delete); `AccessibilityAuditUiTest` +1 (Downloads at
  360 dp, 100% and 200% font; Library's audit covers the new button).
- Deviations from the spec, and why: none (SPEC §12 updated with both, as owner decisions).
- Manual checks for the owner: (a) stream an episode you haven't downloaded: a faded stretch ahead of the thumb that
  grows to 10–15 minutes; (b) a downloaded episode: the whole bar faded ahead of the thumb; (c) Library › the
  download-done icon beside Starred opens Downloads; in airplane mode the downloads there play; (d) at large font
  the Library toolbar still fits (it moves under the show count as before).
- PR: see branch.

### M1-S13 Four items from "Later" (2026-11-18)
Asked for by the owner ("yes" to: Library sort, the controller count, a silent-playback watchdog, last/next refresh).
Branch `m1-s13-later-fixes`.
- Plan (tests first): (1) Library starts at the top after a sort change (only a change, so coming back from a show
  keeps the place); (2) find out whether our session leaks controllers, and log them by package if the phone
  doesn't show it; (3) a watchdog that notices playing without sound and loads the episode again from where the
  sound stopped, once per spot; (4) Settings shows when shows were last checked and when the next check is due.
- Done:
  1. `LibraryScreen` remembers the sort it showed; a different one scrolls the grid and the list to the top.
  2. On the phone: 8 controllers after 69 min, and opening and closing the app 10 times (home and back) left it at
     8, so our screens don't leak. The system's dump doesn't name them, so the engine now logs each controller
     that connects or leaves by package with the running count ("Controller connected: … (n connected)").
  3. `SilenceWatch`: while playing, the audio renderer's count of buffers handed to the output
     (`audioDecoderCounters.renderedOutputBufferCount`) must move; 15 s of position without one is silence. The
     engine logs it and loads the episode again from where the sound stopped (position log cause
     `SilentRecovery`, "Reloaded: it was playing without sound"). Silent again at the same spot (within 2 s):
     it pauses and logs instead of reloading every 15 s. The watch restarts on every jump, start and episode.
  4. Settings › Checking for new episodes: "Last checked 9:39 PM · next check about 9:54 PM" (the latest show's
     last successful refresh; the earlier of the two scheduled runs, `RefreshWorker.nextScheduledRun`).
- Tests added: `LibrarySortUiTest`; `SessionCallbackTest.controllersComingAndGoingAreLoggedByPackageWithTheCount`;
  `SilenceWatchTest` (5); `PlaybackEngineTest.playingWithoutSoundReloadsFromWhereTheSoundStopped`,
  `stillSilentAfterReloadingPausesInsteadOfLooping`; `WorkersTest.theNextRefreshIsTheEarlierOfTheTwoScheduledRuns`;
  `SettingsViewModelTest.theLastAndNextCheckForNewEpisodesAreShown`.
- Deviations: the engine takes the rendered-buffer count as a function, because the tests' fake media holds a single
  sample (its count stops at once); the standard test harness reports "unknown" and two tests drive it.
- Manual checks for the owner: after a few days, Settings › Logs › App: look for "Controller connected" lines
  piling up from one package. Settings › Checking for new episodes shows the last and next check.

### M1-S12 Owner feedback and phone-check fixes (2026-11-18)
Asked for by the owner after the M1-S11 phone checks (not a session in `M1.md`). Branch `m1-s12-owner-feedback`,
on top of `m1-s11-hardening` (PR #24).
- Plan (tests first for each):
  1. Fixes from the phone checks (third pass): (a) the reconnect notice's Toast no longer crashes debug builds
     on Samsung: `StrictModeFilter` exempts Samsung's `Toast.isSpeg` file check, as it does `IdsController`;
     (b) an address the URL or address policy refuses fails at once (no retries, no "reconnecting" notice)
     with its reason in the log and a plain message; (c) a download that fails shows its reason on screen;
     (d) unsubscribing from the show whose episode is loaded clears it from the player; (e) the next queued
     episode starts at its saved position, at a natural end and after the end-of-episode timer.
  2. Queue (owner): starting a different episode takes the one you leave out of the queue, keeping its
     position. Finished episodes already leave it.
  3. Text (owner): episode titles smaller (Home, queue, show and starred rows, Continue card, mini player);
     the show's name bigger, on its own line.
  4. Background refresh (owner): a setting, by default every 15 minutes on Wi-Fi and every hour on mobile data
     (SPEC §8 says every 4 hours; owner decision recorded below). Still one refresh at a time, with backoff.
  5. Pull down to refresh (owner: "swiping"): Home and Library refresh every show, a show's page that show.
  6. Home (owner): started and played episodes stay in place in the new-episodes list, dimmed, with progress
     while partly played; "played" in the database still means finished, so resuming keeps working.
  Bluetooth pause (owner) passed with the earbuds on the phone and again for the owner; nothing to change
  unless it recurs.
- Done: all of it.
  1. (a) `StrictModeFilter` only looks at frames between the violation and our first frame, and lets Samsung's
     `PackageManager.isSpeg` (inside `Toast.show`) through; our own reads still crash. (b) `RefusalIsFinal`, the
     gated sources' load-error policy, never retries a refusal by our URL or address policy
     (`BlockedAddressException`, `DisallowedUrlException`, redirects, our refusing source); the engine logs
     "the stream was refused: <reason>" (a host at most) and the service shows "This episode's address isn't
     allowed…". (c) `DownloadFailureBar` in the shell: each download that fails while the app is open shows a
     snackbar with the log's plain reason. (d) `reconcile()` drops a loaded episode that left the library and
     loads the queue head paused. (e) The playlist's next episode carries its saved position (`nextSaved`): a
     natural end seeks there at the transition (logged once as NextEpisode), the end-of-episode timer stops there.
  2. `playEpisode` takes the episode being left out of the queue when it was listened to (position > 0); one only
     waiting at the head at 0 (loaded at start) stays.
  3. `EpisodeTitleStyle` (14 sp, was 16) and `ShowNameLine` (14 sp medium on its own line above the title, was
     12 sp inside the date line) in episode rows, the Continue card, queue rows and the mini player. The owner
     checked sizes, Settings and pull-to-refresh on the phone, then asked for the show above the title
     (`QueueUiTest.aRowShowsTheShowsNameAboveTheEpisodeTitle`); rechecked on the phone.
  4. `RefreshSchedule` setting (Settings › Checking for new episodes): on Wi-Fi every 15 min / 30 min / 1 h /
     4 h, on mobile data every 1 h / 4 h / 12 h / only on Wi-Fi. Two unique periodic works (unmetered, any
     network) replace the old 4-hour one, updated when the setting changes. On the phone the Wi-Fi refresh ran
     right after install: 227 feeds, 207 not modified, 7 new episodes.
  5. `PullToRefresh` (Material 3 `PullToRefreshBox`) on Home, Library and a show's page; the spinner shows from
     the pull until that refresh has run (`Jobs.refreshRunning`), or 2 s when it can't start.
  6. Home lists every recent episode in place; `EpisodeItem.started` (played or position > 0) dims the title in
     every episode row.
- Tests added: `StrictModeFilterTest` +2; `GatedMediaSourceFactoryTest.aRefusedAddressFailsAtOnceWithoutRetrying
  OrAReconnectNotice`; `DownloadFailuresTest`; `PlaybackEngineTest` +4 (next episode at its saved position,
  switching takes the left one out of the queue, one only waiting stays, an episode that leaves the library leaves
  the player); `SleepTimerTest.endOfEpisodeLeavesTheNextEpisodeAtItsSavedPosition`; `WorkersTest` (schedule
  defaults, old work cancelled, a changed schedule); `AppSettingsTest` and `SettingsViewModelTest` (the setting);
  `PullToRefreshUiTest` (3); `HomeViewModelTest` changed for played/started episodes staying in place;
  `SessionCallbackTest.ourScreensCanPlayAnEpisode` changed for the queue rule.
- Deviations: SPEC §8's 4-hour default refresh is now the owner's 15 min on Wi-Fi / 1 h on mobile data
  (decision below). SPEC §12 Home "New episodes" kept unplayed only; it now keeps started and played ones in place.
- Seen: `GatedMediaSourceFactoryTest.aReconnectingStreamShowsOneBriefNoticeAndLogsIt` (from PR #23) failed once in
  a full run (two notices instead of one) and passed in three more; it runs on a self-advancing fake clock. Watch it.
- Manual checks for the owner (phone):
  - Home, the queue and a show at your usual font size: titles smaller, show names bigger and readable.
  - Pull down on Home, Library and a show: the spinner shows while it checks, and new episodes appear.
  - Play an episode for a minute, then play another: the first leaves the queue and still resumes where you were.
  - Settings › Checking for new episodes: the two choices; leave the defaults or change them.
  - Next time a stream drops: the "reconnecting" notice shows and the app doesn't crash.

### M1-S11 phone checks over adb (2026-11-17)
Run by Claude on the owner's phone (Galaxy S24 Ultra, Android 17, display 360 dp wide) with this branch's
debug build installed over the existing one (data kept). Phone settings changed for a check were put back:
font scale 1.0, screen timeout 10 min, system dark mode on, the app's theme on "Use system setting".
- Import a list, 227 lines (the owner's show titles from the app's database, shared in as text): all 227 matched
  in 11 min with no input. Screen timeout was set to 30 s for the run; the screen stayed on throughout
  (`FLAG_KEEP_SCREEN_ON` on the window) and the flag cleared when matching ended. Apple didn't throttle this
  run, so the retry path wasn't exercised on the phone (tests cover it). Nothing was subscribed (227 shows
  before and after).
- Font size 200%: walked Home, a show, an episode, the player, Settings, Queue, Library, Discover. Controls
  stay ≥ 48 dp and labelled, and the player's controls wrap as intended. Text problems the Robolectric audit
  missed (it only flags overflow, and these are ellipsized or broken mid-word):
  - Bottom bar: "Discover" breaks as "Discov / er" on every screen.
  - Home › Continue: the title is squeezed to "Th / e …" and the show to "W…" beside Resume.
  - Show › episode rows: four icon buttons leave the title "True Crim…" and the date "Nov 1…".
  - Library: the count reads "227 sho / ws" beside the Starred chip and three icons.
  - Episode top bar: "Episo / de" (beside the debug-only Developer link).
- Button names (what TalkBack reads), from the accessibility tree on Home, the queue and the player: every
  clickable has a name. Minor: the speed button reads "Playback speed, 1.0×" then "1.0×" again. TalkBack
  itself wasn't switched on; swiping through with it stays an owner check.
- Theme: Light persists after a force-stop with the system in dark mode; "Use system setting" follows the
  system both ways live. First launch dark not rechecked (it needs the app's data cleared).
- Logs: no stored log line (app log, refresh and download logs) contains a URL query; the three feeds whose
  address has a query appear in the app log by host name only.
- Seen in passing: the 20/20 show description shows a literal `&nbsp;` (an entity left undecoded).
- Fixed after the first pass (owner: "yes"), commit "Text at 200% font…":
  - `ActionsBeside` / `ArtworkBeside`: an episode row's buttons, Resume on the Continue card, the Library
    toolbar's buttons and the episode/show artwork move to their own line when the text beside them would get
    less than about five characters' room or its longest word. At the normal font size on 360 dp nothing
    moves (`EpisodeRowLayoutUiTest`). Room is computed from the font size converted first, then multiplied:
    Android's nonlinear font scaling barely grows 80 sp, so multiplying first made the rule a no-op at 200%.
  - The bottom bar labels and the top bar title stay on one line, shrinking to fit (Material 3 `autoSize`).
  - Show notes without any markup still have their HTML entities decoded (`&nbsp;`, `&amp;`).
  - The audit (`AccessibilityAuditUiTest`) now also fails on a word broken across lines (unless the box is at
    least two thirds of the screen, where only an overlong word can break) and on ellipsized text with under
    four characters' width; its self-test covers both. It reproduced every phone finding before the fix.
  - Rechecked on the phone at 200%: Home, show, episode, Library and the bottom bar all read cleanly; at the
    normal size the show's rows look as before. The 20/20 description now reads "subscribe now.  Terms apply."
- Second pass (owner: "It is fine if it plays audio or move a real listening position"):
  - Subscribe by search ("The Memory Palace", an http feed, marked "Not secure"), by typed URL (Planet Money,
    previewed with 355 episodes) and by OPML (Hardcore History, picked in the system file picker: "Added 1").
  - Per-show speed: Planet Money set to 1.5× played at speed 1.5; an episode of another show then played at 1.0.
  - Resume after force-stop: paused at 17 s, `am force-stop`, headset Play key (`KEYCODE_MEDIA_PLAY`): the same
    episode resumed from 17 s.
  - Download, then play in airplane mode: downloaded in under 3 s; with airplane mode on and Wi-Fi also off
    (Samsung keeps Wi-Fi on in airplane mode; no active network), force-stopped and resumed by the Play key:
    the download played on. Airplane mode and Wi-Fi put back.
  - Audio focus, standing in for a call: a timer alarm (Clock, `GAIN_TRANSIENT_EXCLUSIVE`, like a ringing call)
    paused playback at once; stopping the alarm (focus abandoned) resumed it. A navigation prompt
    (`MAY_DUCK`) couldn't be triggered over adb; owner check.
  - Sleep timer, 5 minutes, screen off: counted listening time only. The owner happened to pause it from the
    lock screen after 3:41 (power button at 23:45:57); resumed, it faded out over the last 10 s and paused
    after 1:17 more, 4:58 in all. The pause didn't use up the timer.
  - Logs again: Hardcore History's address carries `?format=xml`; it appears nowhere in the app log, the
    refresh and download logs or logcat (the log names `feeds.feedburner.com` only).
  - StrictMode: no violation from our code; three disk reads in Samsung's own `IdsController` on activity
    resume. No crash.
  - Library sorted by "Recently subscribed" puts the three new shows first, but changing the sort keeps the
    old scroll position (mid-list) instead of returning to the top. Minor; noted under "Later".
- Third pass (2026-11-18, phone unlocked, the owner's soundcore P31i earbuds connected):
  - Bluetooth: playing went to `AUDIO_DEVICE_OUT_BLUETOOTH_A2DP`. Bluetooth off: paused at once, nothing on
    the speaker. On again and the earbuds reconnected (from Settings; they didn't on their own): still paused
    after 33 s. Play: back on the earbuds, not the speaker.
  - Sleep timer, end of episode, screen off: played to the end, stopped, and the next queued episode loaded
    paused; the finished one marked played and left the queue.
  - Private address: a feed the owner typed (`http://127.0.0.1:8765/feed.xml`, served from the computer over
    `adb reverse`) was accepted with its "Not secure" note. Its enclosure on `192.168.1.1` was refused before any
    request: the download log says "192.168.1.1 is on a private network address. Only a feed whose address you
    typed may use one." Its enclosure on the approved host downloaded.
  - Cleanup: the four test shows unsubscribed (227 shows again), port forward and test server stopped.
- Found in the third pass (not fixed; for the owner to choose):
  1. **Debug-build crash on every stream reconnect** (PR #23's notice, also on main). `PlaybackService` shows a
     Toast from `onLoadStarted`; Samsung's `Toast.show` reads a file on the main thread
     (`PackageManager.isSpeg`), and the StrictMode filter crashes because a Podplayer frame is in the stack.
     Crashed twice on the phone. Fix: exempt that Samsung frame in `StrictModeFilter` (as `IdsController` is),
     with a test; or post the notice without a Toast.
  2. **A refused address is retried as a dropped stream**: playing the 192.168.1.1 episode logged "the stream
     dropped; reconnecting (attempt 1)" and showed the reconnect notice. A policy refusal should fail at once
     with its own message, not retry.
  3. A refused download shows nothing on screen: the row just goes back to Download (the reason is only in
     Settings › Logs).
  4. After unsubscribing from the show whose episode is loaded, the player keeps that episode (mini player);
     Play then tries it.
  5. The next queued episode always starts at 0 (natural end and the end-of-episode timer), even when it has a
     saved position: "The Future of Capitalism" was saved at 34 s, and Play after the timer started it at 0
     (`onPausedAtEndOfItem` seeks `(1, 0)`; the playlist's next item has no start position). Every other way
     in (open, resumption, a car's choice) uses the saved position. Recorded at M1-S6 as "next episode loaded
     at 0", without a partly played next episode in mind.
- Still open for the owner: a navigation prompt and a real call, TalkBack itself, resume after a reboot, first
  launch dark, the week of daily use.

### M1-S11 Hardening and handoff (2026-11-17)
- Plan (written before any code; run unattended, so not approved by the owner):
  1. Import retries (from "Later"). A line whose search fails is tried again on its own after 10 s, 30 s and
     90 s, then it gives up and keeps "Search again". The waits go through the importer's clock (`Pacer`), so
     tests run on fake time. Other lines keep matching meanwhile; `matching` stays true while a retry is
     pending. A retry doesn't slow the pacing further, and a success lets it relax again. A line found offline
     waits for the retries too, instead of failing at once with the rest of the list. The screen stays on
     while matching runs (the window flag through the view, cleared on leaving), so matching doesn't stop when
     the screen would turn off. No wake lock, no permission, no background work. Tests first: the schedule,
     giving up, other lines not blocked, a 230-line list through a throttling fake search all matching in
     bounded fake time, keep-screen-on on and off.
  2. Jazzer fuzz targets for the feed parser (RSS/Atom/Podcasting 2.0) and OPML, in their own `fuzz` source
     set in `:core:feed` on the JUnit Platform. Seeds come from the hostile corpus. `check` replays the seeds;
     separate tasks fuzz for real (CI: a short run per target; README: a longer local run). Each target
     asserts the parser returns a typed result, never throws. Checked by planting a crash once: the fuzzer
     must find it and the replay must then fail on the saved input.
  3. Release variant: a test that derives every class declared in `app/src/debug` from the build outputs
     and proves none is in the release variant, plus the debug resources.
  4. Accessibility: a semantics audit (every clickable has a label and is ≥ 48 dp; text in controls doesn't
     overflow at font scale 200%) over the main screens; fix what it finds.
  5. StrictMode: run the main flows on an emulator (a separate AVD, not another project's), read the log,
     fix violations. Phone runs stay manual checks.
  6. LESSONS walk and the M1 acceptance checklist, here and in the README. Android Auto (M1-S10) is
     deferred by the owner: recorded under decisions, its checklist item marked deferred, nothing built.
- Done: all six. Notes per part:
  1. Import retries as planned (`ListImportViewModel.RETRY_WAITS_MS` = 10 s, 30 s, 90 s). A retry that is due
     goes before waiting lines; "Search again" on a line waiting for its retry wakes the matcher at once. The
     row says "The search didn't work. Trying again shortly…" until it gives up. `Pacer` gained `now`,
     `waitUntil` and `relax`; only a line's first throttled search slows the pacing. Checked on the emulator:
     the window has `FLAG_KEEP_SCREEN_ON` while a 3-line list matches and loses it after.
  2. Fuzzing: `FeedParserFuzzTest`, `OpmlParserFuzzTest`; tasks `:core:feed:fuzzFeed`, `fuzzOpml`, `fuzz`
     (`-PfuzzDuration`, default 60 s) and `fuzzRegression` (in `check`). Crash files and the grown corpus go to
     `core/feed/build/fuzz/`; saved findings live in `core/feed/src/fuzz/findings/` and are replayed by `check`.
     CI runs both targets for 60 s each after `check`. README "Fuzzing" has the longer local run. Jazzer's
     behaviour was read from the 0.30.0 sources (fuzzing only with `JAZZER_FUZZ`, one target per JVM,
     `jazzer.max_duration`, seeds from `<Class>Inputs/`).
     **The fuzzer found a real bug within seconds** (both targets): `UrlPolicy.checkFeedUrl` accepted
     `https:/xample.com/x.mp3` (OkHttp reads one slash as two, like a browser, while the stored text kept one)
     and `https:'/good.example.com/feed` (OkHttp accepts `'` as a host name). Not reachable for harm (the gate
     re-parses and DNS fails), but malformed input got through. Fixed in `:core:net`: a feed URL must have
     `//` after the scheme, and a host must be letters, digits, `-`, `_` and dots (IDNs arrive as punycode) or
     an IPv6 literal (`hostProblem`, so redirect hops are checked too). Both inputs are saved findings.
     After the fix: 2 minutes per target (124k feed and 931k OPML inputs), nothing found. CI's first fuzz run
     then flagged `Https://…` as "not http(s)": a false alarm in the targets' own check (schemes are
     case-insensitive). The check now ignores case, and that input is kept as a finding too. Proven end to end:
     the fuzz run failed on the finding, and `fuzzRegression` failed on the saved input until the fix.
  3. `DebugSourceSetAbsentTest` (release unit tests): `listDebugClasses`/`listReleaseClasses` write each
     variant's project classes through AGP's `ScopedArtifact.CLASSES`; the test derives the names every file in
     `app/src/debug` declares, checks they really are debug classes (so it can't pass vacuously), and that none
     but the release twin (`BuildTypeSetup`) is in the release variant. Same for `app/src/debug/res`.
  4. `AccessibilityAuditUiTest` audits 12 screens (shell, Home, Library, Discover, Import a list, Starred,
     Queue, Player, show, episode, Settings, Logs) at 360 dp, font scale 100% and 200%, scrolling through each:
     every control has a label, its layout is ≥ 48 × 48 dp (Material's reserved touch size counts; Compose's
     hit-test widening doesn't), nothing is cut off at the side, and no text is clipped unless it ends in "…".
     Inline links in show notes are exempt from size (as in WCAG), and rows scrolled half out of view are
     checked when in view. Real text measurement (Robolectric native graphics). A self-test screen with an
     unlabeled 32 dp target, clipped text, a one-line label that doesn't fit and a button off the edge proves
     the audit catches each. Found and fixed: on the player at 200% the six controls under the seek bar
     squeezed "Open the queue" to 43 dp; the row now wraps (`FlowRow`). The ten `contentDescription = null`
     icons are all decorative next to a text label (Play/Resume buttons, search fields, nav items), so left.
  5. StrictMode run on an emulator (Pixel 6 profile, Android 15 / API 35, a throwaway AVD made for this
     session and deleted after), debug build: start-up; subscribe by search (Radiolab), by typed URL (Planet
     Money) and by OPML file; refresh all; download (notification permission prompt); play a stream and a
     download; pause, skip ±, play, sleep-timer sheet; add to queue and the Queue screen; Import a list (3
     lines) and subscribe; Back up now; export a backup file; restore it (the app restarted with the library
     intact). Result: no thread-policy violation and no StrictMode stack with a Podplayer frame. The VM policy
     logged non-SDK API use inside libraries only: Media3 (`AudioTrack.getLatency`, 5×), androidx.sqlite via
     WorkManager (`SQLiteSession` read-only transactions, 2×) and Compose (`ViewTreeObserver
     .dispatchOnScrollChanged`, 1×). Nothing to fix on our side; the policy only logs those (penaltyLog).
     Not covered there: process death, Bluetooth, calls, the lock screen (phone checks below).
  6. LESSONS walk and acceptance checklist: below. README updated (status, release-variant test, fuzzing).
- LESSONS walk (each row: rule → tests; manual checks are listed under "Manual checks"):
  - Playback rewrite → one test per SPEC §10 rule in `PlaybackEngineTest`, `SleepTimerTest`,
    `CommandMatrixTest`, `BluetoothPlayGateTest`; screens see playback only as `PlaybackControls` (view model
    tests use `FakePlayback`).
  - Resume after service death → `PlaybackEngineTest.afterProcessDeathTheEpisodeComesBackWithinTenSecondsAnd
    DoesNotStartByItself`, `resumptionOffersTheCurrentEpisodeThenTheQueueHeadThenNothing`. Lock screen,
    notification and headset after a kill, and after a reboot: manual. Auto: deferred.
  - Audio focus → `PlaybackEngineTest.positionIsSavedOnAudioFocusLossTransientOrNot` (pauses, never ducks;
    resumes after a transient loss). Real calls and navigation prompts: manual.
  - Bluetooth → `PlaybackEngineTest.becomingNoisyPausesAndSaves`; `BluetoothPlayGateTest` (a device's
    automatic Play ignored when opted in). Gap: "check the output route before resuming" is not built (not in
    SPEC or M1); moved to "Later", and the reconnect check stays manual.
  - Android Auto → deferred with M1-S10 (decision below).
  - Episode identity → `EpisodeMergeTest` (duplicate GUIDs, re-posts, host moves with and without GUIDs,
    removed items) and the `duplicate-guids.xml` corpus fixture.
  - Parser strictness → `HostileFeedCorpusTest` (bare `&`, invalid dates, wrong declared encoding, BOM),
    `XmlPrepassTest`, `EncodingDetectorTest`; now also the fuzz targets.
  - Downloads → `RangeDownloaderTest` (dropped connection resumes, slow drip / silent server stall timeouts,
    capped ranges), `DownloadRunnerTest` (server ignoring Range, wrong Content-Length accepted by probing);
    the download log is `Repositories.downloadLog`, shown in Settings › Logs.
  - Refresh → `FeedRefresherTest.concurrentRefreshRequestsCollapseIntoOne`, `backoffDoublesFromHalfAnHour
    AndStopsAtADay`, `cancellingStopsASlowRefreshWithoutCountingAFailure`; `WorkersTest.thePeriodicRefresh
    IsUniqueEveryFourHoursAndNeedsANetwork`. Gap: "show last/next refresh" isn't on any screen (not in SPEC
    or M1); moved to "Later".
  - Storage → `MigrationTest.everyOldVersionMigratesToTheCurrentOneKeepingItsData`,
    `DatabaseOpenerTest.anOlderDatabaseIsBackedUpBeforeMigrating`, `BackupRoundTripTest.backupThenWipeThen
    RestoreBringsEverythingBack`, `LibraryRepositoriesTest.mediaFilesStoreRelativePathsOnly`.
  - Position jumps → `LibraryRepositoriesTest.positionLogKeepsEveryChangeWithItsCauseNewestFirst`; the
    Logs screen's Playback tab. Log review after a long streamed session: manual.
  - Platform updates → manual (owner, after each Android update).
  - State-dependent actions → `CommandMatrixTest.everyCommandIsSafeInEveryState`; reopen after process death
    as above.
  - Sleep timer → `SleepTimerTest` (minutes with fade-out, end of episode at the boundary, pausing doesn't use
    it up). The timer runs in `PlaybackEngine` inside the service, and those tests drive it with no UI at all.
- M1 acceptance checklist (also marked in `docs/milestones/M1.md`):
  - Automated, all passing: `check` green in CI (on this PR); hostile corpus (`HostileFeedCorpusTest`,
    `OpmlTest`, `ShowNotesTest`, `EnclosureGateTest`, the `:core:net` gate tests, the image sandbox tests, and
    now fuzzing); episode identity (`EpisodeMergeTest`); process death within 10 s (`PlaybackEngineTest`);
    backup, wipe, restore (`BackupRoundTripTest`; also done by hand on the emulator); every command in every
    state (`CommandMatrixTest`).
  - Manual: the owner's, on the phone (listed below). Some were exercised on the emulator this session
    (subscribe by search, URL and OPML; download and play), which doesn't replace the phone check.
  - Android Auto: deferred (owner).
- Tests added: `ListImportViewModelTest` (5 new: retries after 10/30/90 s then gives up; a retry that works
  doesn't hold up other lines; matching stays on while a retry is pending; a 230-line list through a 2-minute
  throttle all matches in bounded fake time; offline lines retry and give up without requests;
  `noMatchAndFailedSearchesAreShownAndCanBeRetried` was rewritten into the first), `PacerTest` (2: relax,
  waitUntil), `ListImportUiTest` (screen on while matching, off after and on leaving), `FeedParserFuzzTest`,
  `OpmlParserFuzzTest`, `UrlPolicyTest` (2: no `//` or a punctuation host is malformed; ordinary hosts
  incl. `_`, IDN, IPv6 and ports still pass), `DebugSourceSetAbsentTest` (2), `AccessibilityAuditUiTest`
  (13: 12 screens and the audit's self-test).
- Deviations from the spec, and why:
  - Offline lines in Import a list now wait for the retries too (they used to fail at once). The retries
    are bounded (about two minutes), so the screen doesn't stay on for long with no network.
  - The URL policy is stricter than SPEC §3 spells out (`//` required, plain host names): a fuzz finding.
    A feed that writes `https:/host` is now refused as a malformed address instead of working by accident.
    No such feed was seen.
  - JUnit 5 (Jupiter 5.14.4, the newest 5.x) is used by the fuzz targets only, as the S1 decision foresaw;
    SPEC §2 allows JUnit and Jazzer. jazzer-junit 0.30.0 is built against JUnit 5, so not 6.
  - Two LESSONS rules aren't built ("show last/next refresh", "check the output route before resuming"):
    neither is in SPEC or M1. Listed under "Later".
  - The StrictMode run was on an emulator, not the phone (none attached).
- Manual checks for the owner (phone first):
  - Phone: install this build. Discover › Import a list with a long list (the 230 Podbean names): it should
    finish matching with the screen left alone (it stays on while matching), and lines Apple throttled should
    match on their own after a short wait; only lines still failing after ~2 minutes keep "Search again".
  - Phone: Settings › Display size and text › Font size at maximum: walk Home, a show, an episode, the player
    and Settings; nothing should be cut off or overlap except Home's Play/Download pair.
  - Phone: TalkBack on, swipe through Home, the player and the queue: every button reads a name.
  - Phone, the M1 manual list (`docs/milestones/M1.md`): dark first launch, Light persists, Use system;
    subscribe by search, URL and OPML; download and play in airplane mode; Bluetooth disconnect pauses and
    reconnect doesn't start (then press Play: sound comes from the earbuds, not the speaker); a call and a
    navigation prompt pause and resume; after force-stop, lock screen or headset play resumes the right
    episode (and after a reboot); sleep timer (minutes and end of episode) with the screen off; per-show speed;
    Settings › Logs shows feed URLs without query strings; a feed you control with an enclosure on a private
    address is refused; a week of daily use with nothing lost.
  - Phone: after a long streamed session, read Settings › Logs › Playback for unexpected position jumps.
  - Phone: after each Android update, play a download and a stream once.
  - Computer: `./gradlew :core:feed:fuzz -PfuzzDuration=1h` once in a while; a finding fails the task.
- PR: see the `m1-s11-hardening` pull request.

### Fix: a stream cut short played on in silence (2026-11-17)
- Owner's report: from 11:13 an episode advanced with no sound; other apps played fine. Read on the phone over
  adb (`dumpsys audio`/`media_session`, the app's database, a heap dump of the live player):
  - The system side was healthy: podplayer held audio focus and its AudioTrack started unmuted, on Bluetooth
    and later on the speaker. Player volume 1.0, speed 1.0, no sleep timer involved.
  - The audio renderer's last sample was at 26:09 of a 57-minute *streamed* episode, with its stream read to the
    end (`readingPositionUs = C.TIME_END_OF_SOURCE`); the sink was last fed at 10:42:04, exactly 301.5 s of audio
    after the 10:37:02 resume from 21:07. From then on ExoPlayer ran its standalone clock to the period's
    duration: the position advanced, nothing played, and Play/Pause couldn't recover it.
  - Cause: the enclosure (Podtrac › Omny › Triton, dynamic ad insertion) is served over HTTP/2, and the response
    ended early. OkHttp 5.5.1 rejects a short body over HTTP/1.1 ("unexpected end of stream") but not over
    HTTP/2, and Media3 1.11.1's `OkHttpDataSource.readInternal` returns `RESULT_END_OF_INPUT` on -1 without
    comparing `bytesRead` to `bytesToRead` (both checked in the shipped bytecode). The extractor took the cut as
    the end of the file.
- Fix: `WholeBodyDataSource` wraps the streaming `OkHttpDataSource`; a read that ends before the announced
  length throws `HttpDataSourceException` (network, read). The loader treats it as a retryable error and asks
  for the rest with a range request from its last position. Unknown-length streams pass unchanged. Downloads
  already caught this (`RangeDownloader.shortBody`).
- Owner's request: a brief notice when a stream reconnects. The engine watches loads (`AnalyticsListener.
  onLoadStarted` with `retryCount >= 1`, http/https only) and calls `onStreamReconnecting`, at most once per 30 s
  (`RECONNECT_NOTICE_GAP_MS`), so an outage's retries give one notice; the service shows a short toast "The
  stream dropped. Reconnecting…" and the app log gets "Episode N: the stream dropped; reconnecting (attempt n)"
  (no URL). Any dropped stream that retries counts, not only a cut one.
- Tests added: `WholeBodyDataSourceTest` (6: cut body fails without the URL in the message, whole body, unknown
  length, a fresh count per open, empty reads, the factory).
  `GatedMediaSourceFactoryTest.aStreamCutShortOfItsLengthResumesFromWhereItStopped`: through the real gate and
  player, the first response keeps its Content-Length but ends early; playback must resume with a `Range`
  request and reach the end. Without the fix it ends after one request (checked by reverting the wiring).
  `GatedMediaSourceFactoryTest.aReconnectingStreamShowsOneBriefNoticeAndLogsIt`: the real engine over a stream cut
  twice in a few seconds: three requests, one notice, one log line without the URL or its token.
- Deviation: none. Note for later: the ad-inserted file's total length changes between requests (54.9 MB this
  morning, 60.6 MB at 12:35), so a resumed or seeked request can land on a differently stitched copy. A jump of
  some seconds at the resume is possible; silence for the rest of the episode is not.
- Manual check for the owner: stream an episode (not downloaded) for a long session with pauses; it should never
  run silent. To recover an episode stuck silent on the old build, seek past the point where sound stopped (or
  force-stop the app and reopen it), then seek back.

### http feeds, show names, tighter Home rows (2026-11-16)
- Bug: http feeds never loaded. Android refuses cleartext unless the app opts in, so The Moth and The Field Guides
  failed every refresh ("CLEARTEXT communication … not permitted") and showed as "Untitled show". Added
  `res/xml/network_security_config.xml`: cleartext permitted (SPEC §3), system certificates only, no user CAs.
  The address filter in :core:net still decides where requests go. Lint's `InsecureBaseConfiguration` is
  suppressed there, with the reason. Test: `CleartextConfigTest` (2). Checked on the phone: both shows loaded.
- A show without a title is named by its feed's host, never "Untitled show" unless there's no host
  (`showName`, host only since private feed paths carry tokens). Test: `ShowNameTest` (3).
- Home rows: Play and Download sit closer together (touch targets overlap 12 dp; each stays 48 dp).
- Podbean import, second pass: Podbean's history (27 rows) and the DT Radio Shows "Better Late Curates… Episode
  11" star applied through Import a list › an import file shared in. 27 of 28 marks applied; Podbean lists two
  "Episode 376" rows for Sword and Scale, whose feed has one (the other is probably Episode 375; left alone).
- The method is written up in `docs/IMPORTING.md`, with `tools/podbean_export.py` (stdlib Python; reads Podbean's
  screens over adb, writes show names and an import file of marks). Checked: on the saved data it reproduces the
  names and the 28 marks used in the owner's import.

### Fixes from the owner's use after the Podbean import (2026-11-16)
- Home's new episodes stopped at 20. They now load a page (30) at a time as the list nears its end
  (`HomeViewModel.loadMore`, `canLoadMore`). Test: `HomeViewModelTest.scrollingToTheEndLoadsOlderEpisodes`.
- Home rows drop the star and queue buttons (`EpisodeRow(compact = true)`) so titles get the room; both stay on
  the episode page. Show and Starred lists keep them.
- Playback rule changed (owner): when the last episode ends it stays loaded, paused at its end, played and out of
  the queue, instead of "Nothing is playing". Play then starts it over. Tests:
  `PlaybackEngineTest.theLastEpisodeEndingStaysLoaded` (replaces `theLastEpisodeEndingLeavesNothingLoaded`),
  `playOnAnEndedEpisodeStartsItOver`.
- Manual checks: scroll Home well past 30 episodes; play an episode to its end with nothing queued, then press Play.

### M1-S9c Podbean import, attended (2026-11-16), and a share fix
- Podbean's data, checked on the owner's phone (all read-only):
  - Its private storage can't be read: not debuggable (`run-as` refused), no `ALLOW_BACKUP`; its key-value
    cache in shared storage is permission-denied. Its app log has no favorites.
  - Its screens can be read over adb (`uiautomator dump`): Library (followed shows with publisher), Favorites
    (title, date, length, "played"), History (title, date, length, "played" / "N% left"), Playlists, Downloads.
    Rows don't name their show; History holds only the last week or so (27 episodes).
  - Its downloads live in `Android/data/com.podbean.app.podcast/media_files/dir<id>/` (43 GB, 171 folders, at
    most 10 recent files each, named by id; ID3 tags often missing). No long-kept archive.
  - The owner's old DT Radio Shows stars weren't in the app's Favorites (11 items back to April 2024, only one
    DT) nor on podbean.com's account pages; the DT feed itself only carries its newest 500 episodes.
- Import done: 230 followed shows read from Podbean's Library, shared into Discover › Import a list.
- Bug found and fixed: a list shared into the app opened Home with an empty importer. On a cold start the shell's
  share effect navigated before NavHost had set its graph ("You must call setGraph() before calling getGraph()"),
  and each share stacked a new MainActivity, so every share took that path. The effect now waits for
  `currentBackStackEntryFlow.first()`; `MainActivity` is `singleTop`. `ShareIntoAppUiTest` (2) drives the whole
  shell with the real Application: a list shared before the app starts and while it's open.
- PR: see the `fix-share-into-import` pull request.

### M1-S9b Auto-download and clean-up (2026-11-15)
- Plan (written before any code; run unattended, so not approved by the owner):
  - Schema v4: `feed_settings.autoDownloadSince` (null: off; the time it was turned on) and
    `episodes.autoDownloadedAt` (set when auto-download queued the episode, so it is never fetched automatically
    twice, e.g. after clean-up or the owner deleted it). Migration 3→4, exported `4.json`, a v4 seed; the v3 seed
    checks auto-download starts off. A refresh never writes either column.
  - `:core:data`: `FeedSettingsRepository.autoDownload`/`setAutoDownload` (turning on stamps the time, turning off
    clears it); `FeedRepository.subscribe(…, autoDownload)` writes the new show's setting in the same
    transaction. DAO queries for auto-download candidates (show on, published after `autoDownloadSince`, still in the
    feed, never auto-queued, no download record, not played), starred episodes not downloaded, clean-up candidates
    (finished downloads with played state, finish time, starred, queued), and a played count to watch. `AppSettings`
    (backed up): new-show default (off), auto-download Wi-Fi only (off = any connection), played clean-up days (3),
    unplayed clean-up days (14), keep starred downloaded (off); "never" is 0. `DeviceSettings` (not backed up): when
    auto-downloads last stopped at the storage cap.
  - `:core:jobs`: `Downloads.enqueue(id, auto)`: auto work uses its own network setting, a `download-auto` tag and
    runs as background work (the worker skips `setForeground`); `applyNetworkSetting` applies each kind's own
    setting; an owner tap on a waiting auto download turns it into an owner download. `AutoDownloader.run()`: under
    one mutex, picks candidates (plus starred ones when "keep starred" is on), stops at the cap without deleting
    anything (records the time for Settings, logs once), marks and enqueues the rest. `Refresher` wrapper so every
    refresh worker run is followed by it. `CleanUp.run()`: pure rules (`CleanUpRules`), then each deletion through
    `DownloadRunner.cleanUp`, which takes the per-episode lock and re-checks that the file is still a finished,
    still-due download before deleting; every deletion is a `Deleted` row in the download log with the reason.
    `CleanUpWorker` daily (unique, KEEP) and soon after the played count changes (Jobs watches it). The loaded
    episode comes from `DeviceSettings.currentEpisodeId`.
  - `:app`: Settings › Downloads and storage gains the five settings and the "stopped at the limit" message; the
    show page a "Download new episodes" switch row; `Subscriptions` applies the new-show default.
  - Tests first: migration seed; repository toggle and subscribe default; only new episodes are auto-downloaded and
    never twice; the network setting maps to the constraint (any by default, Wi-Fi when set), independent of the
    manual one; cap stops without deleting; each clean-up rule and exemption (starred, queued, loaded, never, keep
    starred); clean-up and a running download of the same episode don't race; settings persist and travel in
    backups; Settings and show-page view models.
- Done: everything in the plan. Also fixed the `LogExportTest` flake (Known issues): `AppLog` dropped a line when
  another thread created the log folder between its "is it there?" check and `mkdirs()` (the test's crash folder
  lives inside it; on the phone the crash handler can do the same). Now only a folder that still isn't there drops
  the line.
- Tests added: `DownloadRulesRepositoryTest` (9: toggle stamps and keeps the time, speed and auto-download don't
  overwrite each other, subscribe with the default, only episodes published after turning on, never twice / not
  downloaded / not played / still in the feed, a refresh keeps the mark, starred-not-downloaded, clean-up candidate
  fields, played count); `MigrationTest` v4 seed (the v3 seed checks auto-download starts off); `BackupRoundTripTest`
  (per-show auto-download, its time and the five settings travel; the storage-limit note doesn't);
  `AppSettingsTest` (defaults, persist + clamp + backup, negative days read as never); `AppLogTest` (the mkdirs
  race); `AutoDownloadTest` (9: only new episodes, once even after deletion, any connection by default and its own
  Wi-Fi setting, owner downloads keep the manual rule, tapping a waiting auto-download makes it the owner's (same
  work id), the cap stops without deleting and clears when there is room, declared sizes that would pass the cap,
  keep starred, every refresh followed by a pass that can't fail it); `CleanUpTest` (7: played after 3 days,
  unplayed after 14, played counts from finishing, configurable and never, starred/queued/loaded exempt, the pure
  rules incl. a clock that went back, a running download of the same episode holds the lock and is left alone);
  `WorkersTest` (clean-up worker daily, unique soon-run, no network, built by the factory); `SettingsViewModelTest`
  (3: defaults and choices, persist across restart through the jobs, the storage-limit note); `ShowViewModelTest`
  (2: toggle, new shows get the default); `ShowLayoutUiTest` (the new row fits 320/360/412 dp, ≥ 48 dp tall, and
  toggles).
- Deviations from the spec, and why:
  - An episode is auto-downloaded at most once (`episodes.autoDownloadedAt`). Otherwise clean-up deleting it after 14
    days, or the owner deleting it, would bring it straight back on the next refresh.
  - "Played N days after it was finished" counts from the playback record's last change while played. Reaching 98%
    marks it played but it stays loaded and keeps saving its position until it ends, so the clock starts when the
    owner stops listening, not at 98%. The loaded episode is exempt anyway.
  - "Keep starred episodes downloaded" (SPEC §12 calls it optional; no detail given): starred episodes with no
    download are fetched once each, as auto-downloads (background, auto-download network rule), right when starred,
    when the setting is turned on, after each refresh and daily. Starred downloads are never cleaned up either way.
  - The storage cap check before queuing uses the feed's declared sizes (missing, negative or over 2 GiB count as
    unknown); the runner still enforces the cap on the real bytes, so an auto-download that hits the cap while
    running fails like an owner download and only its own partial file is removed. Nothing else is deleted.
  - Clean-up only touches finished downloads; paused or failed partial files are left for the owner.
  - The clean-up day choices include "Never" (0), so each rule can be turned off. Played: Never, 1, 2, 3, 7, 14, 30
    days; unplayed: Never, 7, 14, 30, 60, 90 days.
  - The "stopped at the storage limit" note is shown in Settings › Downloads and storage and logged once to the app
    log; it is per phone (`DeviceSettings`) and clears on the next pass with room.
- Manual checks for the owner:
  - Install the debug build: it migrates the library to schema 4 (a backup is taken first). Auto-download starts off
    for every show; clean-up starts with 3 / 14 days.
  - Clean-up runs on first start and daily. Before installing, check what it would delete: any finished download
    that is not starred, queued or loaded and was played over 3 days ago, or downloaded over 14 days ago and not
    played. If that's too much, set "Never" right after installing (the first run happens soon after start), or
    star what you want to keep.
  - Turn on "Download new episodes" on a show you know publishes soon; after its next refresh the new episode
    downloads without a notification (background work), on mobile data too unless "Automatic downloads on Wi-Fi
    only" is on. Older episodes must not download.
  - Settings › Downloads and storage on your 360 dp phone: the new switches and the two clean-up choices read well;
    with a low storage limit the red note appears and nothing is deleted.
  - Mark a downloaded episode played with played-days set to 1, wait a day: it disappears and the download log
    says "Deleted by clean-up: played 1 day ago or more."
- PR: see the `m1-s9b-auto-download` pull request.

### M1-S9a Starred episodes, 98% played, import a list of shows (2026-11-15)
- Plan (written before any code; run unattended, so not approved by the owner):
  - 98%: one rule in `:core:model` (`PlaybackRecord.PLAYED_FRACTION = 0.98`, `countsAsPlayed`), used by
    `PlaybackEngine` and by `EpisodeItem.progress` (no progress bar or "left" text from 98% on). The engine test
    that pins 99% moves to 98% first, with a just-under case.
  - Schema v3: `episodes.starred` (default 0) and `episodes.starredAt`, an index on both; migration 2→3, exported
    `3.json`, a v3 seed in `MigrationSeeds` (the v1 and v2 seeds now also check that nothing is starred). A
    refresh can't touch the columns (`EpisodeFeedFields` doesn't list them). New `EpisodeActionKind.Starred` /
    `Unstarred` for M2 sync (enum names only, no schema change).
  - `StarredRepository` (`Repositories.starred`): `setStarred` (no-op when already so; returns what Undo needs),
    `restore` (Undo puts the old time back, so the list order is kept), `starred(query)` (newest starred first,
    episode or show title, LIKE wildcards escaped), `forFeed`. Each change appends an action in the same
    transaction. `Episode.starredAt` / `starred` in the model.
  - UI: a star `IconButton` on episode rows, the episode page and the full player (not on the notification or lock
    screen: nothing in `:playback` changes). `EpisodeActions.toggleStar` emits a `StarChange`; `StarUndoBar`
    shows the snackbar (AppShell's `SnackbarHost` through `LocalSnackbars`) and Undo calls `actions.undo`.
    Library gets a "Starred" button → `StarredRoute` (search field, list, share); Home a Starred row (only when
    something is starred); the show page a "Starred only" filter chip.
  - Share starred: `StarredShare.text(items)`: title, show, and the item link only when it is http(s) (userinfo
    stripped); enclosure URLs never appear. Sent with `ACTION_SEND` text/plain through a chooser.
  - List import (`:app` `ui/discover/importlist`): `ImportLines.parse` (text ≤ 256 KiB, ≤ 500 lines, each
    ≤ 300 chars after cleaning; bullets and numbering stripped, control/format characters removed, blank and
    duplicate lines dropped; overflow counted, never silently lost). Name lines are matched by
    `ListMatcher` through `AppleSearch` with a `Pacer` (one request per 3 s; Apple allows ~20 a minute); up to
    5 hits are kept so the owner can pick another or skip. URL lines are not fetched before confirmation (SPEC:
    no fetches but the searches): they show the redacted address. Nothing is subscribed until "Subscribe to N".
    Every subscribe from the list uses `ownerTyped = false`, URL lines included (see deviations).
  - Entry points: "Import a list" in Discover (paste field or pick a text file) and text shared into the app
    (`ACTION_SEND` text/plain on `MainActivity`, held in `AppGraph.sharedText` until the import screen takes it).
  - Import file (`:core:data` `importing`): `ImportFile.parse` — JSON `{"format":"podplayer-import","version":1,
    "shows":[{"title","feedUrl"?,"episodes":[{"title","published"?,"starred"?,"played"?,"positionMs"?}]}]}`,
    ≤ 4 MiB, ≤ 500 shows, ≤ 20 000 episodes, strings cleaned and capped, unknown version or format refused.
    `EpisodeMatcher` (show, then normalized title, date as tie-break and within 2 days when given) and
    `ImportApplier` (stars, marks played, sets a position only where the library has none). The list importer
    accepts this file in place of text: its shows go into the same preview; on confirm, shows with episode marks
    are fetched through the gate, applied as a preview (`Subscriptions.subscribe(…, preview)`), then marked.
  - Tests first for each: 98% boundary; migration seed; star/unstar/undo and the action log; backup round trip
    keeps stars; Starred order and search (wildcards); share text without enclosure URLs; line parsing limits;
    matching, pacing, skip, pick another, confirm-only subscribing (no request beyond searches before confirm);
    import file hostile/oversized/wrong-version cases; episode matching by title and date; a Compose test that
    starring from a row shows Undo and Undo unstars.
- Done: everything in the plan. Also Apple Podcasts links (`podcasts.apple.com/…/id123`) in a list are looked up by
  id (`AppleSearch.lookup`, same host, gate, limits and pacing as search); `FeedPreviewer.preview(…, ownerTyped)`;
  a show page's speed still goes to the session when its loaded episode is hidden by the Starred filter.
- Tests added: `PlayedRuleTest` (2); `PlaybackEngineTest.reaching98Percent…` (was 99%); `StarredRepositoryTest` (9:
  flag and time, no-op twice, unstar + Undo keeps order, Undo of a star, played stays played, a refresh keeps the
  star, search by episode/show with `%` and `_` literal, per-show ids, unsubscribe); `MigrationTest` v3 seed (v2
  seed checks nothing is starred); `BackupRoundTripTest` keeps stars and their order; `ImportFileTest` (8: good
  file, wrong format/newer version, broken JSON, > 4 MiB, too many shows/episodes, 100 000-deep nesting, hostile
  values); `EpisodeMatcherTest` (5); `ImportApplierTest` (3: applied, library progress never overwritten,
  idempotent); `ImportLinesTest` (7); `PacerTest` (3); `AppleSearchTest.anAppleLinkIsLookedUpByItsIdOnly`;
  `StarredShareTest` (2); `StarredViewModelTest` (5: row star + Undo, Starred order and search, share text,
  Home row, show filter); `ListImportViewModelTest` (9: paced searches and nothing subscribed before confirm, pick
  another + skip + confirm with `ownerApprovedHost` null, addresses never fetched before confirm and shown
  redacted, Apple lookup, no match / 429 slows pacing / retry, > 500 lines refused with no request, shared text
  taken once, import file with stars and played marks, newer file refused); `EpisodeItemTest` (progress stops at
  98%); `StarUiTest` (Compose: tap the star, Undo bar, Undo unstars).
- Deviations from the spec, and why:
  - Feed addresses in a pasted list subscribe with `ownerTyped = false`, like search matches. SPEC says only that
    search matches are false; but a list can arrive from another app by sharing, which is not the owner typing that
    exact URL (CLAUDE.md), so no private host is approved. A private feed still works through Discover's own
    field. Addresses are not fetched for the preview (SPEC: no fetches before confirming but the searches), so they
    show as a redacted address, "checked when you subscribe"; a bad one shows its refresh error on the show page.
  - A list over 500 shows is refused as a whole rather than cut to 500 (CLAUDE.md: on a breach, reject and say
    why). Overlong lines (> 300 characters) are skipped and counted, not cut (a cut link would be wrong).
  - The import file's shows that carry episode marks are fetched once on confirm (through the gate, no private
    host) so the marks can be applied at once; marks for a show whose fetch fails are applied to whatever episodes
    it has, and the rest are listed as "didn't match" in the summary.
  - Starred search uses SQLite `LIKE`, which ignores case for ASCII letters only ("é" vs "É" differ).
- Manual checks for the owner:
  - Install the debug build: it migrates the library to schema 3 (a backup is taken first). Your stars start empty.
  - Star from a Home row, the episode page and the full player: the star fills at once and an Undo bar appears;
    Undo takes it back. Nothing new on the lock screen or notification.
  - Library › Starred: newest first, search by episode or show name, Share sends a plain list (check it has no
    `.mp3` addresses). Home shows a Starred row once something is starred; a show page's "Starred only" chip.
  - On your 360 dp phone: episode rows now have four buttons (star, play, queue, download) and the player's lower
    row six; check titles still have room and nothing is squeezed.
  - Discover › Import a list: paste a few show names (and an Apple Podcasts link); matches arrive about one every
    3 s; change one, skip one, subscribe. Also share a list from another app (e.g. a note) into Podplayer.
- PR: see the `m1-s9a-starred-import` pull request.

### Fix: the car still started playback (2026-11-13)
- Reported by the owner: the car (an old Sony Bluetooth stereo, no Android Auto) still started playback.
- Evidence from the phone: Android's audio history shows the car's A2DP connection at 15:15:38; the app's log
  shows a cold start at 15:16:00 (Android had killed it for memory), and that episode played to the end. No
  "Ignored Play" line: the gate let it through. The old rule ignored a Play only within 5 s of a cold start or
  10 s of a connection; a cold start opens and integrity-checks the library first, and some cars wait longer.
  The app was also frozen in the background ("BG freezed"), which can delay the connection callback past the Play.
- First fix (installed 2026-11-13): ignore the first outside Play within 2 minutes of any Bluetooth audio output
  connecting. It ignored the car's Play once (22:54 that day, a cold start). The owner then asked for it per
  device and opt-in, since a blanket 2-minute rule could make other people's headphones seem broken; only two car
  starts were on record, too few to tune a shorter global window.
- Done (2026-11-15): `BluetoothPlayGate` arms every Bluetooth output when it connects (or at process start if
  already connected; connected devices are read directly at each Play, so a connection we weren't told about yet
  still counts) but ignores a Play only for devices the owner ticked, by name, in Settings › Playback. Our
  screens always play; opening the app (`MainActivity.onStart` → `ownerIsHere`) cancels what's armed. Every
  device name seen is remembered for the list (`AppSettings.bluetoothDevices`, cleaned and capped: names come
  from nearby hardware); ticked names are `AppSettings.ignoreAutoPlayDevices` (both go into backups). Every
  outside Play is logged with the device and the delay ("Play from …: ignored (automatic Play 7 s after … )"),
  so the window can be tuned from real data later.
- Tests: `BluetoothPlayGateTest` (14): the ticked car's Play 3 s and 30 s after connecting; an unticked device;
  nothing ticked; a cold start that takes 20 s; a connection not yet reported; a car connected over 2 minutes
  ago; own screens; opening the app; a spoofed hint; a disconnected car; names remembered; logging with name
  and delay; through the engine. `AppSettingsTest` +2 (off by default per device; names cleaned, deduplicated
  and capped). `SettingsViewModelTest` +1 (ticking the car among the devices seen).
- Brought up to date with main on 2026-11-17 (settings screen state now also carries the auto-download settings).
- Manual check: connect the car once with this build, then Settings › Playback › tick it. Next car start:
  playback must not start, and Settings › Logs › Playback shows "Play from …: ignored (automatic Play … after
  <car> connected)". Press play on the stereo: it plays. Headphones (unticked) play on the first press.
- PR: see the `fix-car-autoplay` pull request.

### Second follow-up: the M1-S9 checks run on the phone over adb (2026-11-12)
- Done on the owner's phone by driving it over adb (taps from the UI dump, screenshots, the app's debug database):
  - Queue: drag by the handle (order kept after leaving the tab), Play next, Move up, Move down, Remove; the
    owner's queue was restored afterwards. TalkBack's custom actions call the same code (tested; adb can't drive
    TalkBack).
  - Wi-Fi only: with Wi-Fi off, a download waited (JobScheduler showed a NOT_METERED requirement); turning the
    setting off moved it to any network and it ran. It finished (66 MB over mobile data) before it could be
    stopped; the owner was told.
  - Logs: all five tabs; the Playback tab showed the skips, a restore and a live stream-to-file switch. Export
    wrote one file whose only hosts are bare source servers (no paths, queries or tokens).
- Bugs found and fixed:
  1. Export crashed the debug app: `FileProvider.getUriForFile` read the disk on the main thread (StrictMode).
     The link is now built on `Dispatchers.IO`. Robolectric doesn't enforce StrictMode on file access, so this is
     checked on the phone.
  2. Storage limits showed as "11 GB" and "1.1, 2.1, 5.4 … 215 GB": binary GiB in Android's decimal units. The
     limits are decimal GB now (SPEC §9 says "default 10 GB") and read "1 GB … 200 GB" (`storageCapLabel`). An
     owner who never changed the limit goes from 10 GiB to 10 GB.
  3. A download waiting for Wi-Fi showed only "Stop download"; the episode page now says it waits for Wi-Fi (or
     just "Waiting to download").
  4. "1 waiting downloads now use any network" in the app log: singular and plural now.
  5. Settings › Logs had no button (only its text was tappable): a "View logs" button.
  6. Found while checking 3: "Stop download" on a download that hadn't started only cancelled its work, so the
     record stayed "Queued" forever. `DownloadRunner.stoppedBeforeStart` (same per-episode lock as the worker)
     now removes the record when nothing was downloaded, or marks it Paused when part of the file exists, and logs
     Cancelled. A running download still records its own stop.
- Tests: `NetworkSettingMessageTest` (2), `SettingsViewModelTest.storageLimitsReadAsWholeGigabytes`,
  `EpisodeViewModelTest` (+1), `SettingsUiTest.aViewLogsButtonOpensTheLogs`, `WorkersTest` (+2: stopping a
  waiting download with and without part of the file); `AppSettingsTest` now pins 10 GB.
- PR: see the `m1-followup-phone-check-fixes` pull request.

### Follow-up after the owner's M1-S8/S9 phone check (2026-11-12)
- Found on the owner's phone:
  - An Opening Arguments episode wouldn't play: `TooManyRedirectsException: more than 5 redirects`. Its audio URL
    goes through 7 hops (Podtrac, pdst.fm, pscrb.fm twice, Magellan, Claritas, Libsyn, Libsyn's CDN).
  - The show page squeezed "Unsubscribe" to one letter per line on the owner's 360 dp wide screen: the speed
    button and two icons used the whole row.
- Done:
  - Redirect limit 5 → 20 (owner's decision; the same as OkHttp and browsers). Every hop is still re-checked
    against the address filter and the URL policy, so the limit only stops loops. SPEC §3 updated.
  - The show page's controls are a flow row: Unsubscribe moves to the next line when it doesn't fit.
  - Numbered skip icons for every interval Settings offers (owner's request): Media3 has numbered icons only for
    5, 10, 15 and 30 s, so `playback/src/main/res/drawable/ic_skip_{back,forward}_<n>.xml` add 20, 45, 60 (back)
    and 20, 45, 60, 90, 120 (forward), set as the buttons' custom icons; the buttons keep Media3's skip-back/forward
    icon constants for controllers that use them (Android Auto). `SkipIntervals` (`:playback`) is now the one list
    of choices; Settings reads it. The app's player shows the number inside its arrows as text.
- Tests: `RedirectTest` (loop stops at 20; a 7-hop tracker chain is followed; 20 hops still work);
  `ClientConfigTest` default 20; `ShowLayoutUiTest` (Unsubscribe's label keeps its width at 320, 360 and 412 dp);
  `SessionCallbackTest` (every interval Settings offers gets a numbered icon; 20/45 use ours).
  The layout test runs in Robolectric's native graphics mode: in the default mode every label measures a few dp
  wide and the bug is invisible. It fails on the old layout (label 0 dp wide) and passes on the fix.
- Confirmed by the owner on the phone: browsing (Discover search and subscribe, pasted private feed, Home rows,
  mini-player, full player with seek, speed and sleep timer) and the episode page (link dialog, timestamps).
  Skip settings reach the notification (back shows "10"); a 45 s forward uses Media3's plain arrow because it has
  numbered icons only for 5, 10, 15 and 30 s.
- PR: see the `m1-followup-redirects-layout` pull request.

### M1-S9 Player, queue and settings UI (2026-11-12)
- Plan (written before any code; run unattended, so not approved by the owner):
  - `:playback`: the sleep-timer commands (`sleepAfterMinutes`, `sleepAtEndOfEpisode`, `cancelSleepTimer`) join
    `PlaybackControls`, so screens and `FakePlayback` use them like the other commands. No engine change.
  - `:core:jobs` (tests first): `Downloads.applyNetworkSetting()` moves downloads still waiting to the current
    Wi-Fi-only setting (WorkManager `updateWork`, same id, so a waiting download keeps its place and record); it runs
    when the owner changes the setting and on every start (a restored backup can change it).
  - `:core:data` (tests first): `LogExport` writes one text file from the app log files, the crash files and the
    refresh, download and position logs, every line passed through `scrubUrls` again and the total capped.
  - `:app` (view-model tests first, then Compose UI tests):
    - Full player (`PlayerRoute`; the mini-player opens it): artwork, title, show, seek bar with elapsed/remaining,
      back/play/forward, speed sheet (global or this show), sleep-timer sheet (5–120 min, end of episode, cancel,
      remaining time), queue, download, and a link to the episode page. All playback state from the session.
    - Queue screen: the database queue, a drag handle per row (reorder by dragging, committed to the database on
      release), and Move up / Move down / Play next / Remove as menu items and as accessibility custom actions.
    - Settings: Appearance; Playback (global speed, skip back/forward, rewind after pause); Downloads and storage
      (usage, cap, Wi-Fi only); Backup and restore (as built in S4); Logs (viewer with App, Playback, Downloads,
      Refresh and Crashes tabs; Playback shows the app log's playback lines such as "Ignored Play from …" next to the
      position log; Export writes the file only when tapped and shares it through a non-exported `FileProvider`);
      About (version, MPL-2.0, open-source licenses list).
  - Tests: queue reorder by drag and by the accessible actions, settings persist (read back through a new
    `AppSettings` over the same file), the Wi-Fi-only change reaching waiting downloads, log export redacted and not
    written before Export is tapped, player and sheet commands, the playback lines in the log viewer.
  - Not planned: the reason code for refresh/download log rows (PROGRESS "Later"). It needs a schema bump and
    migration in a UI session; the rows stay English text, which the log viewer shows as is.
  - New icons: Material Symbols `replay`, `forward_media`, `bedtime`, `drag_handle`, `more_vert` (Apache-2.0,
    THIRD_PARTY.md). No new library.
- Done:
  - Player (`PlayerRoute`, opened from the mini-player): artwork, title, show, seek bar (the drag shows the finger's
    spot and seeks once on release, held to the episode), elapsed and remaining, back / play / forward with the
    configured seconds in their descriptions, speed sheet (every show or this show only, "use the default for this
    show"), sleep-timer sheet (5–120 min, end of episode, turn off, time left), queue toggle, download, open the
    queue, episode details. Length falls back to the download's or the feed's while the session doesn't know it.
  - Queue tab: the database queue with the playing episode marked; a drag handle per row (the row follows the
    finger, swaps past half a neighbour, and one `move` is written on release); a row menu and accessibility custom
    actions for Move up, Move down, Play next and Remove. `QueueRepository.shift` and `playNext` work from the
    database order inside a transaction, so quick taps don't act on a stale screen.
  - Settings, one scrolling page: Appearance; Playback (default speed, skip back, skip forward, rewind after a long
    pause with its seconds and minutes); Downloads and storage (Wi-Fi only, storage limit 1–200 GiB, usage of
    finished and partial downloads, free space); Backup and restore (as before); Logs; About (version, MPL-2.0 with
    a link to its text, open-source licenses page).
  - Wi-Fi only: `Jobs.setDownloadsWifiOnly` stores it and `Downloads.applyNetworkSetting` moves every waiting
    download to the new network rule with WorkManager `updateWork` (same id, same record). It also runs on every
    start, since a restore can change the setting.
  - Logs: tabs App, Playback (the app log's `Playback` lines, such as "Ignored Play from …", merged by time with the
    position log, causes from `strings.xml`), Downloads and Refresh (events and outcomes from `strings.xml`, with
    episode and show titles), Crashes. Export (`LogExport` in `:core:data`): one UTF-8 file of the app log, crash
    files, refresh, download and position logs, every line through `scrubUrls` again, capped at 12 MiB; written to
    `cache/exports/` (older export removed) only when Export is tapped, then shared with `ACTION_SEND` through a
    non-exported `FileProvider` limited to that folder, with a read grant.
  - `PlaybackControls` gained the sleep-timer commands. The Queue placeholder is gone.
- Tests added (37 test methods):
  - `:core:jobs` (2): `WorkersTest` a Wi-Fi-only change moves a waiting download both ways keeping its id and
    record; finished work is left alone.
  - `:core:data` (6): `LogExportTest` 4 (every log in the export with every URL redacted, including rows written
    unredacted; headings on an empty phone; the size cap; viewer reads newest app lines and crashes newest first,
    redacted); `LibraryRepositoriesTest` +2 (`shift` from the database order and at the ends; `playNext`).
  - `:app` (29): `PlayerViewModelTest` 7, `QueueViewModelTest` 7, `SettingsViewModelTest` 5 (defaults; every
    playback and download setting written from the screen and read back after a restart over the same files;
    rewind values kept; usage; one Wi-Fi change per tap), `LogsViewModelTest` 4 (app tab redacted; playback tab with
    "Ignored Play from" and the position log; download, refresh and crash tabs; nothing written for export until
    `export()`, then redacted, and a second export replaces the first), `QueueUiTest` 3 (accessible Move up/down,
    the row menu's Play next and Remove, dragging the handle down two rows and up three), `SettingsUiTest` 3 (every
    section and setting reachable, the Wi-Fi switch goes through the jobs, logs are shared only after Export with a
    `content://…logexport` URI, a read grant and a redacted file).
  - Test support: `HostActivity`, `waitInRealTime` and `CloseAfter` are shared test helpers; `BrowseTestEnv.close`
    now closes on another thread while the main looper runs (a view model's write finishing on the main thread
    deadlocked a blocking close).
- Deviations from the spec or the plan, and why:
  - A download already running when Wi-Fi only is turned on keeps going on the network it has; the new rule applies
    if it has to run again. Stopping it would mark it Paused ("You stopped the download") while it waits, which is
    misleading; the owner can stop it on the episode page.
  - The reason code for refresh/download log rows was not done (see Plan); the viewer shows the stored English text
    under a translated event or outcome.
  - The player is a full screen without the bottom navigation (a back arrow returns), and the mini-player now opens
    it instead of the episode page; the episode page is one tap away from the player.
  - The licenses page is a hand-kept list in `LicensesScreen.kt` (no licenses plugin: the usual one is Google Play
    services). It names each library and its license, not the full license texts.
- Manual checks for the owner (phone, debug build):
  1. Play an episode, tap the mini-player: the player opens with artwork, times and controls. Drag the seek bar:
     it jumps once when you let go. Back / forward skip by your settings.
  2. Tap the speed (e.g. "1.0×"): pick "This show only" then 1.5×; another show still plays at the default. Open the
     sheet again: "Use the default for this show".
  3. Tap the moon: 5 minutes; the time left shows under the controls and counts only while playing. Open it again:
     "Turn off the timer". Try "End of this episode".
  4. Queue tab: add four episodes; drag one by its handle (≡) two places down; it stays there after leaving the tab.
     Use ⋮ › Play next and Remove. With TalkBack, swipe up/down on a row for Move up / Move down.
  5. Settings › Playback: set skip back 10 s and forward 45 s: the notification's buttons change. Turn on rewind
     after a long pause.
  6. Settings › Downloads: start a download on mobile data with Wi-Fi only on (it waits), turn Wi-Fi only off: it
     starts. Change the storage limit; check the usage line.
  7. Settings › Logs: each tab shows entries (after the car connects, Playback shows "Ignored Play from …"). Tap
     Export logs: the share sheet opens; share to a notes or mail app and check that feed addresses have no `?token`.
  8. Settings › About: the license link opens mozilla.org in the browser; Open-source licenses lists the libraries.
  - No phone was connected during this session, so the app was not installed or launched here.
- PR: #13 (`m1-s9-player-queue-settings`).

### M1-S8 Browsing UI (2026-11-12)
- Plan (written before any code; run unattended, so not approved by the owner):
  - `:playback` (tests first): `playEpisode(id, startAtMs)` so a timestamp in the notes starts its episode at
    that spot; playing the episode that is already loaded doesn't reload it (no jump back to the last save);
    artwork for the playing episode when it isn't cached yet (fetched through the gate and sandbox, then the
    session's metadata updated without interrupting playback, PROGRESS "Later" S8/S9); a `PlaybackControls`
    interface over `PlaybackClient`, so screens can be tested with a fake session.
  - `:core:data` (tests first): playback records for a feed and for a list of episodes (played and progress in
    lists), each feed's newest episode date (Library sort), Library layout and sort in `AppSettings`.
  - `:app`:
    - Show notes: `RichText` to `AnnotatedString`; tapping a link shows its destination first and opens the
      browser only after a confirmation (scheme re-checked); timestamps seek within the episode.
    - Discover: one field. Search terms go to Apple's search (SPEC §12 URL) through `NetGate`; pasted or typed
      feed URLs get a preview (fetched through the gate with the typed host approved, parsed with the feed
      parser) and subscribe with `ownerTyped = true`; search results and OPML imports with false. OPML import
      through the system file picker with a size limit, a preview and a confirmation.
    - Home (Continue card, New episodes rows with play, queue, download; Your shows row), Library (grid/list,
      sort), show page (episodes, sort, per-show speed, refresh, unsubscribe), episode page (notes, play, queue,
      download, mark played), mini-player above the navigation when something is loaded.
    - Offline: a network watcher; clear messages on screens that need the network; downloads stay playable.
    - View models (plain AndroidX `ViewModel`s built from `AppGraph`); they only observe `PlaybackControls` and
      send commands.
  - Tests: view-model tests for every screen (Robolectric, a real `DataLayer` in a temp folder, a fake session
    and fake network); Compose UI tests for subscribe-by-URL and for the mini-player appearing when playback
    starts; unit tests for the notes conversion, input classification, Apple search parsing and URL building,
    OPML reading limits.
  - New libraries, all on the SPEC §2 allowlist: Compose `ui-test-junit4` and `ui-test-manifest` (AndroidX test
    libraries) for the UI tests, `lifecycle-viewmodel-compose` (AndroidX lifecycle). Verification metadata
    regenerated per README. (What changed during the build is under "Deviations".)
- Done:
  - Home: Continue card (the session's episode, else the last one started), New episodes (newest unplayed across
    shows, 20, rows with play/pause, queue, download), Your shows row, refresh all; an empty library offers Discover.
  - Discover: one field. Words search Apple (`https://itunes.apple.com/search?media=podcast&entity=podcast&term=…`,
    nothing else in the request) through `NetGate` with no private host approved; the answer is read under a 2 MiB /
    30 s limit, every feed URL goes through the URL policy, titles are cleaned (control and bidi characters) and capped,
    50 results at most, artwork only http(s). An address (`scheme://…`, or a bare host like `feeds.example.com/rss`,
    given https) gets a preview fetched through the gate with the typed host approved and parsed by the feed parser;
    Subscribe stores it with `ownerTyped = true`, applies the preview's episodes at once, asks for a refresh and opens
    the show. Search results subscribe with `ownerTyped = false`. OPML import: system file picker, read under the OPML
    limit (20 MiB, never much past it), preview (count, entries left out, first 20 titles), "Subscribe to all" with
    `ownerTyped = false`, then a summary. Offline: search and preview send nothing and say so. Plain messages for
    every failure (no URL is ever quoted).
  - Library: grid or list, sort by title, newest episode or recently subscribed (both choices are settings), refresh.
  - Show page: header with "not secure" for http feeds, sanitized description (links confirm first), per-show speed
    (Default or 0.8–3.0×; while one of the show's episodes is loaded it goes through the session, otherwise it is
    stored for the show), newest/oldest first, refresh, unsubscribe with confirmation (downloads deleted first).
  - Episode page: sanitized notes as an `AnnotatedString`; a link shows its destination domain and opens only after
    "Open" (scheme re-checked right before; mailto opens a mail app); timestamps play the episode from that spot;
    play/pause, queue, download / stop / delete / retry, mark played or unplayed; a warning when offline and not
    downloaded. Notes over the sanitizer's limits show a plain message and are logged.
  - Mini-player above the navigation while the session has an episode: artwork, title, show, progress, play/pause;
    tapping opens the episode page.
  - Offline: `NetworkStatus` (ConnectivityManager, `ACCESS_NETWORK_STATE`); a banner on every browsing screen;
    everything browsable is local, so downloads still list and play.
  - `:playback`: `playEpisode(id, startAtMs)` (`ARG_START_MS`); playing the loaded episode again no longer reloads it
    from its last save (it could jump back up to 10 s); artwork not yet cached is fetched for the playing episode
    (and for the next one when it starts) and put into the item's metadata in place, without touching the audio. For
    that, items now carry the policy's canonical stream URI, the same one the source opens. `PlaybackControls`
    interface over `PlaybackClient`; a command sent before the session connected is sent once it does.
  - `:core:data`: playback records for a feed or a list of episodes, each feed's newest episode date, Library layout
    and sort settings (backed up with the others). No schema change.
  - 12 Material Symbols icons (THIRD_PARTY.md). The Discover placeholder is gone; the Queue tab says plainly that its
    screen comes next (S9).
- Tests added (63 test methods):
  - `:playback` (9): `PlaybackEngineTest` +7 (timestamp starts its episode there and logs a Seek; timestamp in the
    loaded episode seeks without reloading; playing the loaded episode keeps its position; a timestamp past the end
    is held to the episode; uncached artwork is fetched and shown without rebuilding the source; cached artwork is used
    as is; the next episode's artwork when it starts), `CommandMatrixTest` +4 commands (23 × 7 states),
    `SessionCallbackTest` +1, `GatedMediaSourceFactoryTest` +1 (new metadata updates stream and file sources in place,
    including a URL whose canonical form differs from the feed's text).
  - `:core:data` (4): records for a feed / for ids, newest episode dates, Library layout/sort defaults, persistence
    and fallback for unknown stored values.
  - `:app` (50): `NotesTextTest` 6 (styles, link reports its real destination, `javascript:`/`intent:` never links,
    timestamps seek, description without timestamps, lists and quotes), `LinkIntentTest` 3, `DiscoverInputTest` 5,
    `AppleSearchTest` 6 (exact request, only usable feeds, hostile text, 50 cap, broken answer and no network, empty
    term sends nothing), `FeedPreviewerTest` 7 (typed host approved, refused scheme never fetched, web page, network
    error, OPML preview, oversized OPML stops reading, unreadable files), view-model tests for Home 5, Discover 5,
    Library 2, Show 5, Episode 4 (Robolectric, a real `DataLayer` in a temp folder, a fake session that reports
    state like the real one, a fake gate), and `BrowseUiTest` 2 Compose UI tests (subscribe by typed URL with the
    host approved; the mini-player appears when the session starts playing and sends pause).
- Deviations from the spec or the plan, and why:
  - `ui-test-manifest` was not added after all: it puts an exported empty activity into the debug build the owner
    uses daily. The UI tests register their host activity with Robolectric instead.
  - Espresso core raised to 3.7.0 for tests (`ui-test-junit4` brings 3.5.0, which can't idle on Robolectric's SDK 37
    jar: `InputManager.getInstance` is gone). AndroidX test library, test classpath only, pinned in the catalog.
  - A subscribed preview is applied at once and then refreshed through WorkManager, so the feed is fetched twice;
    the refresh is what records validators and permanent redirects.
  - The Queue tab stays a placeholder (S9 builds it), so queued episodes are visible only as checks on rows.
  - Search results' artwork is fetched from Apple's image servers (through the gate and sandbox): SPEC §12 asks for
    art in results, and it is part of "Apple's podcast search when the owner searches".
  - "Offline" means no network with the internet capability; a captive or unvalidated Wi-Fi counts as online, so a
    LAN-only server stays reachable.
  - The OPML picker offers every file type (OPML files arrive with all sorts of MIME types); the parser decides.
- Manual checks for the owner (phone, debug build; no phone was connected during this session, so the app was not
  installed or launched here):
  1. Discover → type a show name → Search: results with art; Subscribe on one; it shows "Subscribed"; tap it →
     the show page fills after the refresh.
  2. Discover → paste a feed URL (your private one too) → Preview feed: title, author, episode count, latest titles
     ("Not secure" for http) → Subscribe: the show page opens with its episodes.
  3. Discover → Import OPML file → pick an export from another app: count and titles shown; Subscribe to all → the
     summary; Library lists them.
  4. Home: Continue card, New episodes, Your shows. Tap play on a row: the mini-player appears; pause from it and from
     the lock screen and see both follow. Tap the mini-player: the episode page opens.
  5. Episode page: tap a link in the notes → the dialog names the real domain; Open goes to the browser. Tap a
     timestamp → plays from there. Mark played / unplayed; queue; download, then Delete download.
  6. Show page: set the speed to 1.5× for the show while one of its episodes plays (the speed changes at once), then
     Default. Unsubscribe → confirmation → back to the previous screen.
  7. Library: switch grid/list and each sort; restart the app: the choices stay.
  8. Airplane mode: the offline banner on every screen; search says nothing was sent; a downloaded episode plays.
  9. Play an episode whose artwork you never opened in the app: the lock screen gets the artwork a moment later
     without the audio skipping.
- PR: #12 (`m1-s8-browsing-ui`).
- CI fix: `ShowViewModelTest.refreshAndUnsubscribe` was flaky (the fake records `unsubscribe` before Room's delete
  commits); it now waits for the feed to be gone, and the Discover search-subscribe test waits for the refresh call.

### M1-S7 Playback service (2026-11-11)
- Plan (approved by the owner with changes: 99% counts as played; a longer stream buffer; always prefer the
  downloaded file without glitches; ignore the Play the owner's car sends on connect):
  - `:playback`: `PlaybackService` (MediaLibraryService), `PlayerFactory` (SPEC §10 player), a gated media source
    factory, `PlaybackEngine` (queue projection, positions, speed, skip, sleep timer, file preference, position
    log), `PodPlayer` (what controllers see), `SessionCallback` (who may do what), `BluetoothPlayGate`,
    `PlaybackClient` (our screens' controller), `RoomPlaybackStore`.
  - `:core:data`: position log table (schema v2 with migration and seed), playback settings in `AppSettings`,
    the current episode in `DeviceSettings`.
  - `:app`: `PlaybackHost`, the playback client in `AppGraph`, player controls, queue and position log on the
    Developer screen.
  - Tests first for every rule; then the phone check from the session's "Done when".
- Done:
  - Player (SPEC §10): speech audio attributes with focus handling (pauses, never ducks; resumes after a transient
    loss), pause on becoming noisy, network wake mode while streaming and local for files, MP3 index seeking for
    files, constant-bitrate seeking for streams, the stream buffer above.
  - Network: streams go through `NetGate` with the feed's owner-approved host; a non-http(s) stream URL or an item
    without our tag gets a source that never opens.
  - Queue: the player holds the current episode at index 0 plus the next queued one, rebuilt on every queue or
    download change without touching the playing item. End of an episode: played, out of the queue, next starts.
    The last episode ending leaves nothing loaded.
  - Positions saved on pause, stop, seek, focus loss (transient too), becoming noisy, every 10 s while playing and
    on service destroy (written in a process-wide scope so it isn't cancelled with the service). Resume is exact;
    the optional rewind-after-pause setting is off by default.
  - Speed: global, per-show override wins, pitch kept. Skip back/forward 15/30 s, configurable, clamped to the
    episode; next/previous from cars and headsets skip.
  - Sleep timer in the service: 5–120 min with a 10 s fade, or end of episode (stops at the boundary with the
    next episode loaded at 0). The minutes count listening time only: a pause (a call) doesn't use them up.
  - Position log: every seek, skip, restore, rewind, next episode, file switch, fallback and player adjustment,
    plus "unexplained" jumps the player didn't report; capped at 2,000 rows, no foreign key.
  - Playback resumption: `MediaButtonReceiver` and `onPlaybackResumption` (current episode, else queue head).
  - The car's Play: `PodPlayer.play()` asks `BluetoothPlayGate`, using the controller Media3 reports for the
    request (every path, including a cold start through the media button receiver, sets it). Our screens connect
    with a hint from our own uid; the notification and Media3's media-button caller don't count as our screens.
  - Session security: the service is exported (lock screen, Bluetooth, Auto). Custom commands only for our
    screens; items from any controller are looked up by episode id and their URIs and start positions ignored.
  - Notification and lock screen: Media3's default notification with skip back/forward buttons (icons match 5,
    10, 15 or 30 s; generic otherwise). The session's bitmap loader is `ArtworkBitmapLoader`; item artwork is a
    sandbox cache URI or nothing.
  - The engine ticks (250 ms) only while audio plays or a sleep timer runs, so a paused player never wakes the CPU.
  - Developer screen: Play and Add to queue on episodes; a player strip (play/pause, back, forward, seek slider,
    speed with "this show only", sleep timer); the queue; the position log. The keyboard now closes on Subscribe.
- Tests added (63 new test methods; the command matrix alone checks 133 command/state pairs; plus
  `HostileBackupTest` made version-independent, since it hard-coded schema version 1):
  - `:playback` (55): `PlaybackEngineTest` 26 (queue projection, end of episode, last episode, 99%, every save
    rule, process death within 10 s and no auto-start, exact resume, rewind-after-pause decision and a logged
    rewind, speeds, skips, car next/previous, file preference, file switch at pause, broken-file fallback,
    resumption, unknown and played episodes), `SleepTimerTest` 6 (fade watched step by step, pausing doesn't use
    the timer, cancel during the fade, end of episode with and without a next one, range), `CommandMatrixTest` (19 commands × 7 states, each on a fresh engine),
    `BluetoothPlayGateTest` 7, `JumpDetectorTest` 2, `GatedMediaSourceFactoryTest` 5 (real `NetGate`, local
    server, real extractors), `SessionCallbackTest` 6, `PlaybackServiceTest` 2 (restored paused with buttons,
    position saved on destroy; the session's bitmap loader refuses remote URIs and raw bytes).
  - `:core:data` (8): `AppSettingsTest` +4 (playback defaults, persistence, clamping, wrong types),
    `DeviceSettingsTest` 2, `LibraryRepositoriesTest` +2 (position log); plus a `MigrationTest` seed for v2.
  - Test timing: Media3's fake clock advances by itself while a test waits (seconds past a target while
    playing; up to ten minutes in one step while paused, to the player's next scheduled check). So tests reach
    exact positions by seeking, check logged jumps rather than live positions, and watch volume changes as they
    happen. Media3's `play().untilPosition` turned out not to be reliable here and isn't used. All `:playback`
    tests passed three runs in a row and the full empty-home run.
  - Debug and release `DeveloperScreen*Test` now cover `DeveloperPlayerKt`.
- Deviations from the spec, and why:
  - Schema v2 for the position log (the session's one schema change). A phone on v1 backs up, then migrates.
  - The read-ahead cache is the player's memory buffer, not a disk cache: simpler, and enough for 15 minutes.
  - Guava's `Futures`/`SettableFuture` are used directly in `SessionCallback`: Media3's session API returns
    `ListenableFuture`. Guava already comes with Media3; `kotlinx-coroutines-guava` would have been a new library.
  - The Android Auto tree is an empty root until S10.
  - The sleep timer counts listening time, not clock time (SPEC §10 doesn't say). Chosen during the session so a
    phone call doesn't eat the timer and a paused player never wakes the CPU; the owner can ask for clock time.
  - The planned forbidden-API rule against building remote `MediaItem`s outside `:playback` was left out: a text
    rule can't tell remote URIs from others, and the guarantee lives at runtime instead (the media source
    factory opens only items carrying our tag, which only `:playback` builds; tested).
  - Media3's test utilities bring Truth, Mockito and Media3's transformer artifacts onto the `:playback` test
    classpath only.
- Manual checks for the owner (phone, debug build):
  1. Developer → open a show's episodes → Play. The notification and lock screen show the episode with back 15,
     play/pause and forward 30; pause, skip and resume from the lock screen.
  2. Pause, then `adb shell am kill us.dikarya.podplayer`; press play on the lock screen (or headset): it resumes
     where it stopped. (While playing, Android may refuse to kill a foreground service; pause first.)
  3. Unplug headphones or turn off Bluetooth earbuds mid-play: it pauses. Reconnect: it stays paused.
  4. In the car: connect; the car's automatic Play is ignored. Press play: it plays. (Position log and app log
     show "Ignored Play from …".)
  5. A phone call or a navigation prompt pauses and then resumes; a 60-second interruption resumes too.
  6. Sleep timer 5 min: the last 10 s fade, then pause. End of episode: stops with the next episode ready.
  7. Stream an episode, then download it from the same screen; after the next pause the position log shows
     SwitchToFile and playback continues from the file.
- Confirmed by the owner on the phone (2026-11-11): Play from the Developer screen; pause, skip and resume from
  the lock screen; after `am crash` the process restarted with the episode loaded at the exact paused position
  (3:38), not playing, and Play on the lock screen resumed from there. The database upgraded to v2 after a backup.
  Still open: checks 3 to 7 (headphones, the car, calls and prompts, sleep timer, stream-to-file switch).
- PR: #11 (`m1-s7-playback-service`).

### Review pass over M1-S1 to M1-S6 (2026-11-09)
A separate session reviewed every file on `main` after the S6 merge (the S2 review's findings first, then all
code added by S3 to S6) and fixed what it found. No new dependency; CLAUDE.md, SPEC.md and `.claude/` untouched.
- Done:
  - `:core:net`: response bodies are read off OkHttp's dispatcher. `awaitResponse` ran the body read inside the
    `onResponse` callback, which holds a dispatcher slot (five per host, 64 in all) until it returns, so five
    downloads from one tracker host queued every other fetch to that host for hours, a queued `fetch()`'s total time
    limit only started once it ran, and the download stall watchdog could fire on a call that was only waiting for
    a slot. Now the callback hands over the response headers and the body is read on `NetGate.transferDispatcher`
    (`Dispatchers.IO`), with the same cancellation guarantee: the call is cancelled, and nothing writes to the
    caller's files after the caller has returned.
  - `:core:net`: a 206 that is shorter than asked for but says so in `Content-Range` (servers that cap range sizes)
    is continued within the same download (at most 4,096 pieces of at least 64 KiB each) instead of ending as a
    "network" failure per piece, which after five attempts would have given up. A body that ends before its
    announced end stays a resumable failure, now with an accurate message. `DownloadResult.Complete.resumedFrom`
    is where the whole download resumed, not the last piece.
  - `:core:net`: `RedirectChain.downgraded` (an https hop to http) for the S8 "not secure" marker.
  - `:core:feed`: the show-notes sanitizer trimmed trailing brackets off bare URLs by recounting every bracket in
    the URL for each one dropped (quadratic), with no time check in between: a note holding a URL followed by
    200,000 brackets hung the sanitizer for minutes. Linear now.
  - `:core:data`: after a restore, a download record whose finished file isn't the size the record says is dropped
    (this phone's file under an id the restored library gave to a different episode would otherwise play as that
    episode), and media files no remaining record owns are deleted; they took space outside the storage cap.
  - `:app`: the invariant handler is installed from `PodplayerApp`'s constructor, before ContentProviders run and
    before the sandbox-process check, so a release build never crashes on a violated invariant whoever hits it
    first. Until the log exists it writes to logcat.
  - `build-logic`: forbidden-API rules widened. `android-in-plain-module` also catches fully qualified `android.*`
    and any `androidx.*`; new `other-network-apis` (DownloadManager, platform MediaPlayer, `java.net` sockets and
    `URL`, socket channels); `image-decoding` adds ExifInterface, Movie, `BitmapDrawable` constructors, Icon from
    data, file or URI, and `setImageURI`; new `coil-decoders` (coil-gif, coil-svg, coil-video and their decoder
    classes). The closed-dependency denylist bans the coil-gif, coil-svg and coil-video artifacts.
  - CI: pushes only run for `main`; a pull request branch no longer runs twice.
- Review findings that needed no change (recorded so nobody re-checks them): the three-layer address filter and the
  per-policy connection pools are correct; the redirect interceptor closes bodies before re-entering the chain; the
  XML pre-pass, parsers, OPML, episode merge, Room layer, backups (archive limits, staging, validation), image
  sandbox (client, output check, decoder, provider) and workers hold their limits and redact as CLAUDE.md asks.
  Tests were sampled, not read in full.
- Tests added (17, one extended; 664 test runs in all, every one passing): `ClientConfigTest` six slow bodies on one
  host don't hold up a seventh request (fails on the old code); `RangeDownloaderTest` capped pieces are continued
  with the accepted `If-Range`, tiny pieces are not, a body shorter than its Content-Range is a resumable failure;
  `RedirectTest` another port on the approved host is followed without credentials, the chain reports a downgrade
  (built by hand: MockWebServer has no TLS and `okhttp-tls` isn't allowlisted); `ShowNotesTest` 200,000 brackets
  trim in linear time, opened brackets are kept; `BackupRoundTripTest` extended with a wrong-size record and an
  orphan file; `ReleaseInvariantHandlerTest` (logs, never throws, installed by the constructor),
  `DebugInvariantHandlerTest` (throws); `ForbiddenApiCheckTest` and `ClosedDependencyCheckTest` one test per new
  rule, with nine new samples.
- Deviations from the spec, and why: none. Two S2 design choices the review flagged for the owner are under
  "Questions for owner"; they don't block any session.
- Manual checks for the owner: none beyond CI. On the phone, a show whose host caps range sizes should now show one
  "Completed" line in the download log instead of a run of failures.
- PR: #10 (`m1-review-fixes`).

### M1-S5 follow-up: MetadataRetriever probe (2026-11-09)
- Asked: switch `AudioProbe` to `MetadataRetriever` from `media3-inspector` (allowed in SPEC §2 since PR #7).
- Done: read the 1.11.1 sources (`androidx.media3.inspector.MetadataRetriever`: `Builder(context, mediaItem)`,
  `setMediaSourceFactory`, `retrieveTrackGroups()`, `retrieveDurationUs()`, `close()`). Tried it on the probe
  inputs with a file-only `ProgressiveMediaSource.Factory` (no `DefaultDataSource`, so no HTTP path). It's worse
  on two rules (memory limit; audio with no stated duration), so I stopped as asked. The probe is unchanged, and
  so are the catalog, build files and verification metadata (no new dependency, nothing to regenerate). Details
  and options are under "Questions for owner".
- Tests added: `AudioProbeTest` +2 (16 now): audio with no stated duration is measured; a declared video track
  that never comes is refused as Video. Both pass on the current probe. `TestAudio.flv` builds the FLV in test
  code.
- Docs: owner decisions recorded (backup keeps the owner-approved host; `media3-inspector` allowed), and the
  matching open-choice wording removed from M1-S4, M1-S5 and Later.
- Manual checks for the owner: none (no app change).

### M1-S6 Image sandbox (2026-11-09)
Plan (written before any code; tests first for every rule):
- Scope: `:core:imagesandbox` (isolated decode service, client, image cache, Coil setup, artwork content
  provider), a Media3 `BitmapLoader` in `:playback`, wiring, the sandbox-process start guard and artwork on the
  Developer screen in `:app`, forbidden-API rules in `build-logic`. SPEC §6, §11 (artwork), §14 (image corpus);
  CLAUDE.md security rules; PROGRESS "Later" item for S6 (artwork uses the feed's owner-approved host). LESSONS has
  no image row; each CLAUDE.md image rule becomes a test or a guardrail below.
- Dependencies (all allowlisted, versions re-checked today: Coil 3.6.3, Media3 1.11.1 are current stable):
  `coil-core` in `:core:imagesandbox` (no network artifact; Coil's service loader switched off), `coil-compose`
  in `:app`, `media3-session` in `:playback` (for `BitmapLoader`). Robolectric (already verified) for the
  `:core:imagesandbox`, `:playback` and `:app` tests, with native graphics so the real platform decoders run in
  tests. Verification metadata regenerated from an empty Gradle home.
- Process boundary, in `core/imagesandbox/src/main/`:
  - `aidl/.../ipc/IImageSandbox.aidl`: one call, `decode(in SharedMemory input, in SharedMemory output, int
    maxSidePx)`, returning the output length or a negative refusal code. Input is a read-only shared-memory copy
    of the fetched bytes; output is a fixed-size region the main process created, so the sandbox can't send more
    than that.
  - `AndroidManifest.xml`: `ImageSandboxService` with `isolatedProcess="true"`, `exported="false"`,
    `process=":imagesandbox"`; `ArtworkProvider` not exported, `grantUriPermissions="true"`.
  - `sandbox/` (the only place decoders may appear): `ImageSandboxService` (binder, one decode at a time, a
    watchdog that kills its own process after 4 s), `SandboxDecoder` (refuses to run unless
    `Process.isIsolated()`; input ≤ 10 MiB; sniff: PNG, JPEG, GIF, WebP only, SVG and everything else refused;
    `ImageDecoder` header callback refuses > 8,000 px a side; target size ≤ 1,024 px; software allocator, sRGB;
    partial images refused; first frame of animations; re-encode PNG when there is alpha, else JPEG).
- Main process:
  - `ImageFormat.kt`: magic-byte sniffing shared by both sides (no decoding).
  - `client/SandboxClient.kt`: binds with an explicit component, one request at a time, 5 s limit on bind plus
    decode, any exception or `DeadObjectException` is a crash result (never thrown), a timeout unbinds (Android
    kills an isolated process once nothing is bound) and the next request binds a fresh one; idle unbind after
    30 s; counters for the Developer screen.
  - `client/OutputCheck.kt`: the sandbox is treated as hostile too. Its output is copied out of shared memory
    first, then checked structurally without decoding (PNG: signature, IHDR, every chunk length and CRC, ends at
    IEND; JPEG: SOI, segment walk, SOF size, EOI), ≤ 1,024 px a side, size cap. Only then is it cached.
  - `cache/ImageCache.kt`: `cacheDir/artwork/<sha256 of URL>.png|.jpg`, atomic writes, size cap with oldest-first
    eviction, failure memory per URL that survives restarts (24 h for refusals, crashes and timeouts; 1 h for
    network errors). `ArtworkFile` can only be made by the cache.
  - `Artwork.kt`: URL policy (http/https), fetch through `NetGate.fetch(BodyLimit.IMAGE)` with the feed's
    owner-approved host, sniff, sandbox, output check, cache; one fetch per URL at a time; results `Ready(file)`
    or `Unavailable(reason)`; redacted log lines.
  - `coil/`: the app's only Coil `ImageLoader`: no disk cache, service loader off, and a first interceptor that
    refuses every request whose data isn't an `ArtworkFile` of the cache (URLs, `data:`, content and file URIs,
    raw files, bytes, bitmaps) or that carries its own fetcher or decoder.
  - `provider/ArtworkProvider.kt` and `ArtworkUris`: `content://<package>.artwork/<name>`, read-only, serving
    cache files only (name pattern, no traversal). `artworkUriFor(url)` returns such a URI or null, never a
    remote URL. `loadBitmap(uri)` loads only those URIs, through the guarded Coil loader.
  - `ImageSandbox.kt`: builds it all for `AppGraph`; `isSandboxProcess()`.
- `:playback`: `ArtworkBitmapLoader` (Media3 `BitmapLoader`): `decodeBitmap(bytes)` always fails (embedded
  artwork from audio files is never decoded in the app process), `loadBitmap` accepts artwork URIs only,
  `loadBitmapFromMetadata` ignores artwork bytes. S7 sets it on the session.
- `:app`: `PodplayerApp` returns right after `super.onCreate()` in the sandbox process (Android runs the
  Application class there too: no StrictMode, database, WorkManager or crash file in it), implements Coil's
  `SingletonImageLoader.Factory` with the guarded loader; `AppGraph.images`; `ui/artwork/ArtworkImage.kt`
  (placeholder until `Ready`). Developer screen: artwork on feed and episode rows, sandbox counters, cache size,
  "Clear image cache".
- `build-logic` forbidden-API rules: `image-decoding` narrowed to `:core:imagesandbox`'s `sandbox/` package (and
  its tests); new `coil-loader-outside-imagesandbox` (`ImageLoader.Builder`, `ImageLoader(`) and
  `media3-untrusted-artwork` (`setArtworkData`, Media3's data-source and simple bitmap loaders). Robolectric's
  temporary files move from `/tmp` to the build folder.
- Tests first:
  - Decoder (Robolectric native graphics, images generated in test code): valid PNG with alpha, opaque JPEG
    scaled to 1,024, small image kept, WebP, animated GIF (first frame); truncated PNG and JPEG, header over
    8,000 px, decompression bomb (20,000² PNG of a few KB) refused quickly, an 8,000² bomb inside the limits
    decoded to 1,024 px, SVG (plain, with XML prolog, BOM), HTML, random bytes, empty, 10 MiB + 1; refusal when
    not in an isolated process.
  - Service through its binder: shared-memory round trip, refusal codes, oversized input not mapped, small output
    region, watchdog kill on a slow decode.
  - Output check: valid outputs pass; too large, bad CRC, truncated, trailing bytes, wrong magic, GIF/SVG, JPEG
    without EOI or with a huge SOF refused.
  - Client: success; `DeadObjectException` and runtime exceptions become crash results and the next request
    binds again; a hang times out and unbinds; bind failure; bad lengths; counters.
  - Pipeline (MockWebServer behind the gate, a recording fake sandbox): every hostile input (truncated,
    oversized, mislabeled, bombs, SVG) goes only to the sandbox and ends as a placeholder with nothing cached; a
    sandbox that answers with hostile output (a bomb, an SVG, a 2,000 px PNG) is refused and nothing is cached;
    image over 10 MiB refused by the gate; private address refused, owner-approved host allowed; non-http URLs
    refused offline; cache hit makes no request; failures remembered across restarts and retried after expiry;
    concurrent requests make one fetch; no token in the log. Plus an end-to-end run with the real decoder.
  - Coil loader: an http URL (MockWebServer sees zero requests), `data:`, content and file URIs, raw files,
    files outside the cache, bytes, bitmaps, custom fetchers all refused; a cache file loads.
  - Provider and URIs: reads cache files only; write mode, traversal, unknown names, other operations refused;
    `artworkUriFor` is null until cached, then a content URI of a sandbox-produced file, never remote.
  - Manifest (merged, read through `PackageManager`): isolated, not exported, own process; provider not exported.
  - `:playback`: the bitmap loader refuses bytes, http, file, `data:` and foreign content URIs; uses the URI from
    metadata, never its bytes.
  - `:app`: the Application skips start-up in an isolated process; the merged app manifest keeps the service
    isolated.
  - `build-logic`: each new or narrowed rule with a refusing sample and an allowed one.

Result:
- Done (layout as planned, except: the binding lives in `client/BindingConnector.kt`; the client runs the output
  check itself, so nothing gets a sandbox answer unchecked; `ImageHeaders` joined `ImageFormat.kt`):
  - Sandbox process (`core/imagesandbox/src/main/kotlin/.../sandbox/`, AIDL in `src/main/aidl/.../ipc/`):
    `ImageSandboxService` is `isolatedProcess`, not exported, in `:imagesandbox`. `SandboxBinder` takes one
    request at a time, copies the input out of shared memory, refuses inputs over 10 MiB without mapping them,
    writes into the app's fixed 6 MiB output region, and kills its own process when a decode passes 4 s.
    `SandboxDecoder` refuses to run unless `Process.isIsolated()`; sniffs (PNG, JPEG, GIF, WebP; SVG, HEIF/AVIF,
    BMP, ICO, TIFF, gzip and non-images refused); reads the declared size from the header bytes (`ImageHeaders`)
    and refuses anything over 8,000 px a side before the platform decoder sees it; then `ImageDecoder` with the
    size checked again in its header callback, target size ≤ 1,024 px, software memory, sRGB, partial images
    refused, first frame only; re-encodes PNG (alpha) or JPEG (quality 88).
  - App side: `SandboxClient` (shared memory in and out, 5 s for bind plus decode, binder calls on their own
    threads so a timeout returns at once, every exception a result, crash and timeout drop the binding so the next
    request gets a fresh process, idle release after 30 s, counters). `OutputCheck` parses the answer's structure
    without decoding and rebuilds it with only what a plain image needs: PNG (IHDR first, PLTE/tRNS/IDAT/IEND,
    every CRC, consecutive IDATs, ends at IEND; text, colour-profile, EXIF and other ancillary chunks dropped,
    unknown critical chunks refused) or baseline JPEG (one SOF0, DQT/DHT/DRI, one SOS, only stuffed bytes and
    restart markers in the scan, EOI last; APPn and comments dropped), ≤ 1,024 px a side.
  - `ImageCache` (`cacheDir/artwork/<sha256(url)>.png|jpg`, fsync then rename, 100 MiB with least-recently-used
    eviction, failure records in `failed/` that survive restarts, `ArtworkFile` only made by the cache, `owns()`
    by name without disk access). `ArtworkRepository` (`Artwork.kt`): URL policy, `NetGate.fetch` with
    `BodyLimit.IMAGE` and the feed's owner-approved host (the S6 "Later" item), sniff, sandbox, cache; one fetch
    per URL at a time, 4 at most; failures remembered 24 h (refusals, crashes, timeouts, 4xx) or 1 h (timeouts,
    5xx, 408/429, sandbox not starting); redacted log lines.
  - `SandboxImageLoader`: no disk cache, service loader off, first interceptor refuses all but `ArtworkFile`s of
    the cache and requests with their own fetcher or decoder. `PodplayerApp` makes it Coil's singleton.
  - `ArtworkProvider` / `ArtworkUris`: `content://us.dikarya.podplayer.artwork/<name>`, read-only, cache names
    only, not exported, `grantUriPermissions`. `ImageSandbox` (facade): `artworkUri` / `cachedArtworkUri` give
    such a URI or null, `loadBitmap` loads only those URIs through the guarded loader.
  - `:playback` `ArtworkBitmapLoader`: `decodeBitmap` always fails, `loadBitmap` takes artwork URIs only,
    `loadBitmapFromMetadata` uses the URI and never the bytes, PNG/JPEG only.
  - `:app`: `PodplayerApp` returns right after `super.onCreate()` in the sandbox process; `AppGraph.images`;
    `ui/artwork/ArtworkImage.kt` (`rememberArtwork`, `ArtworkImage` with a token-coloured placeholder). Developer
    screen: artwork on feed rows (72 dp) and episode rows (48 dp, episode image or the show's), the reason under a
    placeholder, an "Image sandbox" section with counters, cache size and "Clear image cache".
  - `build-logic`: `image-decoding` now allows decoders only in `:core:imagesandbox`'s
    `src/main/kotlin/.../imagesandbox/sandbox/` and its tests; new `coil-loader-outside-imagesandbox` and
    `media3-untrusted-artwork` (`setArtworkData`, `maybeSetArtworkData`, Media3's data-source and simple bitmap
    loaders, everywhere including tests). The Robolectric convention puts Java's temp folder under
    `build/tmp/robolectric`, so tests no longer write to `/tmp`.
  - Found by the tests and fixed: (1) a refusal by the address filter was remembered per URL, so the same image
    under an owner-approved host stayed refused; address refusals are no longer remembered (they depend on the
    policy and send nothing). (2) A JPEG header without tables makes the platform decoder fail before its header
    callback, so "too large" read as "unreadable"; the sandbox now reads the declared size itself first.
  - Checked by hand: `BitmapFactory` added to `cache/ImageCache.kt` fails `checkForbiddenApis` (reverted).
    Mutation check: with the isolated-process guard, the Coil interceptor and the output check all disabled, 9
    tests failed, each pointing at its own mutation (reverted).
- Tests added (107; 647 test runs in all, every one passing):
  - `:core:imagesandbox` (95, Robolectric with native graphics, every image generated in test code):
    SandboxDecoderTest (15: alpha PNG, opaque JPEG scaled to 1,024, tall image, small image, WebP, animated GIF
    first frame, truncated PNG/JPEG/hand-made PNG, headers over 8,000 px, a 400-megapixel PNG bomb of a few KB
    refused in under 2 s, an 8,000² bomb inside the limits decoded at 1,024 only, SVG plain and with BOM/prolog,
    HTML, noise, HEIC, empty, 10 MiB + 1, garbage behind real signatures, not isolated, output side bounds),
    ImageSandboxServiceTest (8), OutputCheckTest (8), SandboxClientTest (11), BindingConnectorTest (3),
    ImageCacheTest (11), ArtworkRepositoryTest (14), SandboxImageLoaderTest (6), ArtworkProviderTest (5),
    ImageSandboxTest (3), ManifestTest (3), ImageFormatTest (8).
  - `:playback`: ArtworkBitmapLoaderTest (6). `:app`: SandboxProcessTest (2, run for debug and release).
  - `build-logic`: ForbiddenApiCheckTest (+4, 27 now).
  - Written before the code they test; Kotlin needs the API to compile them, so their first run was against
    finished code. On that run 4 of 95 failed: the two real bugs above, one Robolectric quirk (it reports bound
    services as started) and one test that expected one refusal code where random bytes can produce either.
- Deviations from the spec, and why:
  - Formats: PNG, JPEG, GIF and WebP only. HEIF/AVIF, BMP, ICO and TIFF are refused although Android decodes
    them: podcast art doesn't need them, and each is more decoder code an attacker can aim at, even in the sandbox.
  - Beyond SPEC §6: the sandbox reads the declared size from the header bytes before `ImageDecoder` runs; the app
    checks and strips the sandbox's answer (`OutputCheck`) before caching it, so a sandbox taken over by an image
    still can't hand the app's decoder anything but a plain, small PNG or baseline JPEG; the sandbox kills itself
    after 4 s (the app's limit is 5 s, bind included).
  - Both directions use `SharedMemory` (SPEC: a `ParcelFileDescriptor` or `SharedMemory`); the output region has
    a fixed size, so the sandbox can't send more than 6 MiB.
  - The image cache is in the app's cache folder (Android may clear it; images are fetched again), not in the
    database or `MediaPaths`: nothing about images is stored in Room, so there is no schema change.
  - Failure memory: 24 h, or 1 h for transient trouble (SPEC §6 says "remember the failure" without a time).
    Address-filter refusals aren't remembered.
  - Embedded artwork in audio files (ID3 pictures) is never shown: `ArtworkBitmapLoader.decodeBitmap` refuses
    all bytes. Feed images cover podcasts; embedded art could go through the sandbox later (see Later).
  - The artwork provider isn't exported; Android Auto will get a per-URI read grant in S10 (SPEC §11 only asks
    for content URIs of cache files).
  - `media3-session` joins `:playback` now (S7 needed it anyway) for the `BitmapLoader` interface; the loader
    is built now so S6's "artwork access for Media3" is tested.
  - Coil 3.6.3 asks for Lifecycle 2.9.4, whose bundled lint checks are too old for this lint; `:core:imagesandbox`
    constrains `lifecycle-runtime` to the pinned 2.11.0 (allowlisted, what the app already ships). New catalog
    entry `androidx-lifecycle-runtime`.
  - `:app` applies the Robolectric convention now (for SandboxProcessTest).
  - Verification metadata: regenerated from an empty Gradle home under `~/.cache` (not `/tmp`), with only the
    Gradle distribution copied in; a second run from another empty home gave a byte-identical file. Only new
    components were added (Coil 3.6.3, media3-session 1.11.1, `androidx.media` 1.7.0, Accompanist Drawable
    Painter, JetBrains Compose Multiplatform runtime artifacts, and the older AndroidX versions those ask for);
    no existing checksum changed.
- Not yet run on the phone: it wasn't connected over adb, so the build wasn't installed or launched. Install it
  first: `./gradlew :app:installDebug`.
- Manual checks for the owner (on the phone; debug build):
  1. Open the app, tap "Developer" (top right). The feeds you added in S5 now show artwork on the left of each row
     after a moment; feeds whose image failed show a plain placeholder square with "No artwork: ..." under it.
  2. The "Image sandbox" section shows "Decoded N · refused 0 · crashed 0 · timed out 0 · bad answers 0" and
     "Image cache: <size> (files: N)". Tap a feed's "Episodes": episode rows show their own image or the show's.
  3. Tap "Clear image cache": the size goes to 0, the artwork disappears and comes back (Decoded goes up again).
  4. With the phone on USB: `adb shell ps -A | grep podplayer` while artwork loads shows a second process
     `us.dikarya.podplayer:imagesandbox` whose user starts with `u0_i` (an isolated user id). About 30 s after the
     last image it goes away. `adb logcat | grep -i -E "podplayer|imagesandbox|FATAL"` shows no crash.
  5. Optional: subscribe to a feed you control whose `<itunes:image>` points at an SVG or a web page: its row
     shows "No artwork: The server didn't send an image we show (Svg)" (or `Unknown`) and nothing crashes.
- Confirmed by the owner on the phone (2026-11-11): artwork shows on feed and episode rows, Clear image cache
  empties and reloads it, and during loading `ps` showed `us.dikarya.podplayer:imagesandbox` under isolated uid
  `u0_i9184` (app `u0_a30`), with no crash and no StrictMode violation from our code.
- PR: #8 (`m1-s6-image-sandbox`).

### M1-S5 Refresh and downloads (2026-11-08)
Plan (written before any code; tests first for every rule):
- Scope: `:core:jobs` (refresh, downloads, probe, workers), the data-layer queries they need, a small `:core:net`
  addition, wiring and the debug-only Developer screen in `:app`, one forbidden-API rule. SPEC §8, §9, §12
  (Developer screen), §3 (301/308 moves the feed); LESSONS rows "Downloads" and "Refresh"; PROGRESS "Later" items
  for S5.
- Dependencies: `media3-exoplayer` (allowlisted; current stable 1.11.1, already pinned, re-checked today) for
  `:core:jobs`, used only for its extractors (`media3-extractor`, which it exposes as API). Media3 1.11 moved
  `MetadataRetriever` into `media3-inspector`, which is not on the allowlist, so the probe drives the extractors
  itself. `androidx.core` for notifications, `mockwebserver3`, Turbine and coroutines-test for tests. All
  allowlisted. Verification metadata regenerated from an empty Gradle home.
- `:core:net`: a feed URL with `user:pass@` becomes an `Authorization: Basic` header inside the gate (the redirect
  interceptor already drops it across hosts), so refresh, downloads and later ExoPlayer all get it.
- `:core:data` (no schema change; the columns exist since S4): feed queries for refresh (target with validators
  and owner-approved host, due feeds, record success / not modified / failure with backoff time, move the URL
  after a 301/308 unless another subscription has it); media-file queries (If-Range validators, mark complete
  with probed duration and type, bytes used by downloads, observe all, rows of a feed); `Feed.nextRefreshAt`;
  `AppSettings` gains Wi-Fi-only downloads (default on) and the storage cap (default 10 GiB).
- `:core:jobs`, files in `core/jobs/src/main/kotlin/us/dikarya/podplayer/core/jobs/`:
  - `refresh/FeedRefresher.kt`: refresh one feed, all, or the due ones. Single flight: equal requests made while
    one runs join it, and only one refresh touches the network at a time; at most 4 feeds in parallel inside it.
    Cancelable (cancelled when every waiter is gone). Conditional GET from stored validators; the owner-approved
    host as the address policy; parse with Android's `XmlPullParser`; apply in one transaction; 301/308 moves
    the stored URL (keeping credentials on the same host); every failure keeps the last good data.
  - `refresh/RefreshBackoff.kt`: per-feed exponential backoff (30 min doubling, 24 h cap); success resets it.
  - `refresh/RefreshMessages.kt`: plain-language, redacted reasons for the refresh and download logs.
  - `refresh/RefreshWorker.kt`: periodic unique work (4 h, network required, KEEP) refreshing due feeds, plus
    one-time unique work for "refresh all" and "refresh this feed" (KEEP, so repeated taps collapse).
  - `download/AudioProbe.kt`: Media3 extractors over the finished file (sniff, then read until formats and
    duration are known, following seeks), with a time limit; result Audio(duration, type) or a refusal (not
    recognised, video, not audio, no duration, too slow). Chapter-art JPEG tracks in enhanced podcasts are not
    video.
  - `download/DownloadRunner.kt`: one download: generated path, address policy, storage cap as the engine's
    byte limit, resume with stored validators, probe, state and download log, episode action "Downloaded".
    Disk full deletes the partial file and marks Failed; nothing is Complete until the probe passes.
    Cancellation saves Paused with the bytes kept.
  - `download/DownloadWorker.kt`: unique work per episode (KEEP), Wi-Fi-only as an unmetered-network constraint,
    foreground `dataSync` with a progress notification for owner-started downloads (falling back to background
    work if Android refuses), Android 15+ foreground timeout (`STOP_REASON_FOREGROUND_SERVICE_TIMEOUT`): save
    and let WorkManager reschedule, logged as such; transient errors retry with backoff, at most 5 attempts.
  - `download/Downloads.kt`: enqueue, cancel, delete (waits for a running worker to finish its cleanup), and
    remove a feed (cancel its downloads, delete its media folder, unsubscribe: the S5 "Later" item).
  - `Jobs.kt`: builds the above for `AppGraph`; `PodplayerWorkerFactory` builds all three workers.
- `:app`: INTERNET, FOREGROUND_SERVICE_DATA_SYNC and POST_NOTIFICATIONS permissions; WorkManager's foreground
  service declared with type `dataSync`; `AppGraph` builds the jobs and schedules the periodic refresh.
  Developer screen in `app/src/debug/` (package `dev`, strings in the debug `res`): add a feed by URL (owner
  typed), refresh one or all, unsubscribe, list episodes with download state and progress, download, cancel,
  delete, Wi-Fi-only switch, and the refresh and download logs. Main code only sees an optional
  `BuildTypeSetup.debugScreen` (null in release) that the top bar offers.
- Proof that release builds can't reach it: release unit tests are switched on for `:app` and a `testRelease`
  test checks the screen's classes and strings are absent and the hook is null (a `testDebug` twin checks they
  exist, so the class names can't drift); a forbidden-API rule refuses any mention of the `dev` package in
  `app/src/main`; CI's `assembleRelease` would also fail to compile such a reference.
- Tests first:
  - Refresh (Robolectric, MockWebServer): ten concurrent refresh requests make one request per feed; a failing
    feed backs off (growing, capped) while the others update, is skipped by the periodic refresh until due, and
    resets on success; conditional GET sends the stored validators and 304 changes nothing; 301/308 moves the
    URL and 302 doesn't; a 301 onto an existing subscription is refused; a web page or broken feed keeps the
    last good episodes and logs why; no token in any log; cancellation stops a slow refresh; a feed nobody typed
    on a private address is refused; the hostile feed corpus parses the same with Android's parser as with kxml2
    (S4/S5 "Later" item).
  - Downloads: end-to-end (subscribe to a local test feed, refresh, download an episode: Complete, generated path,
    probed duration, log); resume after a dropped connection with Range + If-Range, byte-exact; server ignoring
    Range restarts and logs it; a declared length that is wrong is accepted when the probe succeeds; an
    unreadable file, an image and an empty file are rejected and deleted; disk full leaves nothing Complete;
    storage cap; an enclosure on a private host refused; cancellation keeps the partial file as Paused; the
    foreground-timeout stop is logged and retried; delete; remove feed deletes its files.
  - Probe: MP3 and WAV durations, random bytes, empty, PNG, truncated, video classification, time limit.
  - Workers (work-testing): unique names and KEEP, constraints (network, Wi-Fi only), retry and failure mapping,
    factory builds each worker.
  - `:core:net`: Basic auth from userinfo, kept on the same host, dropped across hosts, never in the URL.
  - `:core:data`: the new queries; settings defaults, persistence and backup round trip.
  - `:app`: the release/debug twin tests; `build-logic`: the new rule with a sample.

Result:
- Done (layout as planned, except: backoff and the request types share `refresh/Refresher.kt`; the log messages
  are `Messages.kt` in the package root, shared by refresh and downloads; `DownloadNotifications.kt` and
  `Workers.kt` (the factory, moved out of `BackupWorker.kt`) are in the package root too):
  - `:core:net`: `user:pass@` in a URL becomes `Authorization: Basic` inside the redirect interceptor, the userinfo
    leaves the URL, so the header is dropped with the other credentials when a redirect changes host. An explicit
    `Authorization` header wins. Covers fetches, downloads and (S7) ExoPlayer.
  - `:core:data` (no schema change): `RefreshTarget`, `dueFeedIds`, `recordRefreshSuccess` (a 304 keeps the
    validators, a 200 replaces them), `recordRefreshFailure` (counts, redacts, schedules the retry), `moveUrl`
    (`Moved`, `Unchanged`, `AlreadySubscribed`, `Refused`, `FeedGone`); media `validators`/`saveValidators`,
    `markComplete` (probed duration and type), `usedBytes`, `observeAll`, `forFeed`; `Feed.nextRefreshAt`;
    `AppSettings.downloadsWifiOnly` (default on) and `storageCapBytes` (default 10 GiB, clamped to 256 MiB–1 TiB
    on write and read).
  - `:core:jobs`:
    - `FeedRefresher`: single flight per request (joiners share one result; the run is cancelled when its last
      waiter goes), one run at a time, 4 feeds in parallel, conditional GET, owner-approved host as the address
      policy, Android's `XmlPullParser`, one-transaction apply, 301/308 moves the URL (credentials kept on the same
      host), failures keep the stored episodes and back off 30 min doubling to 24 h. Refresh log rows say what
      changed (new, updated, no longer in feed, back, skipped, parser warnings with validator links, moves).
    - `RefreshWorker`: periodic unique work every 4 h with a network (`Due`), one-time unique work for all
      (`feed-refresh-all`) or one feed (`feed-refresh-<id>`), all KEEP. Scheduled at every start with the backup.
    - `AudioProbe`: `DefaultExtractorsFactory` with constant-bitrate seeking, sniff with a fresh input per
      extractor, read until formats and a header duration are known (following seeks), else read on and use the
      last sample time; 20 s limit; 64 tracks at most; every extractor exception is a refusal. Video refused
      unless its samples are JPEG (enhanced-podcast chapter art).
    - `DownloadRunner`: `queue` (records the generated path; leaves a queued or running download alone) and `run`
      (needs a queued record, so a worker that starts after a delete does nothing), storage cap as the engine's
      byte limit, Range + If-Range resume from stored validators, progress saved every 2 s, probe, Complete only
      after the probe, action "Downloaded", plain-language download log. Permanent failures (refused address,
      4xx, not audio, storage limit, disk full) delete the partial file; transient ones keep it as Paused.
      Cancellation saves Paused and logs why (owner, Android 15+ foreground limit, or the system). `delete` waits
      for a running download of the same episode (per-episode lock).
    - `DownloadWorker`: foreground `dataSync` with a progress notification and Cancel action, falling back to
      background work when Android refuses; stop reason read on Android 12+ (`STOP_REASON_FOREGROUND_SERVICE_TIMEOUT`,
      `STOP_REASON_CANCELLED_BY_APP`); retries with exponential backoff (1 min), gives up after 5 attempts and
      marks the download Failed with the partial file kept.
    - `Downloads`: enqueue (unique `download-<id>`, KEEP, unmetered network when Wi-Fi only), cancel, delete,
      `removeFeed` (cancels by feed tag, deletes files and `media/<feedId>`, unsubscribes).
    - `Jobs`: builds all of it lazily for `AppGraph`.
  - `:core:feed` fix found by the S5 tests: a document that ends before its root element closes is now
    `Malformed`. Both pull parsers report a cut-off body as a plain end of document, so a feed truncated by a
    server closing the connection early parsed as a success and would have marked every missing episode "no
    longer in feed".
  - `:core:data` fix found by the S5 tests: an exception while opening the library now ends in
    `Failed(CouldNotOpen)` instead of leaving the state at `Opening`, where every caller waited forever.
  - `AppSettings` reads are type-checked: a restored hand-made backup with the wrong type under a known key
    (for example `theme_mode` as a number) used to throw on read; it now reads as the default.
  - `:app`: INTERNET, FOREGROUND_SERVICE, FOREGROUND_SERVICE_DATA_SYNC, POST_NOTIFICATIONS; WorkManager's
    `SystemForegroundService` merged with `foregroundServiceType="dataSync"`; `AppGraph.jobs`; the top bar shows a
    "Developer" button when `BuildTypeSetup.debugScreen` is non-null (debug only). Developer screen
    (`app/src/debug/kotlin/us/dikarya/podplayer/dev/DeveloperScreen.kt`, strings in `app/src/debug/res`): add a
    feed by URL (owner typed, refreshed at once), refresh one or all, unsubscribe (deletes downloads), episodes
    with state, size, probed length and progress, Download (asks for the notification permission on Android 13+),
    Cancel, Delete, the Wi-Fi-only switch, storage used against the cap, the refresh and download logs. All
    WorkManager calls run off the main thread.
  - Release can't reach the screen: `:app` now runs unit tests for the release variant (AGP 9 only creates
    debug ones by default); `DeveloperScreenAbsentTest` (testRelease) checks `debugScreen` is null and that
    `dev.DeveloperScreenKt` and every `dev_` string are absent; `DeveloperScreenPresentTest` (testDebug) checks
    the same names exist in debug. Forbidden-API rule `developer-screen-outside-debug` refuses the `dev` package,
    `DeveloperScreen`, `R.string.dev_…` and `@string/dev_…` in `app/src/main` and `app/src/release`.
  - LESSONS rows as tests: "Downloads": no Range support (restart, logged), wrong declared length accepted after
    the probe, slow server (throttled download completes or is stopped cleanly), dropped connection then resume;
    "Refresh": concurrent requests collapse, failing feed backs off without blocking others, network constraint,
    last success / last error / next attempt stored and shown on the Developer screen.
- Tests added (87; 538 in all, every one passing; `:app` also runs its 8 shared unit tests for release):
  - `:core:jobs`: FeedRefresherTest (15), DownloadRunnerTest (18), AudioProbeTest (14), WorkersTest (11),
    AndroidParserCorpusTest (3: Android's repackaged kxml and kxml2 agree on every corpus and sample fixture and
    on whether every 13th-byte prefix parses; kxml2 is loaded child-first because Robolectric can't instrument its
    old class files). BackupWorkerTest updated for the new factory.
  - `:core:data`: RefreshBookkeepingTest (6), AppSettingsTest (+4), DatabaseOpenerTest (+1).
  - `:core:feed`: HostileFeedCorpusTest (+1: cut-off documents are malformed).
  - `:core:net`: UserinfoAuthTest (6).
  - `:app`: DeveloperScreenAbsentTest (3, release), DeveloperScreenPresentTest (3, debug).
  - `build-logic`: ForbiddenApiCheckTest (+2).
  - Written before the code; Kotlin needs the API to compile them, so their first run was against finished
    code. On that run: the truncated-feed bug above (a real bug), one test mistake (a single whole MP3 frame is
    valid 26 ms audio, not a refusal) and one helper named `run` clashing with Kotlin's. The opener test failed
    (timed out) before its fix. Mutation check: with joining a running refresh disabled, only
    `concurrentRefreshRequestsCollapseIntoOne` failed (10 requests per feed); reverted.
- Deviations from the spec, and why:
  - The probe drives Media3's extractors (`media3-extractor`, part of `media3-exoplayer`'s API) itself.
    Media3 1.11 moved `MetadataRetriever` to `media3-inspector`; the owner has since allowed that artifact
    (SPEC §2, 2026-11-09), but a trial switch found `MetadataRetriever` worse on two probe rules, so the probe
    still uses the extractors (see the follow-up entry above and "Questions for owner").
  - Refresh and download log messages are English text stored with the log rows (like the app log), not
    `strings.xml` resources, because they are stored. S8/S9 can store a reason code and map it (Later).
  - Backoff is 30 min doubling to 24 h (SPEC §8 gives no numbers). A healthy feed has no next time of its own: it
    is refreshed with the next periodic run.
  - Manual refreshes ("refresh all", one feed) ignore backoff, since the owner asked; the periodic one honours it.
  - A permanent download failure deletes the partial file (a full disk most of all needs the space back); a
    transient one keeps it for resuming.
  - Downloads are not expedited work: WorkManager's expedited jobs are for short tasks. Owner-started downloads
    start foreground from the app, which Android allows while the app is visible.
  - Wi-Fi-only is read when a download is queued; changing it doesn't change downloads already waiting.
  - On Android 10 and 11 the log can't tell "you cancelled" from "Android stopped it" (no stop reason before 12).
  - The S5 "Later" item for `user:pass@` URLs is done in the gate, not the refresh worker, so downloads and
    ExoPlayer get it too.
  - Fixed two small bugs outside S5's modules that its tests found (cut-off feeds, a hanging data layer) and
    one found while adding settings (wrong-typed restored settings).
  - The foreground-service permissions and WorkManager's `dataSync` service declaration live in `:core:jobs`'
    manifest (lint checks them where `ForegroundInfo` is built); `:app` adds INTERNET and POST_NOTIFICATIONS.
  - Verification metadata regenerated from an empty Gradle home placed under `~/.cache` (the per-user `/tmp`
    quota was full) with only the Gradle distribution copied in, as in S4. Only new components were added
    (Media3 1.11.1 modules, Guava 33.3.1-android, ExifInterface 1.3.6); no existing checksum changed.
- Not yet run on the phone: it wasn't connected over adb when the session ended, so the build wasn't installed
  or launched. Install it first: `./gradlew :app:installDebug`.
- Manual checks for the owner (on the phone; debug build):
  1. Open the app, tap "Developer" (top right, next to the gear).
  2. In "Feed address", paste a feed you listen to (a private one with a token is a good test), tap Subscribe.
     After a few seconds the feed shows its title and "Last refresh", and the Refresh log has a row like
     "12 new, 0 updated."
  3. Tap the feed (or "Episodes"), then "Download" on an episode. Allow notifications if asked. On Wi-Fi a
     "Downloading" notification with progress and Cancel appears; the row shows Downloading, then
     "Downloaded: <size>, <length>". (Off Wi-Fi it stays Queued until Wi-Fi, unless you switch "Download on
     Wi-Fi only" off.) The Download log shows Queued, Started, Completed.
  4. Start a second download and tap Cancel: the row shows Paused with the bytes kept; tap Download again: the
     log shows Resumed (if the server supports it) and it completes.
  5. Delete a download: the row goes back to "Not downloaded" and the log shows Deleted.
  6. Tap "Refresh all": a new row per feed in the Refresh log ("Not changed since the last refresh." for most).
  7. Optional (acceptance item): a feed you control whose enclosure points at a private address (for example
     `http://192.168.1.10/a.mp3`) on a public feed host: the download fails with "...is on a private network
     address...".
  8. Unsubscribe a feed with a download: it disappears, and its files with it.
- Confirmed by the owner on the phone (2026-11-11): subscribe from the Developer screen, refresh, download with a
  progress notification, cancel then resume, delete, Refresh all, and unsubscribe removing the files all work.
- PR: #6 (`m1-s5-refresh-downloads`).

### M1-S4 Database, repositories, backups and logs (2026-11-08)
Plan (written before any code; tests first for every rule):
- Scope: `:core:data` (Room, repositories, media paths, backups, settings, logs), domain types in `:core:model`,
  a daily backup worker in `:core:jobs`, wiring and a minimal Backup section plus a "database damaged" dialog in
  `:app`. SPEC §7, §13; LESSONS row "Storage"; PROGRESS "Later" items for S4.
- Dependencies (all on the allowlist and already pinned in the catalog, versions re-checked today): Room runtime,
  KSP compiler and the Room Gradle plugin (schema export to `core/data/schemas/`), DataStore, WorkManager,
  kotlinx-serialization JSON; tests: Robolectric, AndroidX test (ext-junit), Turbine, work-testing. Robolectric's
  Android jar becomes a verified Gradle dependency and Robolectric runs offline, so tests download nothing
  unverified. Verification metadata regenerated from an empty Gradle home.
- `:core:model`: `Feed`, `Episode`, `Enclosure`, `QueueEntry`, `PlaybackRecord`, `EpisodeAction`, `DownloadState`.
  Their `toString()` leaves URLs out (the model can't see `redact`).
- `:core:data`, package by package:
  - `db/`: entities for the SPEC §7 tables (feeds, episodes, media_files, queue_entries, playback_records,
    feed_settings, episode_actions, download_log, refresh_log) with foreign keys and indexes; DAOs with Flows;
    `PodDatabase` (version 1, schema exported); `Migrations` (empty list, the chain every new version extends).
    Feeds store the owner-approved host and the conditional-GET validators (PROGRESS "Later").
  - `db/DatabaseOpener`: on every start, before Room opens: apply a staged restore, run `PRAGMA integrity_check`
    on a separate connection that never deletes a damaged file, read `user_version`, back up before any
    migration, refuse a database newer than the app. Room itself gets an open-helper factory whose corruption
    callback keeps the file (the framework default deletes it). Typed result: Ready, Corrupt (with the backups
    that could restore it), Failed.
  - `repo/`: `FeedRepository` (subscribe with the URL policy, list, unsubscribe, and `applyRefresh`, which runs
    `EpisodeMerge` and applies `FeedChanges` in one transaction: inserts, metadata updates that never touch played
    state, position, queue or downloads, `publishedAt` only when non-null, "no longer in feed", "back in feed"),
    `EpisodeRepository`, `QueueRepository`, `PlaybackRepository`, `FeedSettingsRepository`,
    `EpisodeActionRepository`, `MediaFileRepository`, `LogRepository` (download and refresh logs, capped, redacted).
  - `media/MediaPaths`: generated relative paths (`media/<feedId>/<episodeId>.<ext>`, extension from an
    allowlist) and a resolver that refuses absolute paths, `..` and anything outside the media folder.
  - `settings/`: `AppSettings` (moved from `:app`; user settings, included in backups), `DeviceSettings`
    (backup folder, last backup, device id: never backed up), `PreferencesSnapshot` (DataStore to JSON and back,
    with limits).
  - `backup/`: `DatabaseSnapshot` (`VACUUM INTO` where SQLite has it, API 30+; on API 29 a checkpoint plus file
    copy under Room's write lock), `BackupArchive` (zip with manifest, database and settings; reading has entry,
    size and count limits and validates the database), `BackupFolder` (file and Storage Access Framework
    implementations), `BackupManager` (back up now, daily when due, rotation keeping 7 in the owner's folder and 3
    in app-private storage, export, list restore candidates, stage a restore for the next start after a safety
    backup, reconcile downloads after restore).
  - `logs/`: `AppLog` (rolling files, 5 MiB total, background writer, every message through `scrubUrls`, newlines
    indented so a feed title can't forge a log line), `CrashHandler` (crash file, chained to the previous
    handler), `ExitReasons` (ANR and other exit notes on Android 11+).
  - `DataLayer`: builds all of the above for `AppGraph`.
- `:core:jobs`: `BackupWorker` (daily periodic unique work) and a `WorkerFactory`.
- `:app`: `AppGraph` wiring; crash handler installed first; release invariant handler writes to `AppLog`;
  WorkManager on-demand configuration; Settings gets a minimal "Backup and restore" section (choose folder with a
  persisted permission, back up now, export, restore from a file; restore restarts the app) and a dialog when the
  start-up check finds a damaged database (restore the newest good backup, or start empty keeping the damaged file).
  S9 builds the full Settings.
- Tests first (Robolectric for everything that touches SQLite or Android):
  - DAO tests per table, cascade and set-null rules, Flow updates (Turbine).
  - Merge application: first refresh inserts; second is all unchanged; edited items update; re-post keeps played
    state, position, queue entry and download; removed then returning items; host move with new GUIDs; null
    dates keep `publishedAt`; a failure inside the transaction leaves nothing applied; 10,000 items.
  - Media paths: generated names, traversal, absolute paths, symlinks, unknown extensions.
  - Backup: snapshot by both methods; backup, wipe, restore round trip bringing back subscriptions, queue,
    positions and settings; rotation keeps 7 and never touches other files; hostile archives (not a zip,
    zip bomb, duplicate or unknown entries, missing manifest, newer schema, damaged database, too big);
    restored media rows with missing files reset; restored paths that escape the media folder are refused.
  - Opener: damaged file detected and kept; restore offer lists good backups newest first; pre-migration backup
    taken when `user_version` is older; newer database refused; staged restore applied once.
  - Migration scaffolding: schema JSON exists for exactly versions 1..current; every version has a migration to
    the next; a per-version test builds the database from its schema JSON, seeds it, opens it with Room (which
    validates the identity hash and the migrated schema) and checks the data, and fails if a version has no
    seed and check.
  - Logs: rolling at the size limit, total cap, redaction of URLs in messages and exceptions, forged-line
    newlines, crash file written and previous handler called, exit reasons recorded once.
  - Settings snapshot round trip and hostile snapshots; `AppSettingsTest` moves with `AppSettings`.
  - `BackupWorker` with work-testing.

Result:
- Done (layout as planned, except: integrity check, schema check and snapshot share `backup/SqliteFiles.kt`;
  `PendingRestore` lives in `db/DatabaseOpener.kt`; the small repositories share `repo/Repositories.kt`):
  - `:core:model` `Library.kt`: `Feed`, `Episode`, `Enclosure`, `QueueEntry`, `PlaybackRecord`, `EpisodeAction`
    (+ kind), `MediaFile`, `DownloadState`. Their `toString()` leaves URLs out.
  - Room schema version 1 with the nine SPEC §7 tables, foreign keys (cascade; `episode_actions` set-null) and
    indexes; exported to `core/data/schemas/` (committed). `Migrations.ALL` is empty. Enum columns store names.
    Feeds also store the owner-approved host, conditional-GET validators and refresh status; media files store
    If-Range validators. Funding, persons, license, transcripts, soundbites and alternate enclosures are JSON
    columns (kotlinx-serialization) that read as empty when damaged.
  - `PodDatabases.builder`: file database, WAL, every migration, no destructive fallback, and an open-helper
    factory whose corruption callback keeps the file (the framework default deletes it).
  - Repositories (`Repositories`): feeds (subscribe through `UrlPolicy`, canonical URL, owner-approved host only
    when typed; unsubscribe cascades; `applyRefresh` runs `EpisodeMerge` and applies `FeedChanges` in one
    transaction: inserts, metadata updates via a partial `@Update` that can't touch other tables, `publishedAt`
    and GUID kept when the feed has none, "no longer in feed", "back in feed", channel fields kept when the feed
    leaves them out, IN lists chunked at 500), episodes, queue (dense 0-based positions, add/move/remove/clear,
    re-adding moves), playback (position, played, in-progress list; unknown episodes are not an error), per-show
    speed (clamped 0.5–3.0), episode actions (append-only, device id), media files (relative paths enforced,
    reconcile with disk), refresh and download logs (redacted, 2,000 characters, newest 1,000 rows).
  - `MediaPaths`: `media/<feedId>/<episodeId>.<ext>` with an allowlisted extension (else `audio`); `resolve()`
    refuses absolute paths, `.`/`..`, backslashes, control characters, other top folders, and symlink escapes.
  - Settings: `AppSettings` moved from `:app` (same file path, so the theme carries over) and gained
    `snapshot()`/`restore()`; `DeviceSettings` (backup folder, last backup and failure, device id, exit-reason
    bookkeeping) is never backed up. `PreferencesSnapshot`: typed JSON of a whole DataStore with limits.
  - Backups (`backup/`): `DatabaseSnapshot` (`VACUUM INTO` on SQLite 3.27+, else checkpoint and copy under the
    write lock); `BackupArchive` (zip: manifest, database, settings; reading has entry-count, per-entry and
    decompressed-size limits, never uses entry names as paths); `BackupNames`; `FileBackupFolder` (atomic
    rename) and `SafBackupFolder` (DocumentsContract, lost permission becomes an IOException);
    `BackupManager`: back up now, daily when due (20 h), export, candidates newest first, rotation (7 in the
    owner's folder, 3 in app-private storage, only our names), pre-migration backup of the closed file, and
    staging a restore: full validation (manifest, settings, integrity check, version, migrate older copies,
    structure compared with a fresh database including triggers, views and Room's identity hash, enum values,
    `foreign_key_check`), safety backup, then staged files and a marker written last.
  - Start-up (`DataLayer`, `DatabaseOpener`): apply a staged restore (old database kept aside), integrity check on
    a connection that never deletes, refuse a newer database, back up before migrating, open Room off the main
    thread; after a restore, apply settings and drop download records without files. States: Opening, Ready,
    Damaged (with backups), Failed. `startFresh()` keeps the damaged file in `no_backup/damaged/`.
  - Logs: `AppLog` (5 × 1 MiB rolling files, background writer, `scrubUrls` on every message and stack trace,
    continuation lines indented, control characters replaced, 16 KiB per entry, never throws), `CrashHandler`
    (redacted crash file, newest 10 kept, then the previous handler), `ExitReasons` (Android 11+ exit and ANR
    notes into the log once).
  - `:core:jobs`: `BackupWorker` (periodic unique work, 24 h, battery and storage not low, KEEP),
    `PodplayerWorkerFactory`, `BackupManager.asDailyBackup()`.
  - `:app`: `AppGraph` builds the log, data layer and worker factory without disk work; `PodplayerApp` installs
    the crash handler right after StrictMode, routes release invariants to the app log, provides WorkManager's
    configuration (default initializer removed in the manifest) and starts the data layer, exit-reason logging
    and the backup schedule. Settings now scrolls and has a "Backup and restore" section (choose folder with a
    persisted permission, back up now, export, restore from a file with confirmation, then restart).
    `DataStateDialogs` offers the newest valid backup or an empty library when the database is damaged, and
    explains the Failed states.
  - Build: `podplayer.android.robolectric` convention (Robolectric's Android jar as a verified Gradle dependency,
    offline mode, one `--add-opens` the SDK 37 jar needs on JDK 21). Catalog: `robolectric-android-all` and the
    `androidx.room` plugin. Verification metadata regenerated from an empty Gradle home (the Gradle distribution
    was copied in because its download timed out; it isn't a dependency). Only new components were added; no
    existing checksum changed.
  - LESSONS "Storage" as tests: internal storage only and relative paths (MediaPathsTest, media upsert refuses
    absolute paths); automatic backups (rotation, daily-due tests, worker); backup before every migration
    (DatabaseOpenerTest); migration tests on saved old databases (MigrationTest builds each version from its
    schema file plus a frozen seed); backup, wipe, restore round trip (BackupRoundTripTest).
- Tests added (86 new, plus the 7 moved `AppSettingsTest` tests; 93 in `:core:data` and `:core:jobs`):
  - FeedRepositoryTest (16): URL policy and owner-approved host, duplicates, first refresh, identical refresh
    writes nothing, re-post keeps played state, position, queue entry and download, missing dates, first-seen
    time, removed and returning items, host move with new GUIDs, duplicate GUIDs, extras and damaged JSON, a
    failure mid-transaction applies nothing, unsubscribe cascades, 10,000 items, no tokens in `toString()`.
  - LibraryRepositoriesTest (10): queue add/move/remove/flow, positions and played, in-progress order, speed
    bounds, actions survive episode deletion, media path rules, log redaction, caps and trimming.
  - BackupRoundTripTest (6): backup, wipe, restore brings back subscriptions, owner-approved host, episodes,
    queue order, positions, played flags, per-show speed and theme, not the device id, and applies once;
    download records without files dropped and an escaping path dropped; safety backup before restore; rotation
    7/3 leaving unrelated files alone; daily due; unreachable owner folder reported, local copy kept.
  - HostileBackupTest (13): random bytes, empty file, missing parts, broken manifest or settings, newer format,
    schema or `user_version`, manifest/database mismatch, duplicate entry, too many entries, path-traversal
    names never written, decompression bomb and oversized settings, damaged and truncated databases, an added
    trigger, view or table, a dropped column or index, unknown enum values; a refused restore changes nothing.
  - DatabaseOpenerTest (8): fresh install; damaged file kept byte-for-byte with the backup offered and restorable;
    start fresh keeps the damaged file; newer database refused and untouched; backup before migration (and no
    migration if it fails); the pre-migration backup restores; Room never deletes a damaged file; a staged
    restore applies exactly once.
  - MigrationTest (5): schema file for every version and none beyond, a migration for every step, a seed for
    every version, the newest schema file's identity hash matches the code, every old version migrates with its
    data. DatabaseSnapshotTest (2), MediaPathsTest (5), AppLogTest (10: format, redaction, forged lines, control
    characters, rolling cap, huge message, unwritable folder, crash file and chaining, crash-file cap, exit
    reasons once), PreferencesSnapshotTest (4), AppSettingsTest (+2), BackupWorkerTest (5).
  - The tests were written before the code they exercise, but Kotlin can't compile them without the API, so
    their first run was against finished code. On that run everything passed except a test-class mistake
    (`setUp` returned a value). To check the tests can fail, I put back the framework's file-deleting
    corruption handler (DatabaseOpenerTest failed) and made the schema check ignore triggers and views
    (HostileBackupTest failed), then reverted both.
- Deviations from the spec, and why:
  - `AppSettings` moved to `:core:data` (planned in "Later"): backups need it and `:playback` will need settings.
  - Backups also keep the newest 3 in app-private storage (`no_backup/backups`), so a damaged database can be
    restored even before the owner picks a folder. They never leave the phone.
  - Android 10's SQLite (3.22) has no `VACUUM INTO`; there the snapshot is a full checkpoint plus a file copy
    under Room's write lock (SPEC: "or equivalent"). Both methods are tested by choosing them explicitly
    (Robolectric's SQLite is newer than Android 10's); on a phone the SQLite version picks the method.
  - Restores are staged and applied at the next start (the app restarts itself), so a live database is never
    swapped under open connections. The replaced library is kept in `no_backup/damaged/` as well as in the
    safety backup.
  - A restored backup brings back each feed's owner-approved host (otherwise a home-server feed stops working
    after a restore). The owner confirmed this on 2026-11-09 (see Decisions).
  - Integrity check: `PRAGMA integrity_check` on every start, on a separate connection, before Room opens. A
    0-byte file counts as a fresh install.
  - Added beyond SPEC §7: the backup before a migration must succeed or the database isn't migrated; a database
    newer than the app is refused, not downgraded; logs indent continuation lines; refresh/download log rows are
    capped at 1,000 each; crash files at 10.
  - Settings gained a minimal "Backup and restore" section now (the full Settings screen is S9), because
    automatic backups to the owner's folder need a way to choose it. The app's INTERNET permission is still
    absent; the manifest comment now says it arrives with the first network feature (S5).
  - Robolectric needs `--add-opens=java.base/jdk.internal.access=ALL-UNNAMED` for the SDK 37 jar on JDK 21
    (test JVM only).
- Confirmed by the owner on the phone (2026-11-09): choosing a backup folder creates a backup and shows Last
  backup; back up, export and restore brings back the theme.
- Manual checks for the owner (still open):
  - Rename or delete the chosen folder, tap Back up now: the "Couldn't write to the backup folder" message shows.
  - A day later, check a second backup appeared without opening Settings (the daily worker).
- PR: #5 (`m1-s4-database-backups-logs`).

### M1-S3 Feeds, OPML and show notes (2026-11-08)
Plan (written before any code; tests first for every rule):
- Scope: `:core:feed` (pure Kotlin) and `:core:testing`, plus two forbidden-API rules in `build-logic`.
  SPEC §4, §5, §14 (feed, OPML and notes parts of the hostile corpus); LESSONS rows "Episode identity" and
  "Parser strictness".
- Dependencies (all on the allowlist and already pinned): jsoup for `:core:feed` (notes only); kxml2 as
  `compileOnly` in `:core:feed` (it supplies the `org.xmlpull.v1` interface the parser is written against; on
  Android the platform provides it, so nothing ships) and as `api` of `:core:testing` (the JVM parser in
  tests). `:core:feed` also gets `implementation(project(":core:net"))` to reuse `UrlPolicy` and `redact`
  instead of a second copy of the URL rules. Verification metadata regenerated from an empty Gradle home.
- Files in `core/feed/src/main/kotlin/us/dikarya/podplayer/core/feed/`:
  - `xml/EncodingDetector.kt`: BOM, then XML declaration, then HTTP `charset`, then UTF-8 with replacement.
  - `xml/XmlPrepass.kt`: decode, drop characters illegal in XML 1.0 (and character references to them),
    escape bare `&` (outside CDATA and comments), turn common HTML named entities into character references,
    refuse any DOCTYPE that declares entities, strip other DOCTYPEs and the XML declaration, sniff HTML.
    `HtmlEntities.kt`: the small entity table.
  - `xml/SafeXml.kt`: `XmlParserProvider` (Android passes the platform parser, tests pass kxml2), parser setup
    (namespaces on, DOCTYPE processing off and verified off), `XmlLimits` (20 MiB, 10,000 items, 10 s, depth
    64) and a guarded `next()` that enforces depth and time with an injectable clock.
  - `FeedParser.kt` with `RssReader.kt` and `AtomReader.kt`: SPEC §4 channel and item fields, RSS 2.0 +
    iTunes + Podcasting 2.0, Atom basics. Typed `FeedParseResult` (`Success` with warnings, `Failure` with a
    `FeedError`). Every feed-supplied URL goes through `UrlPolicy.checkFeedUrl`; field lengths and list sizes
    are capped. `ParsedFeed.kt` holds the output types.
  - `FeedDates.kt` (RFC 822 plus deviations, ISO 8601 for Atom; unparseable → null) and `Durations.kt`
    (`itunes:duration` in seconds, `mm:ss`, `hh:mm:ss`, fractions, garbage → null).
  - `identity/EpisodeMerge.kt`: pure function (stored episodes, parsed items, now) → changes: inserts, metadata
    updates, "no longer in feed", "back in feed", and a broken-feed warning for duplicate GUIDs (with
    feed-validator links). GUID first; enclosure URL, then normalized title plus publication day as fallbacks.
  - `opml/OpmlParser.kt` (same XML safety, limits, nested outlines, URL policy, duplicates) and
    `opml/OpmlWriter.kt` (OPML 2.0 export of all subscriptions).
  - `notes/ShowNotes.kt`, `notes/RichText.kt`, `notes/Timestamps.kt`: jsoup allowlist (p, br, ul, ol, li,
    a[href], b, strong, i, em, blockquote, h1–h4 as bold) to a flat rich-text model (text plus style spans:
    bold, italic, link, timestamp, quote, list item), links limited to http/https/mailto, bare http(s) URLs
    linked, timestamps (`12:34`, `1:02:03`) as seek spans, input-size, node-count and time limits.
- `:core:testing`: synthetic fixtures (no copied show notes, no real feeds) under `src/main/resources/`:
  `corpus/feeds`, `corpus/opml`, `corpus/notes`, and realistic `samples/feeds` that mimic common publisher
  patterns (hosted platforms, Podcasting 2.0 tags, Atom, Latin-1 legacy feed). `Fixtures.kt` loads them;
  `SyntheticFeeds.kt` generates the big ones (10,000 items, 25 MB, 65-deep nesting, UTF-16 BOM).
- Tests first, in `core/feed/src/test/`: one per hostile fixture (entity-expansion bomb, external entity,
  DOCTYPE with entities, 25 MB feed, 65-deep nesting, too many items, time limit, bare ampersands, invalid
  dates, wrong declared encoding, BOM, duplicate GUIDs, HTML instead of RSS, `javascript:`/`intent:` links in
  notes, an enclosure on a private address, which the parser keeps and the network gate then refuses);
  encoding detection; pre-pass; dates; durations; RSS, iTunes, Podcasting 2.0 and Atom fields on the samples;
  identity and merge (duplicate GUIDs, re-post, host move with new GUIDs, removed and returning items,
  missing GUIDs); OPML import (nested, bad schemes, duplicates, hostile) and round trip; sanitizer (scripts,
  iframes, forms, styles, images, event handlers, `javascript:`/`intent:`/`data:` links, nesting, limits) and
  timestamps; 10,000-item feed parses under the time limit.
- `build-logic`: forbidden-API rules `jsoup-network` (`Jsoup.connect` and jsoup's HTTP connection, which would
  bypass the gate) and `jsoup-outside-feed` (SPEC §2: jsoup is for show notes only), each with a sample and test.
- Not in scope: storing anything (S4), fetching (S5), rendering `RichText` as `AnnotatedString` (S8).

Result:
- Done (file layout as planned, except that the RSS and Atom readers share `FeedReaders.kt` and OPML import and
  export share `opml/Opml.kt`):
  - Pre-pass (`xml/XmlPrepass.kt`, `xml/EncodingDetector.kt`, `xml/HtmlEntities.kt`): byte limit before
    decoding; encoding from BOM (UTF-8/16/32), UTF-16 without BOM, XML declaration, HTTP `charset`, then UTF-8
    with replacement; illegal XML characters and references to them removed (inside CDATA too); bare `&`
    escaped; about 130 HTML named entities turned into character references; any DOCTYPE that declares an
    entity or uses a parameter entity refused, any other DOCTYPE and the XML declaration removed; markup
    declarations after the prolog refused; web pages recognised by DOCTYPE or root element; at most 256
    attributes per tag; missing declarations for `itunes`, `podcast`, `content`, `atom`, `media`,
    `googleplay` and `dc` added to the root.
  - Safe parsing (`xml/SafeXml.kt`): `XmlParserProvider` (Android passes the platform parser, tests pass
    kxml2), namespaces on, DOCTYPE processing off and checked off, depth checked on every start tag, item count,
    and one 10 s budget for pre-pass plus parse with an injectable `Ticker`. Typed `ParseProblem` results
    with a `logReason` that never quotes content; no exception escapes `parse()`.
  - `FeedParser`: RSS 2.0 + iTunes + Podcasting 2.0 and Atom 1.0 (and the 0.3 namespace) with every SPEC §4
    field, in `ParsedFeed`/`ParsedEpisode`. Every feed URL passes `UrlPolicy.checkFeedUrl`; titles are
    whitespace-collapsed; fields and lists are capped (`FieldLimits`); the audio enclosure wins when an item has
    several. Warnings: repairs made, duplicate GUIDs (with validator links), URLs refused, fields cut.
    `toString()` of every type holding a media URL redacts it.
  - `FeedDates` (RFC 822 with deviations, ISO 8601) and `Durations` (`itunes:duration`, Podcasting 2.0 seconds).
  - `identity/EpisodeMerge`: (stored episodes, parsed items, now) → `FeedChanges` (inserts, updates with the
    match kind and a re-post flag, no longer in feed, back in feed, unchanged count, items skipped for having no
    enclosure, duplicate listings dropped), plus a stable SHA-256 `fingerprint` so unchanged items cost no write.
  - `opml/Opml.kt`: `OpmlParser` (same pre-pass and limits, outlines count as items, nested categories
    flattened, URL policy, duplicates by canonical URL, reasons for every skipped outline) and `OpmlWriter`
    (OPML 2.0, everything escaped, characters XML can't carry dropped).
  - `notes/`: `ShowNotes.sanitize` (jsoup parse, allowlist walk, iterative, limits: 1 MiB input, 50,000
    elements, 2 s), `RichText` (text plus Bold, Italic, Quote, ListItem, Link with its destination host,
    Timestamp spans), `Timestamps.find`.
  - `:core:testing`: 17 hostile feed fixtures, 4 OPML fixtures (2 hostile, 1 bad-URL, 1 web page), 1 hostile
    notes file, 3 sample feeds (hosting-platform style, Podcasting 2.0, Atom), 1 sample OPML, `Fixtures` and
    `SyntheticFeeds` (10,000 items, 25 MB, deep nesting, UTF-16 with and without BOM, Latin-1).
  - `build-logic`: forbidden-API rules `jsoup-network` (`Jsoup.connect`, jsoup's `Connection` and
    `HttpConnection`, `Jsoup.parse(URL…)`) and `jsoup-outside-feed`.
  - LESSONS rows: "Episode identity": fixtures and tests for one GUID used many times, GUIDs changed on a host
    move, re-posts with a new date, removed and returning items. "Parser strictness": bare `&`, bad dates,
    wrong encodings recover; a failed parse is a typed result, so the caller keeps its last good copy (stored
    from S4 on).
- Tests added (161: 158 in `:core:feed`, 3 in `build-logic`):
  - HostileFeedCorpusTest (30): one test per SPEC §14 feed item: entity-expansion bomb (refused in under 2 s),
    external entity, external parameter entity, DOCTYPE with a harmless entity, 25 MB feed, one byte over the
    limit, 65-deep nesting (64 is fine), 200,000-deep nesting without a stack overflow, bare ampersands, invalid
    dates, wrong declared encoding, Latin-1 bytes under a UTF-8 declaration, UTF-8 and UTF-16 BOMs, duplicate
    GUIDs, HTML instead of RSS, `javascript:`/`intent:`/`file:` links in feed fields, an enclosure on a private
    address, not a feed, undeclared prefixes, truncation, illegal characters, too many items, too many attributes,
    garbage input, and every fixture cut off at every seventh byte parsing without an exception.
  - EnclosureGateTest (1): the private-address fixture's enclosures, parsed, are each refused by the real
    `NetGate` before any DNS lookup.
  - FeedParserTest (17): the sample feeds field by field, enclosure choice, whitespace, blank fields, caps,
    season/episode bounds, unknown elements, case-insensitive iTunes namespace, redacted `toString()`, and 3,000
    random byte mutations of a feed without an exception.
  - FeedLimitsTest (6): spec defaults; 10,000 items parse in about 0.2 s here (asserted under 2.5 s, the parser
    enforces 10 s); 10,001 refused; the time limit stops a parse.
  - XmlPrepassTest (20), EncodingDetectorTest (13), FeedDatesTest (7, 67 date strings), DurationsTest (4).
  - EpisodeMergeTest (21), OpmlTest (11: nested import, bad URLs and duplicates, hostile files, limits, OPML 1
    spellings, round trip including tokens and special characters, 2,000-feed round trip, redaction),
    ShowNotesTest (21: scripts, iframes, forms, styles, media, SVG, MathML, templates, images and event handlers
    dropped; `javascript:`, `intent:`, `data:`, `vbscript:`, `file:`, entity-encoded and whitespace-split
    schemes refused; destinations; structure; plain text; limits), TimestampsTest (7).
  - `build-logic` ForbiddenApiCheckTest (+3). I saw the two refusing tests fail before adding the rules.
  - The `:core:feed` tests were written before the code, but Kotlin can't compile them without the API, so
    their first run was against the finished code. 7 of 158 failed on that run: 6 from one bug (the year
    pattern `(\d{2}|\d{4})` took "20" of "2026"), and 1 test mistake (a lone surrogate can't survive UTF-8
    encoding, so that case moved to the pre-pass test, which works on decoded text).
- Deviations from the spec, and why:
  - kxml2 is `compileOnly` in `:core:feed` main code, though SPEC §2 lists it for tests. The parsers must be
    written against the `org.xmlpull.v1` interface (SPEC §4) and a plain Kotlin module has no other source for
    it. Nothing ships: Android provides the interface. Tests use kxml2 through `:core:testing`.
  - `:core:feed` depends on `:core:net` for `UrlPolicy` and `redact`, so there is one copy of the URL rules.
  - Notes and descriptions are stored raw (capped) and sanitized when shown, not at parse time. The sanitizer
    can then improve without a re-fetch, and the raw HTML never reaches the screen except through it. SPEC §4
    says "(sanitized)".
  - The duplicate-GUID warning's validator links are the validators' front pages, without the feed URL:
    CLAUDE.md says feed URLs go nowhere but their own host.
  - Episode identity goes a little beyond "GUID, then enclosure URL, then title plus day when the GUID is
    missing or duplicated": the fallbacks also run for a GUID the library hasn't seen (LESSONS: publishers
    change GUIDs when moving hosts), but they never take a stored episode whose own GUID is still in the feed.
    The enclosure URL is used only when it is unambiguous on both sides; "day" allows one day either way;
    undated items match by a title only one stored episode has. Items without an enclosure aren't episodes.
  - Encoding repairs beyond the spec order: ISO-8859-1 and US-ASCII are read as windows-1252 (as browsers do),
    and a single-byte declaration on bytes that are valid multi-byte UTF-8 is overruled (the "wrong declared
    encoding" fixture). A UTF-16 declaration on single-byte bytes is ignored.
  - Limits added: 256 attributes per tag (pull parsers check duplicate attributes in quadratic time); field caps
    (titles 1,000 characters, notes 512 KiB, lists 100 entries), where a long field is cut and reported, not the
    whole feed refused; whole-document limits still refuse. Dates outside 1970–2200 and durations over 7 days
    are not believed. Unknown alphabetic time zones are read as UTC.
  - Show notes: bare http(s) URLs in the text become links; h5/h6 are plain; table cells keep their text;
    `img` is dropped with its alt text (SPEC §5: no images in M1); notes over the sanitizer limits come back as
    `Rejected`, so the UI shows a message instead. Timestamps: "John 3:16" reads as 3:16 (it only ever seeks
    within the episode); at most 500 per text; ones past the known duration stay text.
  - Not supported: RSS 1.0 (RDF) feeds (reported as not a feed), relative URLs in Atom (`xml:base`), the
    `feed://` scheme in OPML (refused as not http/https). See Later.
  - OPML export writes full feed URLs, tokens included, since import needs them; it only happens when the
    owner asks.
  - Parsers don't log themselves: they return `ParseProblem.logReason` and warnings; the log files arrive in
    S4 and the refresh log in S5.
- Manual checks for the owner: none for this session; there is no UI that parses feeds yet. S5's Developer
  screen will run the parser on the owner's real feeds.
- PR: #4 (`m1-s3-feeds-opml-shownotes`).

### M1-S2 Network gate (2026-11-08)
Plan (written before any code; tests first for every rule):
- Scope: `:core:net` only (pure Kotlin, no `android.*`), plus one forbidden-API rule in `build-logic` and a lazy
  `NetGate` in `AppGraph`. SPEC §3 and the LESSONS "Downloads" row.
- Dependencies (all on the allowlist, already pinned in the catalog): `okhttp` and `kotlinx-coroutines-core` for
  `:core:net`, `mockwebserver3` for its tests. Verification metadata regenerated from an empty Gradle home.
- Files in `core/net/src/main/kotlin/us/dikarya/podplayer/core/net/`:
  - `UrlPolicy.kt`: feed-supplied URL parsing (http/https only, length cap, ambiguous numeric hosts such as
    `127.1` refused), user-visible link check (http, https, mailto), `redact(url)` and `scrubUrls(text)`.
  - `AddressClassifier.kt`: loopback, private, link-local, CGNAT, unique-local, site-local, multicast,
    unspecified, broadcast/reserved, and the IPv4 embedded in IPv4-mapped, IPv4-compatible, NAT64 and 6to4 forms.
  - `AddressPolicy.kt`: the owner-approved host (typed feed URL), matched per host and per request.
  - `GatedDns.kt`: filters resolved addresses. `Guards.kt`: application interceptor for literal-IP hosts and the
    user agent, network interceptor re-checking the connected socket address.
  - `RedirectInterceptor.kt`: manual redirects, at most 5 hops, each re-checked, credentials dropped on a host
    change, a `RedirectChain` (301/308 vs 302/307, the permanent URL) attached to the final request.
  - `NetGate.kt` / `NetConfig.kt`: the one OkHttp client (connect 15 s, read 30 s, no automatic redirects, no
    proxy, no cache, no cookies, explicit connection pool), per-policy clients sharing pool and dispatcher,
    `callFactory(policy)` (a `Call.Factory`, so other modules never hold an `OkHttpClient`), and `fetch()`.
  - `BodyLimit.kt`: size-limited reading (SPEC §3 limits, checked on decompressed bytes) with a per-kind total
    time limit. `ConditionalGet.kt`: `Validators` (ETag, Last-Modified) sanitized so a hostile value can't crash
    the next request. `NetError.kt` / `FetchResult`: typed results, messages scrubbed of URLs.
  - `download/`: `RangeDownloader` (Range + If-Range resume, servers ignoring Range, Content-Range checks,
    416 handling, stall watchdog, progress, cancellation that waits for the writer to stop), `DownloadSink`
    (+ file implementation), typed results with restart reasons.
- Tests first, in `core/net/src/test/` (MockWebServer on 127.0.0.1 behind a fake resolver): redact; URL policy;
  classifier table; DNS filter; redirect to 127.0.0.1, 10.x, 169.254.169.254, [::1], fc00:: refused; loop stops at
  5; typed local host allowed only for that host; 301/308 vs 302/307 reporting; body over the limit (declared,
  chunked, gzip bomb); total time limit; conditional GET and hostile validators; user agent and client settings;
  Range resume; server ignoring Range; changed file; slow drip stall; steady slow server completes; dropped
  connection then resume; cancellation; disk full; redirect to a private address during a download.
- `build-logic`: forbidden-API rule `okhttp-client-outside-net` (resolves the S2 "Later" item), with a sample and
  test.

Result:
- Done (file names differ slightly from the plan: redirects live in `Redirects.kt`, limits in `NetConfig.kt`,
  validators in `Validators.kt`):
  - `NetGate`: the single OkHttp client. Connect 15 s, read 30 s, no call timeout, automatic redirects off,
    `Proxy.NO_PROXY`, no cache, no cookies, explicit connection pool. One client per `AddressPolicy` built with
    `newBuilder()`, so pool and dispatcher are shared, and pooled connections are only reused under an equal
    policy (OkHttp compares the `Dns`). Other modules get a `Call.Factory` wrapper (`callFactory(policy)`), never
    the `OkHttpClient`, so nobody can `newBuilder()` the gate away. `fetch()` returns a typed `FetchResult`
    and never throws for network or server problems.
  - Address filter, three layers: `GatedDns` (drops blocked answers, fails if none are left), `UrlGuard`
    (IP-literal hosts, which OkHttp connects to without asking the Dns; ambiguous numeric hosts; user agent),
    `ConnectionGuard` network interceptor (re-checks the connected socket address before the request is
    written). The owner-approved host bypasses all three, for that host only.
  - `RedirectInterceptor`: at most 5 hops, each going back through all three layers. Relative Locations are
    resolved; non-http(s) or missing Locations are refused. `Authorization`, `Cookie` and
    `Proxy-Authorization` are dropped when scheme, host or port changes. Only GET/HEAD are followed. The
    `RedirectChain` is attached to the final request (`Response.redirectChain`), so ExoPlayer calls get it too.
  - `UrlPolicy.checkFeedUrl`, `UrlPolicy.isAllowedLink` (http, https, mailto; whitespace and control
    characters removed first, as browsers do), `redact(String)`, `redact(HttpUrl)`, `scrubUrls(text)`.
    `NetError.Network` details and every `toString()` of a type that holds a URL are redacted.
  - `BodyLimit` (FEED/OPML 20 MiB, CHAPTERS/TRANSCRIPT 5 MiB, IMAGE 10 MiB) counts decompressed bytes;
    `NetLimits.MEDIA_MAX_BYTES` is 2 GiB. `Validators` handles conditional GET and If-Range.
  - `download/RangeDownloader`: Range + If-Range (strong ETag, else Last-Modified, else restart), 200 to a
    Range request restarts in the same response (`RangeIgnored`, or `FileChanged` when the validator differs),
    Content-Range checked (wrong start or multipart: one retry from zero), 416 with `*/<size on disk>` means
    already complete, `Accept-Encoding: identity`, size cap, stall watchdog (`StallPolicy`), throttled progress,
    storage errors kept apart from network errors, partial bytes flushed and kept on every failure. On
    cancellation it cancels the call and waits until the writer has stopped before rethrowing.
    `DownloadSink` plus `FileDownloadSink` (fsync on close).
  - `AppGraph.netGate` (lazy; user agent from `BuildConfig.VERSION_NAME`, so `buildConfig` is now on in `:app`).
  - Forbidden-API rule `okhttp-client-outside-net`: the `OkHttpClient` token anywhere outside `:core:net`.
  - `:core:net` has no `android.*` imports (the existing `android-in-plain-module` rule checks that).
  - LESSONS "Downloads" row as tests: no Range support, wrong Content-Range, slow drip, silent server,
    dropped connection then resume, tracker redirect chains, no exact-size requirement (chunked bodies are
    accepted). Tracker blockers breaking hosts can't be tested here; the download log arrives in S5.
- Tests added (131: 129 in `:core:net`, 2 in `build-logic`):
  - RedactTest (15), UrlPolicyTest (11), AddressClassifierTest (9: every SPEC range, its neighbours, the
    mapped/compatible/NAT64/6to4 forms, and the literal parser), GatedDnsTest (9).
  - AddressGateTest (18): a redirect to 127.0.0.1, 10.x, 169.254.169.254, [::1], [fc00::1], [::ffff:127.0.0.1],
    a name that resolves to loopback, or `127.1` is refused, and the server sees only the first request. The
    typed host is allowed, and only that host (the same server under another name or literal is refused).
    An enclosure on 192.168.0.1 is refused. The raw `Call.Factory` follows good redirects and refuses bad
    ones. `ConnectionGuard` refuses loopback even behind a Dns that doesn't filter.
  - RedirectTest (14): the loop stops at 5 (6 requests); 5 hops still work; 301/308 vs 302/303/307;
    A-301-B-302-C gives permanent URL B; relative Locations; missing Location; non-http schemes; credentials
    dropped across hosts and kept on the same host; Range survives a redirect; no secrets in `toString()`.
  - BodyLimitTest (12): at the limit OK; declared over the limit; chunked over the limit; gzip bomb (8 MB of
    zeros against a 1 MB limit); slow drip past the total time limit; read timeout; HTTP errors; dropped
    connection; no query strings in error details; unknown host.
  - ConditionalGetTest (8), ClientConfigTest (7: settings, shared pool, `Call.Factory` isn't the client, exact
    user agent replacing ExoPlayer's, version sanitizing).
  - RangeDownloaderTest (26): every case above, plus progress, cancellation (no write after `cancel` returns,
    then resume to a byte-exact file), disk full, a redirect to a private address writing nothing, and
    Content-Range parsing.
  - `build-logic` ForbiddenApiCheckTest (+2): `OkHttpClient` is refused in `:app`, `:playback`,
    `:core:imagesandbox`, `:core:feed` and `:core:jobs`, and allowed in `:core:net`. I saw this one fail before
    adding the rule. The `:core:net` tests were written before the code too, but Kotlin can't compile them
    without the API, so their first run was against the finished code. Two failed on that run because of test
    mistakes (MockWebServer's `url()` says `localhost`, not `127.0.0.1`), and I fixed the tests.
- Deviations from the spec, and why:
  - Owner approval is per host, as SPEC §3 says ("may use its own host"). CLAUDE.md says "unless the owner typed
    that exact feed URL". I read that as the trigger for the approval, not a limit to one URL, so the feed's
    enclosures on its own home server work. `AddressPolicy.ownerTyped(url)` takes the host; S4/S5 store it with
    the feed. If the owner wants it limited to the exact URL, it's a one-line change.
  - Also blocked, beyond the SPEC list: 0.0.0.0/8, 240.0.0.0/4 (including broadcast), fec0::/10 (site-local),
    and the IPv4 inside IPv4-compatible, NAT64 (64:ff9b::/96, used by IPv6-only mobile networks) and 6to4
    addresses. Not blocked: 198.18.0.0/15 (benchmarking), because "fake-IP" VPN and proxy apps answer every
    DNS query from it and blocking it would break all traffic for their users; TEST-NETs (not routable anyway);
    Teredo.
  - A DNS answer that mixes public and private addresses keeps the public ones instead of failing the host.
    OkHttp only connects to what the Dns returns, so this is just as safe and more tolerant of misconfigured
    dual-stack hosts.
  - Numeric hosts that aren't a plain dotted quad (`127.1`, `2130706433`, `0177.0.0.1`) are refused outright.
  - System proxies are ignored (`Proxy.NO_PROXY`). Through a proxy, the gate never sees the target address.
    VPNs still work: they act below the app.
  - Total time limits per kind, which SPEC §3 doesn't list (CLAUDE.md: every parser has time limits): 2 min for
    feeds and OPML, 1 min for chapters, transcripts and images. Downloads have none, as the spec says.
  - "Read stalls 30 s" became two checks: the socket read timeout (30 s) and a stall watchdog (fewer than
    1 KiB in any 30 s window). The watchdog catches a slow drip that keeps the socket busy.
  - "MB" is read as MiB (1,048,576 bytes).
  - Header values from servers (ETag, Last-Modified) longer than 256 characters, or containing anything but
    printable ASCII, are dropped. OkHttp would throw when sending them back.
- Manual checks for the owner: none for this session. There's no UI yet. The acceptance item "a feed you
  control that points an enclosure at a private address is refused" can be tried once S5's Developer screen
  exists.
- PR: #3 (`m1-s2-network-gate`).

### M1-S1 Project skeleton and guardrails (2026-11-08)
- Done:
  - Gradle 9.9.0 wrapper (distribution SHA-256 pinned), AGP 9.5.1 with built-in Kotlin, Kotlin 2.4.21, version
    catalog with every allowlisted library at its current stable version (looked up 2026-11-08).
  - All nine modules from CLAUDE.md. They're empty except `:core:model` (`assertInvariant`) and `:app`. Module
    dependencies are declared now: feed/net → model; data → model, feed; jobs → data, net, feed; playback → data,
    net, model; imagesandbox → net; app → all.
  - Convention plugins in `build-logic/`: compileSdk/targetSdk 37, minSdk 29, JDK 21 toolchain and Java 17 bytecode
    for every module, set in one place (`Conventions.kt`). Plain modules compile with `-Xjdk-release=17` and are
    linted for NewApi through `:app` (`checkDependencies`).
  - `LICENSE` (MPL-2.0 text from mozilla.org). The Exhibit A notice is on every `.kt`/`.kts`, the XML resources,
    TOML, properties and the CI YAML.
  - Guardrails in `./gradlew check`: `checkLicenseHeaders` (root), `checkForbiddenApis` and
    `checkClosedDependencies` (every module plus root), Gradle dependency verification (`gradle/verification-metadata.xml`,
    401 components, sha256), lint with warnings as errors.
  - GitHub Actions: `check` plus `assembleRelease` on every push and PR. Actions are pinned by commit SHA and the
    wrapper jar is validated.
  - `:app`: semantic color tokens and the Material 3 mapping; theme setting (Dark default, Light, Use system) in
    DataStore. The first frame waits for the saved theme (1 s cap). Bottom navigation (Home, Discover, Library,
    Queue placeholders), a Settings icon leading to Settings › Appearance, an empty mini-player slot, and edge-to-edge.
  - Debug builds: StrictMode, and `assertInvariant` crashes. Release builds: logs only. Both live in per-build-type
    source sets, so StrictMode code is not in release.
  - `README.md` (build, install, checks, verification regeneration), `docs/THIRD_PARTY.md`.
- Tests added (65, all passing):
  - `build-logic`: HeaderCheckTest (10), ForbiddenApiCheckTest (16), ClosedDependencyCheckTest (6), and
    GuardrailFunctionalTest (10). The functional tests run the real tasks in throwaway Gradle projects. They prove
    that the header, forbidden-API and closed-dependency checks fail the build on bad samples, including a
    transitive banned dependency and one that can't be resolved, and pass on clean code. Bad samples are in
    `build-logic/src/test/resources/samples/*.sample`, outside every scanned set.
  - `:app`: AppSettingsTest (7): fresh install is Dark, Light persists across a store restart, a corrupt file falls
    back to Dark. NightModeMappingTest (3). ColorTokensTest (5): WCAG AA on every surface, tokens match the spec,
    and the XML window backgrounds match the tokens.
  - `:core:model`: InvariantsTest (4).
  - `:app` debug: StrictModeFilterTest (4): our frames crash; vendor-only stacks and look-alike packages only log.
  - Also checked by hand: a `WebView` import added to `:app` fails `./gradlew check`, and a corrupted checksum in
    the verification metadata fails the build. Both were reverted.
  - The first CI run failed: verification metadata generated with a warm local cache missed two POMs/BOMs on the
    `build-logic` plugin classpath. I regenerated it from an empty `GRADLE_USER_HOME` and confirmed with a second
    clean-cache build. The README now says to always regenerate that way.
- Deviations from the spec, and why:
  - Light `textQuiet` is #5C6E80, not #617385. The spec value is 4.26:1 on surfaceElevated, below WCAG AA; the spec
    allows adjusting. All other tokens are as specified.
  - The forbidden-API check goes beyond SPEC §14 with rules taken from CLAUDE.md: other HTTP clients
    (`HttpURLConnection`, `openConnection`, `openStream`), Coil networking, `import android.` in plain modules, and
    hex/named colors in `:app` outside `ui/theme`. It's a strict token scan that includes comments, so even a comment
    naming `WebView` fails it.
  - Settings › Appearance was built now, in minimal form; the full Settings arrive in S9. The "Light persists across
    restart" check needs a way to switch.
  - StrictMode: the thread policy logs every violation, and crashes only when our own package
    (`us.dikarya.podplayer.*`) is on the stack (`StrictModeFilter`). On the owner's Galaxy S24 Ultra (Android 17),
    Samsung's framework `android.app.IdsController` reads SharedPreferences on the main thread during every
    activity resume. The original penaltyDeath killed the app at launch even though no app code was involved.
    The VM policy only logs. Untagged-socket detection is off (OkHttp doesn't tag sockets).
  - Android cloud backup is off (`allowBackup=false`, plus extraction rules that exclude everything from cloud
    backup), because feed URLs can carry tokens. Device-to-device transfer is still allowed. Our own backups are S4.
  - The header check enforces `.kt`, `.kts`, `.java` and `.aidl` (AIDL arrives in S6). XML, TOML and YAML have the
    notice, but it isn't enforced. The six Material Symbols icons are Apache-2.0 and keep no MPL notice (THIRD_PARTY.md).
  - Lint ignores the time-dependent checks (`GradleDependency`, `NewerVersionAvailable`,
    `AndroidGradlePluginVersion`, `OldTargetApi`), so CI doesn't fail just because upstream shipped a release.
  - AndroidX ships two prebuilt native libraries inside its AARs (Compose `libandroidx.graphics.path.so`,
    DataStore `libdatastore_shared_counter.so`). They aren't our native code; they're listed in THIRD_PARTY.md.
- Checked on the owner's phone (Galaxy S24 Ultra, Android 17), signed with the release key: the debug build
  installs, opens dark with Home/Discover/Library/Queue and the Settings icon, and runs with no crash.
- Confirmed by the owner on the phone (2026-11-08): Light persists across a force stop and relaunch, and
  "Use system setting" follows the system dark-mode toggle.
- Manual checks for the owner (still open):
  - TalkBack reads "Settings" on the gear, "Back" on the arrow, and the tab names on the bottom bar.
- PR: #1 (skeleton, guardrails, shell) and #2 (release-key signing, StrictMode fix), both merged.

## Decisions made during the build
- Background refresh (owner, 2026-11-18, replacing SPEC §8's 4-hour default): a setting, by default every 15 minutes
  on Wi-Fi and every hour on mobile data; mobile data can be turned off. Pull-to-refresh on Home, Library and a show.
- Queue (owner, 2026-11-18): starting another episode takes the one you were listening to out of the queue ("if I
  switch out, I probably lost interest"); its position is kept. One never listened to (at 0) stays.
- Home (owner, 2026-11-18): started and played episodes stay in place in "New episodes", dimmed; "played" in the
  library still means finished (98%), so started episodes resume.
- Text (owner, 2026-11-18): episode titles 14 sp in lists, the show's name 14 sp medium on its own line above
  the title ("put the name of the podcast above and the episode name below").
- applicationId and package root: `us.dikarya.podplayer` (owner's domain dikarya.us). No `.debug` suffix, so M1 data
  carries over to a release build signed with the same key. (Owner, M1-S1 planning.)
- JDK 21 compiles everything; bytecode is Java 17. JDK 21 is what's installed. Java 17 is the safe level for
  Android consumers, and `-Xjdk-release=17` keeps plain modules off JDK 21-only APIs that crash on old Android.
- No toolchain auto-download (no foojay plugin): the daemon is pinned to JDK 21 in `gradle/gradle-daemon-jvm.properties`.
- JUnit 4 for now (Robolectric and Android tests use it). Jazzer (S11) may bring JUnit 5 for the fuzz targets only.
- compileSdk 37 (major release). Minor SDK levels 37.1/37.2 aren't needed.
- Theme settings live in `:app` (`settings/AppSettings.kt`, DataStore file `datastore/settings.preferences_pb`).
- No flash of the wrong theme: no splash library. An `OnPreDrawListener` holds the first frame until DataStore has
  answered, and `UiModeManager.setApplicationNightMode` (API 31+) makes the system starting window match the saved
  theme from the second launch on. On API 29–30, and on the very first launch, the starting window follows the
  system theme for a moment.
- Signing key (owner, 2026-11-08): it's kept on the owner's machine in `~/keystores/podplayer/` (PKCS12,
  RSA 4096, 50 years, alias `podplayer`), and the owner keeps the offsite backup text file. Certificate SHA-256:
  `0F:C9:66:04:4F:25:30:68:1D:C7:05:09:B6:95:16:CF:A2:D6:DC:55:28:C3:48:B6:4C:99:82:C1:73:DB:27:64`.
  Debug builds are signed with it too, so the M1 daily-use debug install can be updated by a release build
  without losing data. CI has no key and builds unsigned releases.
- Nav icons are Material Symbols vector drawables copied into `res/drawable`, not the Compose icons artifact.
- The closed-dependency check is a denylist (SPEC §2 "Never" list plus named crash, analytics, ad, WebView, FFmpeg and
  native-media groups, and `coil-network-*`). It covers every resolvable classpath of every module (all variants,
  unit and instrumented tests, compiler plugins, lint checks) and the root build script classpath, which holds
  the Gradle plugins.

- Network gate (M1-S2): callers get a `Call.Factory` per `AddressPolicy`, never an `OkHttpClient`. Redirects are
  followed by an application interceptor, not by OkHttp, so the same checks cover `fetch()`, downloads and
  ExoPlayer. A feed's new URL after redirects is `RedirectChain.permanentUrl`: the end of the leading run of
  301/308 hops.

- Feeds (M1-S3): the parsers take an `XmlParserProvider` (the app passes `Xml.newPullParser()`), return typed
  results and never throw for bad input. Episode notes are stored raw and sanitized at display time.
  `EpisodeMerge.fingerprint` is stored per episode so unchanged items cost no write; bump its `VERSION` when
  its fields change.
- Source files hold no invisible characters (BOM, U+FFFE, no-break space): spell them as code points
  (`Char(0xFEFF)`) or regex escapes (`\xA0`). The file-writing tool turns `\uXXXX` escapes into the
  characters themselves, and lint refuses a BOM in the middle of a file.

- Data layer (M1-S4): `AppGraph.data` (`DataLayer`) opens the database in the background; consumers call
  `awaitRepositories()` or watch `state`. Never build Room any other way than `PodDatabases.builder`. A schema
  change needs a version bump, a migration in `Migrations.ALL` and a seed in `MigrationSeeds` (tests enforce
  all three). Settings that must not travel with a backup go in `DeviceSettings`; everything in `AppSettings`
  is backed up. Workers are built by `PodplayerWorkerFactory`.

- Jobs (M1-S5): `AppGraph.jobs` (`Jobs`) owns refresh (`refresher`, `refreshNow`) and downloads (`downloads`).
  Downloads are queued with `Downloads.enqueue`, never by running `DownloadRunner` directly, and a run needs a
  queued record. Nothing is `Complete` until `AudioProbe` accepts the file. Debug-only screens go through
  `BuildTypeSetup.debugScreen`; main and release code never name them (forbidden-API rule, release unit tests).
  Test temp files: Robolectric needs room in `/tmp` (a full per-user quota there makes every Robolectric test
  fail with "Disk quota exceeded" or "Failed creating temp file"). Since S6 its temp files go to each module's
  `build/tmp/robolectric` instead.

- Images (M1-S6): artwork only through `AppGraph.images` (`ImageSandbox`): `artwork.artwork(url, approvedHost)`
  or the `rememberArtwork` / `ArtworkImage` composables in `:app`; Media3 and Android Auto get
  `artworkUri(...)` / `cachedArtworkUri(...)` (content URIs of cache files, or null) and the session must use
  `ArtworkBitmapLoader`. Never build another Coil `ImageLoader`, never put artwork bytes in `MediaMetadata`
  (forbidden-API rules). Code that decodes images belongs in `core/imagesandbox/.../sandbox/` only and runs in
  the isolated process. `PodplayerApp.onCreate` returns at once in that process; anything added to start-up
  goes after that check.

- 2026-11-09, owner: a restored backup keeps each feed's owner-approved host (a hand-crafted backup is not a
  realistic threat); and media3-inspector is allowed (SPEC §2).
- 2026-11-09, owner: the download probe keeps driving Media3's extractors directly; it does not switch to
  `MetadataRetriever`. The trial findings that led to this:
  1. Memory. While it prepares, `MetadataRetriever` keeps loading and holds every sample in memory, with no byte
     limit, until all announced tracks have a format. A file that announces a track it never fills never
     finishes preparing. In a scratch run, an FLV announcing video but carrying only audio (300 MiB) kept 300 MiB
     on the heap until cancelled. A phone app has 256–512 MiB, so one hostile download could crash the app
     (CLAUDE.md: every parser needs a byte limit). The current probe throws sample data away and refused that
     file as Video in 0.1 s, with no memory growth.
  2. Duration. It stops at preparation, so audio whose container states no duration (FLV, and WebM/Matroska as
     browsers record it) has an unknown duration and would be refused as "no duration". The current probe reads
     on to the last sample (4.6 s measured on the test file) and accepts it.
  - Also: it posts its error check 100 ms later on its own `HandlerThread`. That's fine on a phone, but under
    Robolectric every refusal (random bytes, empty, truncated, missing) hangs until the time limit unless the
    test advances the shadow clock.
  - What works with it: audio and duration (MP3, WAV, truncated MP3), images as non-audio, track formats for
    the video check.
  - A 16 MiB read cap on its data source did stop the memory growth (refused after 0.3 s). But the cap is a new
    limit: ID3 tags with chapter images can be large. It reports a plain `IOException` that is hard to tell
    apart from a damaged file. And it doesn't solve point 2.
  - Two `AudioProbeTest` cases pin both properties, so any future switch would have to keep them.

- Playback (M1-S7, owner answers during planning, 2026-11-11):
  - 99% of an episode counts as played (98% since 2026-11-15, owner; SPEC §10). It stays loaded until it ends or the owner moves on; at the real end it
    leaves the queue and the next one starts.
  - Streams buffer 10 to 15 minutes ahead and 5 minutes behind (byte cap 96 MiB), for driving through dead zones.
  - A downloaded episode always plays from its file. A download that finishes while its episode streams takes
    over at the next pause or seek, never mid-play; a file that fails falls back to the stream at the same spot.
  - The owner's car sends Play whenever it connects. Owner, 2026-11-15: ignoring it is **per device and opt-in**
    (Settings › Playback › "Ignore automatic Play from", devices listed by their Bluetooth name), so nobody's
    headphones seem broken; this is how CLAUDE.md's "never auto-start on Bluetooth connect" applies to Plays a
    device sends. For a ticked device, the first Play from anything but our own screens within 2 minutes of it
    connecting (or of a process start while it's connected) is ignored; a second press plays; opening the app
    cancels it. No Bluetooth permission: the name comes from `AudioDeviceInfo.getProductName()`. (The first
    version's 10 s / 5 s windows let the car's Play through; see the 2026-11-13 entry.)
  - Playing an episode puts it at the top of the queue; the player holds it plus the next queued episode.
  - A car's or headset's next/previous buttons skip forward/back within the episode.
- Playback code (M1-S7): only `PlaybackEngine` changes playback state. `PodPlayer` is what the session exposes;
  route new controller commands through the engine there. `SessionCallback` decides who may do what; items from
  controllers are resolved by episode id only. The service gets its dependencies from `PlaybackHost`
  (`PodplayerApp` → `AppGraph.playbackDependencies`). Our screens use `AppGraph.playback` (`PlaybackClient`).
- Browsing UI (M1-S8): screens get a `BrowseDeps` (`AppGraph.browse`) and a plain AndroidX `ViewModel` each, built in
  `AppShell` with `viewModel { … }`. View models see playback only as `PlaybackControls` (state + commands); tests use
  `FakePlayback`, a real `DataLayer` in a temp folder (`BrowseTestEnv`) and `awaitState`. Network requests from the
  UI go through `GateFetch` (the gate's `fetch`). Artwork composables read `LocalImageSandbox` (null in UI tests:
  placeholders only). Compose UI tests register their host activity with Robolectric (`BrowseUiTest`) and wait in
  real time, since Compose's `waitUntil` runs on virtual time under Robolectric. In composables, read strings through
  `LocalResources`/`stringResource`, not `LocalContext.current.resources` (lint fails the build).
- Player, queue and settings (M1-S9): the player, queue, settings and logs screens follow the S8 pattern
  (`PlayerViewModel`/`QueueViewModel` over `BrowseDeps`; `SettingsViewModel`/`LogsViewModel` over `SettingsDeps`,
  `AppGraph.settingsDeps`). Queue edits go through `QueueRepository` only (`move`, `shift`, `playNext`, `remove`).
  Change Wi-Fi only through `Jobs.setDownloadsWifiOnly`, never the setter alone. Logs leave the phone only through
  `LogExport.writeTo`, called from the Export button, into `cache/exports/`, shared by the `…logexport`
  FileProvider. Compose UI tests close their env with `CloseAfter` outside the Compose rule.
- 2026-11-12, owner: artwork for Discover search results may be fetched from Apple's image servers
  (`*.mzstatic.com`); it counts as part of "Apple's podcast search when the owner searches" (CLAUDE.md). It goes
  through the gate and the image sandbox like all artwork, and only for results the owner is looking at.
- Starred and import (M1-S9a): stars change only through `Repositories.starred` (`StarredRepository`), which
  writes the flag, the time and a Starred/Unstarred episode action together; screens call
  `EpisodeActions.toggleStar` and show `StarUndoBar(actions)`, which uses the shell's `LocalSnackbars`. The 98% rule
  is `PlaybackRecord.countsAsPlayed` in `:core:model`; nothing else may hard-code the fraction. The import file
  format is `ImportFile` (`:core:data` `importing`, version 1); M1-S9c writes it and `ListImportViewModel` reads it.
  List imports pace Apple requests with `BrowseDeps.importPacer` and never subscribe with `ownerTyped = true`.
- Auto-download and clean-up (M1-S9b): auto-downloads are queued only by `AutoDownloader` through
  `Downloads.enqueue(id, auto = true)` (tag `download-auto`, own network rule, no foreground service). Change the
  auto network rule and clean-up settings through `Jobs.setAutoDownloadWifiOnly` / `Jobs.setCleanUp`. Downloads are
  deleted by clean-up only through `DownloadRunner.cleanUp`, which holds the per-episode lock and re-checks
  `CleanUpRules`. The library side is `Repositories.downloadRules`; per-show "Download new episodes" is
  `FeedSettingsRepository.setAutoDownload` (a time, not a flag). New subscriptions get the default through
  `Subscriptions`.
- 2026-11-17, owner (M1-S11 session prompt): **Android Auto (M1-S10) is deferred.** Nothing of it is built;
  `SessionCallback.onGetLibraryRoot`/`onGetChildren` still return an empty root, and the acceptance
  checklist's Auto item is marked deferred. The reason was cut off in the prompt as it reached the session
  (see "Questions for owner").
- Hardening (M1-S11): fuzz targets live in `:core:feed`'s `fuzz` source set (JUnit 5 there only); a finding
  becomes a file in `core/feed/src/fuzz/findings/` plus a named unit test for the fix. Feed-supplied URLs need
  `//` after the scheme and a plain host name (`UrlPolicy`). New screens should pass `AccessibilityAuditUiTest`
  (add a case per screen). A new file in `app/src/debug` is covered by `DebugSourceSetAbsentTest` on its own.

- M2 planning (owner, 2026-12-20): M1 closed after a month of daily use with nothing noticed lost. Sync server:
  nginx instead of Caddy on the owner's existing host, the owner runs the privileged steps; private repository
  `podplayer-server`, stack left to Claude (Flask + gunicorn, pytest). Sync client in a new plain-Kotlin
  `:core:sync` (CLAUDE.md row added; "wherever makes sense"). No separate Inbox: Home's New episodes gets dismiss
  and swipe actions. Android Auto stays deferred. The second device for the sync gate is the emulator.
  Feed URLs may go to the owner's own sync server, stored there as received (owner: the host's other users are
  trusted); CLAUDE.md's feed-URL rule now says so.

- Home triage (M2-S4): dismissals change only through `repos.newEpisodes` (`NewEpisodesRepository`), which gives each
  one a time no other has, so Undo puts back exactly what it took. `episodes.dismissedAt` is never written by a
  refresh (`EpisodeFeedFields` leaves it out). `episodes.latest` is Home's New episodes and leaves dismissed episodes
  out; nothing else filters on it. "Dismiss all" takes the cutoff read with the drawn list (`NewEpisodesRepository.list`:
  top row plus the highest stored episode id, in one SQL statement), never the state at tap time. A Home row's swipe state is plain `remember`, not saveable, so a row that comes
  back after Undo is in place.

- Ad skipping (M2-S5): breaks come only from chapters the show titles as ads (`AdChapterWords`; no format has an ad
  flag), 10 s to 10 min each, merged into spans of at most 10 min. Off by default; paid ads and promos on, requests
  for support and intro/outro chapters off. The break holding the position of the last seek, resume, chosen start or
  jump of our own plays ("landed"), so seeking into a break plays it and jumps never chain. Undo goes back to the
  break's start and switches it off for that episode. A break that reaches the end or the outro ends the episode
  through the outro path. Our seek bar holds ad and outro skips while dragged (30 s at most).

## Questions for owner
<!-- Blockers or choices that need the owner. Do not work around them. -->
- From the M2 phone checks (2026-12-23):
  - Answered the same day: fix `PcmReader`'s speed (done); try sounds from two or three more shows before changing the
    default match threshold (0.60); move the loudness and sound sections above the feeds on the Developer screen.
  - Answered 2026-12-24: the match threshold is 0.80 (#43 merged).
  - The show page's first screen shows no episodes. Cause: everything above the list is 620 dp tall for Ship It Weekly,
    and about 495 dp of it fit above the mini player. The title and description take 305 dp; the settings, buttons and
    "Download new episodes" row take 315 dp. Suggested: one "Show settings" button in the row with refresh, share and
    sort opens a sheet with speed, loudness, intro, outro, ad skipping, "Download new episodes" and the show's sounds.
    That leaves about 360 dp above the list, so the first episode shows whole. OK?
- From the bug-audit fixes (2026-12-20); none blocks anything, the code stays as described until answered:
  - PLAY-3, answered 2026-12-24: a replay keeps its place; from 98% on, an episode still starts over.
  - FEED-9 (deferred): an item with a new GUID can still claim an older same-title row (with its download and played
    mark). Tightening "a day either way" to about 14 hours helps dated feeds; undated host moves look exactly like an
    undated daily show. Which wins? Should a download be marked stale when a match changes the enclosure URL?
  - JOBS-7 (deferred, also question 15 of the audit): a 200 with no length cut off by a clean close counts as complete.
  - PLAY-1: a controller's remove, replace, clear and move are ignored entirely. Should removing the next item take it
    out of Up Next instead? PLAY-2: `seekTo(index, position)` with an explicit position still starts there.
  - PLAY-4: the longer of the player's and the library's length drives the 98% mark, with no threshold.
  - PLAY-5: a finished download now leaves the broken-files set, so "a failed splice streams for the rest of the
    session" no longer holds once the file is downloaded again.
  - FEED-2: a dated episode published between subscribing and a late first refresh is skipped when the feed also has
    undated items. NET-2: a move to another scheme, host or port (http→https included) is stored without credentials.
  - NET-3: block all of `64:ff9b:1::/48` (cuts off IPv4-only hosts on such networks) or keep decoding only /96?
  - FEED-3: mailto links with fields other than subject/body now show as text. FEED-5: IST is read as India time.
    FEED-6: keep a date whose zone can't be read, as UTC?
  - BAK-2: a staged restore found broken at start is dropped and only logged; show a message? BAK-5: validation
    stops at 10 minutes, reported as "too large". BAK-7: exports in the backup folder are still offered for restore.
    BAK-9: up to 3 damaged plus 3 replaced copies are kept.
  - JOBS-4: retry backoff still grows with every stop, so 13 real failures can exceed the "about a day" message;
    asking again restarts the count. JOBS-8: a persisted "being removed" marker needs a schema change (the in-memory
    one is lost on a crash); sweep `media/<id>` folders with no show?
  - BAK-1: `appScope` now logs a failed coroutine in release builds instead of crashing. Long-lived collectors run
    there (settings, refresh schedule, download watcher, playback), so one that fails on an I/O or database error
    stops until the next start instead of the app restarting. Keep the handler, or keep only the `DeviceSettings`
    guards (which alone fix the reproduced crash loop)?
  - Commit the audit's `BUG_REPORT.md` (code comments and commits cite its finding IDs), or keep it out?
  - UI2-8: should the seek bar fall back to the feed's duration while the stream's is unknown (current) or not?
- From the CodeRabbit/Codex review (2026-12-01); none blocks anything, the code stays as it is until answered:
  - Home: with only kept-aside episodes, should the "find a show" message stay below Continue and Starred?
  - Bluetooth: until settings load after a cold start, a Play from any device is ignored (fail closed). Accept, or
    hold the Play until settings load?
  - Backups to a SAF folder: write under a temporary name and rename once complete?
  - A staged restore that keeps failing leaves only "couldn't open" with OK. Add "Discard the restore and open my
    library"?
  - An unreadable settings file blocks backups, migrations and restore staging. Acceptable?
  - Imported marks: same-title episodes under 2 days apart never get them (IMPORTING.md rule). Keep it?
  - Atom content with no `type`: RFC 4287 says plain text; feeds often mean HTML. Strict or lenient (current)?
  - Owner approval of a private host: the exact feed URL (CLAUDE.md) or the whole host (SPEC §3, current)? See also
    the S2 item below.
  - `.claude/settings.json`: add a deny entry for `git push *:main` (the current rules miss that form)?
  - AGP's own analytics library is on the build classpath (sends nothing without opt-in). Record an exception?
- M1-S15 (2026-11-18), doesn't block anything: CLAUDE.md's list of allowed network calls names subscribed hosts,
  Apple's search and the owner's server. Previews (a typed address since M1, and now a tapped search result, as the
  owner asked) contact a feed's host before it is subscribed, only when the owner asks for that preview. Should
  CLAUDE.md say so? It was left unchanged. M1-S17 adds to this: playing an episode of a show kept aside (not
  subscribed) contacts its audio host and the show's artwork host, again only when the owner taps Play or opens it;
  nothing of a kept-aside show is fetched in the background.
- Two S2 design choices to confirm, from the review pass (2026-11-09). Neither blocks a session; the code stays as
  it is until the owner says otherwise.
  - Owner approval is per host: `AddressPolicy` approves every port and path on the host the owner typed, while
    CLAUDE.md says "that exact feed URL". S2 chose the host so a private feed's own media and images work too.
  - A hostname that resolves to a mix of public and private addresses keeps its public addresses (`GatedDns`)
    instead of being refused outright.
- M1-S11 (2026-11-17), neither blocks anything:
  - The reason for deferring Android Auto was cut off in the session prompt ("deferred by the owner
    (2026-11-…"). Please add it to the decision under "Decisions made during the build".
  - `CLAUDE.md`'s "Commands" list could gain `./gradlew :core:feed:fuzz -PfuzzDuration=10m` (fuzz both
    parsers). Sessions may not edit `CLAUDE.md`, so it's documented in the README instead.

## Later
<!-- Ideas and fixes outside the current session's scope. -->
- AAC in loudness and sound search (2026-12-23) is still slow: 18× real time and 98 s of CPU per hour of audio, nearly
  all of it one round trip to the codec per 23 ms frame. Raw AAC frames don't say where they end, so they can't be
  joined as MP3 frames are. To look into: Android 15's several access units per buffer (`MediaCodec.queueInputBuffers`,
  where the codec supports it), or ADTS headers so that frames can be joined.
- Small things from the M2 phone checks (2026-12-23):
  - "Dismiss all" shows nothing for about 2 s with 72,611 episodes, and its Undo takes about 2 s.
  - When "Skip ad" appears it touches the play button and pushes the controls down, partly off the first screen.
  - Deleting a sound on the show page is immediate: no question and no Undo.
  - "Mark ad sound" can't play the chosen part before saving.
- Sound templates (M2-S6): matching while streaming (over what ExoPlayer has buffered) once the phone's
  "CPU per hour of audio" on the Developer screen is known to leave room for a second decode during playback; one
  shared decode for loudness and sound matching if those numbers show the two decodes cost too much; "Mark ad sound"
  from a stream (a ranged fetch of the 10 s through the gated client); playing a saved sound back on its show page.
- Break rules (M2-S7): corrections stay on this phone (M2-S10 sync has no place for them); with "marks start and end"
  a missed end can pair with the next start within 10 minutes (logged and undoable); the Skips log has no way to take a
  correction back (each counts once; "Skip by itself again" resets only the count); the log export doesn't list a
  skip's sound or correction yet.
- Flaky CI tests seen on PR #34's review-fix commit, both outside M2-S4's code (green on the third attempt):
  `SessionCallbackTest.onlyOurScreensCanUndoASkip` (position not below 30 s right after Undo; passes locally) and
  `LibrarySortUiTest.aNewSortStartsAtTheTopOfTheGrid` (`UncaughtExceptionsBeforeTest`: an earlier test's
  `FeedRepository.subscribedUrls` collector, as Discover and list import use, ran after `BrowseTestEnv.close` closed
  the database). `main`'s CI has failed on another flaky UI test before (`ShareIntoAppUiTest`, an assertion).
- A replay under way isn't in Home's Continue list, has no progress bar, and its button says Play, not Resume, though it
  goes on from its place (PLAY-3, 2026-12-24).
- The next episode's start is read when the queue changes: marked played on its page after that, it can still start at
  its old position when it follows by itself (CodeRabbit, PR #46; the same before that PR). Undo of an outro skip then
  saves that old position too, so the next episode, still marked played, goes on from there later.
- A played mark made in the moment a pause's save is still being written, at a place playback had moved to: the save
  lands after it, so the episode goes on from there instead of starting over (CodeRabbit, PR #46). A fix needs the
  engine to know, when it takes a position, whether the episode was marked played then.
- `EpisodeMergeEquivalenceTest` "thousands of items sharing one title are matched quickly" failed once locally on its
  time limit, during a full `check` on a busy machine, and passed on the rerun (2026-12-21).
- Home triage (M2-S4): dismissals stay on this phone (gpodder has no such action; M2-S10 could add one); no way yet
  to see what was dismissed or to put one back in New episodes once its Undo bar is gone. Its show page still lists
  it, and it can be played from there, but it can't be returned to New episodes from that page. Auto-download still
  fetches a new episode the owner dismissed before it finished downloading.
- Ad skipping (M2-S5): "Skip ad" and its Undo only in the app (a notification, lock-screen or Android Auto button
  needs a custom command those controllers are allowed); categories per show; an owner-editable word list; undone
  breaks kept across restarts and left out of the seek bar's bands.
- From CodeRabbit's review of PR #35, not fixed there (outside its four findings):
  - An outro (or ad-to-the-end) Undo accepted while a Play of another episode is loading under the playlist lock
    still runs after it and loads the skipped episode over the owner's choice (true of outro Undo since M2-S3). Undo
    should check that the episode it was offered for is still the loaded one when it commits.
  - Unverified: a pre-roll skip made on a placeholder timeline, before Media3 knows whether the stream can seek, could
    be recorded and offered as "Skipped" while an unseekable stream plays it from 0:00. Defer the pre-roll check to the
    real timeline if a phone check shows it.
  - A finger pressed on the seek bar without moving holds no skip until it moves (Material 3's slider reports no
    press, only a drag or a tap on release).
- Skip intro and outro (M2-S3): Undo is offered only in the app; a notification, widget or Android Auto Undo button
  could come later (a custom session command those controllers would need to be allowed).
- Chapter images (M2-S1): not decoded; a chapter with an image shows the episode artwork. When added, through the
  image sandbox like all artwork. Also from M2-S1: chapters on the episode page (only the player shows them), and
  ID3 chapters whose end is `0xFFFFFFFF` (Media3 drops them).
- From the review pass (2026-12-01): run `tools/test_podbean_export.py` in CI; a natural episode end logs `Played`
  twice (at 98% and at the end), which would double-count if actions are ever synced; a permitted cold-start Play
  with an empty library starts the service with nothing to play; the clean-up of a kept-aside show can race a load
  of it; timestamps and links split by inline markup in show notes aren't detected; the forbidden-API check can't
  catch an `ExoPlayer.Builder` built without the gated media source factory.
- `dumpsys media_session` showed 98 controllers on our session after ~15 h (other apps' sessions: 11). M1-S13
  found no growth from our screens and now logs every controller by package; read the app log after a few days
  and fix whoever piles up.
- LESSONS rule not built in M1 (not in SPEC or M1): check the audio output route before resuming after a
  Bluetooth device reconnects.
- Import a list: matching runs while the screen is on (M1-S11). If that isn't enough, background work that
  resumes where it stopped.
- Android Auto (M1-S10, deferred by the owner): the S10 items below wait for it.
- Auto-download: mark which downloads in Library › Downloads were automatic (the list exists since M1-S14), and a
  per-show "keep the newest N" rule if 3/14-day clean-up isn't enough.
- A Compose layout test of Settings › Downloads and storage at 360 dp (S9b checked the show page's new row only;
  Settings reuses the existing switch and choice rows).
- List import: an optional per-line "Check" that previews a pasted feed address (owner-tapped fetch), and a way to
  type a new search term for one line instead of only choosing among its five matches.
- S10: Android Auto's Starred node can use `StarredRepository.starred()`.
- A pull-to-refresh gesture on Home, Library and the show page (today a refresh button).
- `feed://` / `pcast://` addresses typed in Discover are refused with "Only http and https addresses work";
  converting them to https could come with the OPML item below.
- Episode search within the library.
- S10: the browse tree (Continue, Queue); `SessionCallback.onGetLibraryRoot`/`onGetChildren` return an empty root
  until then. Check that a car's or Auto's next/previous buttons (mapped to skip) are what the owner wants there.
- Map player `IOException`s with `NetError.from` for a plain-language playback error in the log (S7 logs the
  Media3 error code name only).
- Rewind-after-pause uses the in-memory pause time, so it doesn't apply after process death; the playback
  record's `updatedAt` could stand in.
- S10: grant Android Auto (`com.google.android.projection.gearhead`) read access to each artwork URI it is given
  (`Context.grantUriPermission`); the provider already allows per-URI grants.
- Embedded artwork in audio files (ID3 `APIC`, MP4 `covr`) through the sandbox, if feed images turn out not to be
  enough; today those bytes are never decoded.
- An on-device check that the sandbox process really has no network and no file access (an instrumented test
  with a debug-only probe in the service), beyond what `isolatedProcess` promises.
- Store a reason code with refresh and download log rows and map it to `strings.xml` (needs a schema bump and
  migration; left out of S9); today the rows hold English text under a translated event or outcome.
- A "Play next" action on episode rows and the episode page (S9 has it on the Queue screen only).
- An instrumented test of `AudioProbe` on real podcast files (MP3 with ID3 art, M4A/AAC, Opus) on a device.
- NAT64 with a carrier-specific prefix (RFC 7050): on an IPv6-only network, a hostname resolving to a private
  IPv4 address behind such a prefix passes `AddressClassifier`, which knows only the well-known 64:ff9b::/96. The
  Android layer could feed it `LinkProperties.getNat64Prefix()` (API 30+).
- The feed pre-pass holds about seven times the feed's size in heap (bytes, decoded text, cleaned text, the
  parser's copy): a 20 MiB feed is ~150 MiB. Lower the cap or clean in place if a real feed gets near it.
- A live test that an https feed redirecting to http is followed and flagged needs a TLS test server
  (`okhttp-tls` isn't allowlisted); `RedirectChain.downgraded` is unit-tested on a hand-built chain instead.
- Redaction: some hosts put the token in the path (`/feed/<token>.xml`). The rule only asks to strip query,
  fragment and userinfo. Consider also shortening long path segments in logs.
- The `[::1]` and `[fc00::1]` tests prove refusal, not that a real IPv6 connection would have worked without the
  filter. MockWebServer listens on IPv4 only, since CI may not have IPv6.
- Enforce the allowlist mechanically: direct dependencies must come from catalog entries mapped to SPEC §2.
- Release builds: turn on R8 (minify and resource shrinking) with keep rules. (The signing config is done.)
- A Robolectric Compose test for the shell (four tabs, Settings icon, the theme switch recomposing). `:app`
  applies `podplayer.android.robolectric` since S6.
- Enforce the MPL notice in XML, TOML and YAML files (it's placed there now but not checked).
- An instrumented run of the feed corpus on a real device's parser (S5 compares Robolectric's copy of Android's
  parser with kxml2).
- `itunes:new-feed-url` (a feed that moved without a 301) is not in SPEC §4's field list and isn't parsed yet.
- RSS 1.0 (RDF) feeds, Atom `xml:base` relative URLs, and `feed://`/`pcast://` URLs in OPML and Discover
  (convert to https?) if a real subscription needs them.

## Known issues
<!-- Bugs found but not yet fixed, with how to reproduce. -->
- Deeply nested ID3 `CHAP`/`CTOC` frames (found in the #31 review, older than M2): Media3's ID3 decoder overflows the
  stack on them, and while playing, Media3's `Loader` hands any `Error` on and rethrows it on its thread (seen in the
  1.11.1 classes), which ends the app. A download of such a file is refused by the probe since #31, so it can't be
  played from disk, but a stream can. Reproduce: stream an MP3 starting with `TestId3.nested(200_000)` (`core/jobs`
  tests). Possible fix: an ID3 nesting check in the playback data path before the extractor, or a custom extractor
  wrapper for MP3/ADTS that refuses such tags.
- (Fixed in M1-S9b: the `LogExportTest` flake was `AppLog` losing a line to a folder-creation race.)
