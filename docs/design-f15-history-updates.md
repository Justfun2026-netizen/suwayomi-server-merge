# F15 Clear and pause for History and Updates

Status: **implemented. Server `8e52831` and WebUI `4a8b116` are green on Fork CI. Owner visual and runtime checks are open.** Owner-approved design, merged from the earlier
History-only design (2026-11-29) and the Updates request (2026-12-01). Rules in `AGENTS.md` apply.

## 1. Owner requirements
1. Clear like a web browser: pick a range (last hour, 24 hours, 7 days, 4 weeks, all time, custom). Entries in the range are
   truly gone from the list. For History, reading progress (read flag, page, bookmarks) is kept. For Updates, the chapters
   stay in the library; only their "new chapter" entry is gone.
2. A pause toggle (single Pause / Play icon, no banners) in the History tab and in the Updates tab. Each list pauses on its own.
3. While paused the list looks frozen. Turning pause off deletes the paused period (after a confirmation).
4. If Suwayomi quits or crashes while paused, the paused period is deleted on the next start and pause is off.
5. **Incognito rule: nothing may bring a cleared range back** (backup restore, sync, KOReader, chapter refresh).

## 2. How it works
- History list = `lastReadAt` of chapters. Updates list = `fetchedAt` of chapters. Clear sets only that column to 0 for chapters
  whose value is in `[from, to]` (clamped to `[1, now]`; the future is never touched).
- Every real clear records the range in `fork_time_clear_range` (kept forever, touching ranges merge). This is the no-restore
  memory. It also records ranges that held no entries, because an old backup elsewhere may.
- Pause stores `paused_since` per list in `fork_time_clear_pause`. While paused the server behaves like stock (timestamps stay
  correct). Resume clears `[paused_since, now]` and removes the pause row in ONE transaction; if the clear fails the pause stays.
- A dry run is the default everywhere. Only an explicit `dryRun: false` changes data.
- Startup: after migrations, if the feature is on, any paused list is cleared and unpaused. A pause start in the future (clock
  change) deletes nothing and ends the pause. A failure keeps the pause and never fails startup.
- Clear and auto-clear are journaled (`TIME_CLEAR`, `TIME_CLEAR_AUTO`: kind, range, count) and are NOT undoable.
- Frozen list while paused (WebUI): History shows `lastReadAt < pausedSince`; Updates shows `fetchedAt < pausedSince`.
  (Strict, so an entry in the very second of the pause is hidden and deleted.)

## 3. Findings (investigation)
Writers of `lastReadAt`/`fetchedAt`:
- Stock chapter progress update and chapter refresh write "now" (always after any cleared range, so never suppressed).
  A refresh that re-creates a chapter keeps the old `fetchedAt`; a cleared 0 stays 0.
- **Backup restore** (`BackupMangaHandler`, also used by sync) writes both from the backup: guarded, values in a cleared range become 0.
- **KOReader pull** (`MangaController`) writes a remote timestamp: guarded.
- `ForkProgressService` copies between merged siblings: not guarded on purpose. Every stored timestamp was already filtered
  at its source, so a copy cannot carry a cleared value.
Readers with a 0 value:
- `ForkProgressResolver` newest-wins: a cleared chapter has 0, so an older copy from another device could win a conflict.
  The guard stops cleared-range copies at restore/KOReader. Remaining risk is documented below.
- Library "last read" sort and "exclude not started" treat 0 as never read. Unread badge, continue reading, read flags: unchanged.
- Chapters with `fetchedAt = 0` sort to the end of "latest fetched" orderings; this is cosmetic.
GraphQL chapter filters support `lastReadAt` and `fetchedAt` comparisons, so the frozen lists are server-side filters.

## 4. Switch and API
- Setting `server.timeClearEnabled` (default false, proto 1092) and `Feature.TIME_CLEAR`. Off = stock: no SQL, no suppression.
  Turning the switch off later stops suppression too; cleared data stays cleared and the memory is kept for when it is turned on again.
- GraphQL: query `timeClearStatus(kind)`; mutations `clearTimeRange`, `pauseTimeClear`, `resumeTimeClear`. `kind` is HISTORY or UPDATES.
- Migration F0004 (tables above).

## 5. Known risks (state in final docs)
- Backups made before a clear still contain the entries, and so do other apps; restoring such a backup into this fork drops
  the cleared range (guard), but other apps are not affected.
- A "newest wins" conflict with an older copy that has no timestamp in a cleared range can still win over a cleared chapter.
- A routine restart while paused deletes the paused period. Intended.
- The guard needs the feature switch on.

## 6. Tests
`ForkTimeClearServiceTest` (range bounds, dry run default, only the column changes, future clamp, Updates counts library only,
journal not undoable, pause/resume, per-list pause, startup clear once, future-clock pause, off = no-op, every call gated,
guard drops ranges and merges them). `ForkSettingsTest` and `ForkMigrationTest` updated for the new switch and migration 4.
