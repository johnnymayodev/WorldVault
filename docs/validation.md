# Validation and test status

The current scope is ordinary local singleplayer worlds with opt-in cloud saves, controlled through Minecraft Options. Enabled worlds sync before opening; Manage Worlds includes Cloud Worlds downloads for another device. Other loaders and game versions remain deferred. Real NAS tests used one disposable folder and no live worlds. Versions 0.1.0 and 0.1.1 are published as alpha builds. Incremental backups are finished and tested locally but not released.

| Target | Status |
| --- | --- |
| Fabric 1.20.1, Java 17, macOS ARM64 | Build and native settings/cloud-sync smoke test passed |
| Shared core / SMB configuration, Java 17, macOS ARM64 | Unit tests passed |
| Shared core / SMB configuration, Linux on Java 17/21/25 and Windows on Java 17 | Unit tests run in CI; the native smoke test does not |
| One SMB 3.1.1 NAS over Wi-Fi, from macOS ARM64 | Native lifecycle test and the failure tests below passed; other NAS models are untested |
| Forge / Quilt / NeoForge / other game versions | Deferred |

## Automated validation

The build runs core and SMB unit suites and checks the packaged JAR for the correct game metadata, mixin refmap, required runtime dependencies, and exclusion of the test mod. Coverage includes read-only NAS status lookup (confirmed absent UUID folders versus access failures), equal/different/unknown fingerprints, missing/newer remote revisions, pending/recovery sessions, endpoint/account/UUID isolation, and archive safety and full world data, revisions, exclusive locks, lost/interrupted transfers, uncertain rename, persistent per-world toggles, disabled upload behavior, deletion guards, source preservation, restart recovery, deterministic content fingerprints, format-1 migration/format-2 atomic writes, persistent device identity, checkout write/take-over/staleness/deletion, sync decision cases, compatibility refusal, Keep both, and rollback on extraction, second-move, or preference-write failure. Later hardening coverage adds required SMB encryption enforcement, checkout-before-pending-retry on open, confirmed-leftover retirement and cleanup-failure survival, conflict-swap rollback, recorded and Windows-reserved destination naming, the bounded server-task wait, and per-world save-failure guards with persistent markers, early level writes, replacement aborts, cross-world isolation, and clean-session recovery. Incremental backup coverage adds manifest parsing limits and damage, unchanged 0.1.1 fingerprints, uploads that skip stored files, wrong stored sizes, uploads that resume after a failure, histories that mix full archives and manifests, cleanup that never removes files a kept or unreadable revision may need, waiting snapshots whose shared files are gone, downloads that reuse local files, region index trust and crash behavior, and stored-file checks that repair, set aside, yield to other work, and never fail a finished backup.

The native lifecycle smoke test opens real Minecraft with an isolated local fixture store. It verifies:

- No NAS Worlds entry in Singleplayer; a default-off Cloud Save toggle below Allow Cheats in world creation, inactive with a setup tooltip when no connection is configured. Layout assertions check vanilla control sizes, horizontal positions, order, and spacing, plus the 210-pixel Cloud Save row directly below Allow Cheats. The column shifts up slightly to fit the extra row (five GUI pixels at the default smoke window size).
- Cloud Save On creates a fresh enabled preference before play and publishes its first pause snapshot and checkout to the local fixture store. A leftover directory record from another endpoint/account forces a vanilla-style folder suffix and remains unchanged; recorded names are also avoided with the toggle off and no connection. A record added after name selection is skipped by the final pre-session name check.
- A **Cloud Saves...** grid row in Options after Credits & Attribution and before Done, with Done centered and fully visible at normal and 240-pixel scaled heights; a **Cloud Saves** icon beside the Select World search box that opens the same settings screen.
- Exactly two WorldVault settings pages, with normal back navigation and SMB test controls.
- Normal creation and play, default-off backups, and persistent per-world toggles.
- An enabled pause snapshot published while the world stays open.
- Backup Now layout in enabled rows, a fresh flushed manual backup while paused, duplicate rejection, and disabling after detected save errors, while saving is disabled, during active play, with a simulated LAN flag (without opening a LAN port), and while another snapshot is marked in progress.
- Management Sync replaces Backup Now for newer NAS history, downloads a clean world without launching or claiming a checkout, and offers the existing conflict screen for Both changed. Cancel preserves local fingerprints, preferences, pending records and remote history; explicit Use cloud returns a closed world to Up to date. Duplicate requests and open-world Sync are disabled.
- Closed-world Backup Now without a transfer screen; an injected local-fixture archive upload failure must preserve the staged session and local world, then retry before publishing fresh progress and refresh the inline status to Up to date. With two enabled rows, the other row must retain the identical cached status while the first backup is queued, active, failed, retried, completed, and toggled off.
- A checkout marker during play, a forced refresh through the heartbeat worker path, and marker removal after successful Save & Quit. The forced refresh avoids waiting two minutes in the smoke test.
- Save failures are injected by placing a non-empty directory at `level.dat_old` or `playerdata/<uuid>.dat_old`, which makes vanilla's replacement helper abort without throwing. The native fixtures cover an early level.dat failure before server start, a second world failing while the first world's clean quit upload is held, a player-data replacement failure during pause and quit, and a closed Backup Now refused while guarded. After the fault is removed, one clean open and quit clears the guard, and the following closed Backup Now succeeds.
- Enabled Save & Quit publication in the background, leaving the title screen in place, with extracted backup files matching the closed local world, including player data and region files.
- Publishing N+1 into the local fixture store as another device, opening through Singleplayer, and downloading automatically.
- Local edits plus a newer fixture revision showing the divergence prompt; Keep both preserves the edited copy with backups off and opens the cloud copy.
- Removing only the disposable local test world and switching to empty fixture preferences, then downloading from Manage Worlds → Cloud Worlds, verifying every world file through its fingerprint and an enabled mapping to the existing UUID.
- Disabling without deleting, no further uploads while off, confirmation cancellation, confirmed NAS deletion of the whole world folder including `objects/`, and preservation of the local save.
- Three pause backups that each send every new file content exactly once plus less than 100 KB, with a distant region reused from the region index on the later pauses.
- A full archive in 0.1.1's format between two incremental revisions, with the full and incremental copies both restored and compared.
- An injected failure while a changed file uploads, followed by a retry that finishes the backup.
- Two damaged stored files after Save & Quit: one repaired from the local world, one set aside with a toast.

Fixtures and native screenshots live in the ignored `fabric/run-smoke/` directory. The result is written to `smoke-result.txt`. The fixture store is a local filesystem implementation; the test does not contact SMB. Session download coverage now lives in SyncCoordinator tests; lower-level session tests still exercise staged upload/recovery and exclusive publication leases. Native screenshots include the divergence prompt, Cloud Worlds list, and enabled Manage Worlds rows with Backup Now and inline status.

Backup Now validation on December 2, 2026 used the project-local Java 17 JDK on macOS ARM64. `./gradlew build` passed with 71 core tests and five SMB tests; `./gradlew :fabric:verifyReleaseJar` passed; the extended `./gradlew :fabric:runSmokeClient` passed against local fixtures. Logs are saved in ignored `.tools/backup-now-build.log`, `.tools/backup-now-release.log`, and `.tools/backup-now-smoke.log`; the enabled Manage Worlds screenshot is copied to `.tools/backup-now-manage.png`. Earlier smoke failures came from fixture page selection recomputing row order during local-lock checks; the fixture now selects from the screen's cached rows. This does not establish actual NAS or other-platform behavior.

The scoped refresh correction also passed `./gradlew clean build :fabric:verifyReleaseJar` and the extended native smoke test on December 2, 2026. The smoke fixture checks that a second enabled row retains the identical cached result while the first world is queued, backed up, failed, retried, completed and toggled off. Logs are in `.tools/backup-now-fix-build.log` and `.tools/backup-now-fix-smoke.log`. The initial smoke run caught toggle cache loss; loading the updated rows inside the existing preference task preserves the copied cache, and the final rerun passed.

The management Sync follow-up passed `./gradlew clean build :fabric:verifyReleaseJar` (76 core tests and five SMB tests) and `./gradlew :fabric:runSmokeClient` on December 2, 2026 using the project-local Java 17 JDK on macOS ARM64. New core checks cover clean/dirty/unknown newer-NAS status, unchanged pre-open behavior, sync-only download without checkout writes, active foreign checkout blocking before pending recovery, unchanged own/stale markers, and shared conflict resolution. Native fixtures verify clean Sync without launch or checkout, duplicate and open-world disabling, dirty conflict Cancel preservation, explicit Use cloud, and preservation of another row’s cached status. Logs are in `.tools/sync-button-build.log` and `.tools/sync-button-smoke.log`; `.tools/sync-button-manage.png` shows the Sync row. These remain local fixture results, not actual NAS validation.

The review-hardening changes passed `./gradlew clean build :fabric:verifyReleaseJar` (91 core tests and nine SMB tests, no failures) and `./gradlew :fabric:runSmokeClient` (PASS, 1m56s) on December 4, 2026 with the project-local Java 17 JDK on macOS ARM64. The smoke log shows the injected player-data save failure at pause and at Save & Quit, with the revision and checkout preserved, followed by a successful clean save. Logs are in `.tools/hardening-step1-tests.log` through `.tools/hardening-step6-smoke.log` and `.tools/hardening-final-build.log` / `.tools/hardening-final-smoke.log`. Actual SMB encryption negotiation and NAS fault behavior are still unverified.

The codebase-review fixes passed the unit suites (137 core tests and 16 SMB tests, no failures), the build with `:fabric:verifyReleaseJar`, and `./gradlew :fabric:runSmokeClient` (PASS, 2m58s) on December 23, 2026 with the project-local Java 17 JDK on macOS ARM64. The native test now ends by closing the game window from inside a world while the transfer worker is occupied, then checks at JVM exit that the quit screen appeared and the final revision was published and confirmed. The run before it failed in phase 998: a Manage Worlds status check held a world's local storage lock while Select World was loading, so vanilla omitted that world from the list. Earlier logs show the same intermittent failure; the next entry covers its fix. Busy-world, failed-download, and unreadable-session decisions are covered by unit tests only, not by native screens.

The Select World lock fix passed `./gradlew build :fabric:runSmokeClient` (PASS, 3m1s, including `:fabric:verifyReleaseJar`) on December 23, 2026 with the project-local Java 17 JDK on macOS ARM64. The native test now lists worlds while a background lock is held, then repeatedly while another thread takes and releases that lock 300 times. With the vanilla hooks disabled, the held-lock check fails because the world is missing from the list; with them enabled it passes. The first full run exposed a fixture race in phase 1001, where an earlier status check overwrote a seeded status; the test now waits for that check.

The per-world save-failure attribution passed `./gradlew clean build :fabric:verifyReleaseJar` (107 core tests and nine SMB tests, no failures) and `./gradlew :fabric:runSmokeClient` (PASS, 2m29s) on December 4, 2026 with the project-local Java 17 JDK on macOS ARM64. The smoke log shows the early level.dat replacement guard, a held first-world quit that still uploaded after a second world failed, the player-data replacement guard at pause, the refused closed Backup Now, and the clean session that cleared the guard. Logs are `.tools/phase2c-stepA-tests.log`, `.tools/phase2c-stepBC-build.log`, `.tools/phase2c-stepD-smoke.log`, `.tools/phase2c-final-build.log`, and `.tools/phase2c-final-smoke.log`. Actual NAS behavior, Windows execution, and a real game restart remain unverified.

Incremental backups passed `./gradlew build :fabric:verifyReleaseJar` (321 core tests and 17 SMB tests, no failures) and `./gradlew :fabric:runSmokeClient` (PASS, 2m43s) on December 24, 2026 with the project-local Java 17 JDK on macOS ARM64. In the native test, three pause backups sent 6.6 to 8.5 MB of new file contents and about 1.6 KB of manifest each, and a closed-world backup of a 17.0 MB world sent 2.7 KB. One full run failed because the test expected Minecraft to finish writing distant chunks sooner than it did on a busy computer; the test now waits for them.

The released 0.1.1 code and the new code also took turns on one local NAS folder that day. The new version opened and continued a history that 0.1.1 started. 0.1.1 then reported "Unsupported WorldVault archive format", kept the local world, and could not overwrite the newer backup. After updating, that device was offered the usual choice, and Keep both kept both copies. Going back to 0.1.1 published a full archive as the next revision, which the new version read. 0.1.1's Delete from NAS failed on `objects/`, and deleting again with the new version finished it. This ran the core code directly, without Minecraft or SMB.

On December 25, 2026 the same code ran against a real NAS for the first time, in a disposable folder that was deleted afterwards. The NAS spoke SMB 3.1.1 and was reached over Wi-Fi from an M1 Pro. These passed:

- The native lifecycle test in a scratch copy whose fixture store used SMB, with a new connection for every operation.
- Reported file sizes, renames and uploads that never replace a file, exclusive locks between two connections, Require encryption, and a refused wrong password.
- A process killed during a first backup, and six connections cut at different points of later ones. The last good revision always restored, and each retry sent only the files that had not finished.
- Damaged stored files repaired or set aside, a stored file with the wrong size replaced, a missing history noticed, and Delete from NAS leaving nothing.
- Two simulated devices on one computer: in use, take over, busy, newer copy, and Keep both. 0.1.1 and the new code taking turns gave the same results as on the local folder.

That run found one bug, which 0.1.1 also has. A connection closed itself after 30 seconds without traffic and lost its lock, so a backup failed when reading the world took longer. In 0.1.1 this happened with a 1 GB world, which took 42 seconds to pack. The limit now only counts while the NAS owes an answer. Backups with 35 and 75 seconds of silence finish, and a NAS that vanishes during an upload is noticed after 32 seconds instead of 62. After the fix, `./gradlew build :fabric:verifyReleaseJar` passed (321 core tests and 24 SMB tests, no failures), and the native, failure, and mixed-version tests passed on the NAS again.

Not covered: a second physical computer, Windows, other NAS models, a sleeping computer, a full disk, and a read-only share.

A single Java 17 fingerprint measurement on a closed disposable generated smoke world (24 files, 17,132,503 bytes including its excluded lock) took **262.509 ms**. This is a small fixture measurement, not a large-world or NAS performance claim. The speed section below covers a larger world.

## Backup speed

Measured on December 24, 2026 on an M1 Pro with Java 17. The NAS was simulated by a local folder limited to 110 MB/s with 1 ms per request, so these are not results from a real NAS. The world was built from smoke-test terrain: 333 files, 686.5 MB, of which 17 files (17.5 MB) changed. Both versions used the same world, and the numbers are the mean of two runs that differed by less than 4%, except the last three rows for 0.1.1, which are one run.

| | 0.1.1 | Incremental |
| --- | --- | --- |
| Backup after changes, total | 81.0 s | 1.9 s |
| Time the game must stay paused | 26.9 s | 0.08 s |
| Uploaded, then read back to verify | 555 MB + 1,110 MB | 17.5 MB + 17.5 MB |
| First backup, total | 81.5 s | 26.0 s |
| Open a newer NAS copy | 12.5 s | 2.1 s |
| Keep both | 36.3 s | 2.9 s |
| Download to a new device | 9.4 s | 11.4 s |

- A download to a new device is slower because stored files are not compressed.
- The pause time uses the region index and leaves out connecting to the NAS. A pause that has to hash every file takes 0.86 s, and Save & Quit always does.
- The stored-file check after Save & Quit took 1.1 s and read about 62 MB.
- The test world repeats some terrain, and repeated files are stored once, so its first backup uploaded 511 MB. A real world of this size would upload more and take longer.

The same world on the real NAS over Wi-Fi, December 25, 2026. 0.1.1 ran once, and the new version ran twice where two times are given:

| | 0.1.1 | Incremental |
| --- | --- | --- |
| Backup after changes, total | 128.2 s | 3.9 s and 4.1 s |
| Time the game must stay paused, including connecting | not measured | 0.22 to 0.29 s |
| First backup, total | as above, it always sends everything | 65.6 s and 65.9 s |
| Open a newer NAS copy | 23.0 s | 3.2 s |
| Download to a new device | 21.9 s | 34.2 s |

One upload at a time reached 15 to 17 MB/s, and four at once about 50 MB/s, so a first backup is limited by sending one file at a time.

## Disposable NAS checklist

Use a new, empty test-only share/subfolder and the packaged JAR.

1. On device A, open **Options → Cloud Saves → SMB Connection**. Test wrong credentials, an unreachable host, read-only permissions, signing, and optional required encryption on the intended NAS.
2. Create a normal local world, change blocks/inventory, and Save & Quit. Verify no NAS backup while its toggle is off. Enable it in Manage Worlds, reopen, change progress, visit another dimension, and Save & Quit. Verify a small numbered `.wva` file and an `objects/` folder in its UUID directory.
3. On device B with the same account, Minecraft/save-data version, and modpack, connect to the disposable subfolder. Open **Manage Worlds → Cloud Worlds**, download A's world, and verify its files, inventory, dimensions, enabled preference, and shared UUID. Incompatible worlds must not be downloadable; damaged revisions must remain disabled.
4. Open the world on A, verify its checkout marker and two-minute heartbeat, then open it on B. Cancel the in-use prompt and verify no replacement. Test an explicit take-over; after stopping or disconnecting A, wait ten minutes and verify the stale indication and take-over. Validate actual marker flush/delete/rename semantics on this NAS.
5. Save & Quit on A, wait for the upload, and verify its checkout clears. Open B's clean copy and verify it automatically gets A's newest blocks/inventory. Repeat in the other direction.
6. Disconnect B from the NAS. Verify the offline warning, Cancel, and Play anyway. Make local progress while A makes and uploads different progress. Reconnect B and reopen: cancel the divergence prompt first, then Keep both. Verify the separate disabled local copy and downloaded cloud copy. Repeat with Use cloud and verify the old copy in `worldvault/replaced/`. An upload conflict must preserve its pending snapshot and direct the user to reopen.
7. Play an enabled world and pause. Verify a new revision and refreshed checkout without a screen; unpausing immediately must discard an unconfirmed snapshot instead of uploading. Save & Quit remains the final recovery point. Test large saves, datapacks, and representative modded data; record how long the pause check and the upload take.
8. On disposable copies only, remove or roll back the NAS history below the device's recorded revision. Confirm Cancel preserves everything and Play rotates to a new UUID/revision zero while preserving old NAS data and pending sessions. The next upload must start the new history.
9. Disable backup, save more local progress, and verify the NAS stays unchanged. Cancel deletion, then confirm it. Verify only the chosen UUID's recognized revisions, `objects/` folder, checkout marker, temporary files, and empty folder are removed; local saves and pending copies remain. Re-enable and verify a new history starts.
10. Interrupt uploads/downloads, fill the destination disk, restart after failure, and close the NAS connection. Verify originals and pending sessions survive; interrupted downloads must not replace a valid local world. Reconnect and retry. Hold an exclusive publication lease from another client and verify safe failure. Validate actual locking, flush, same-directory no-replacement rename, signing/encryption, and fault recovery on the target NAS.
11. Back up a large disposable world for the first time and record its time. Compare a few `objects/` files with their names using `shasum -a 256`, and the sizes the NAS lists with the real ones; a NAS that reports wrong sizes would upload files again every time. Then change a few blocks, pause, wait for the upload, and Save & Quit. Verify that each backup adds only the changed files, and record the time and bytes. Targets for about 17.5 MB of changes: 4 seconds or less in total, upload no more than the changed files plus 1 MB. Also note whether connecting to the NAS makes the pause check noticeably longer.
12. Start another first backup and disconnect the NAS halfway. Verify there is no numbered `.wva` file yet and that finished `objects/` files remain. Reconnect and back up again: only the remaining files may upload, and the backup must restore on device B.
13. Close Minecraft and change one byte of a file in `objects/` without changing its size. Open the world and Save & Quit until the check reaches that file. Verify it is repaired and that the next backup removes the `.damaged` copy. Repeat with a file that only the older revision still needs: one toast must appear, and the newest revision must still restore.
14. Put 0.1.1 on device B and share a world with an updated device A. After A backs up, B must report "Unsupported WorldVault archive format" when opening the world, list it as damaged in Cloud Worlds, and never replace A's backup. Update B and verify the usual choices: a clean copy downloads, and a changed one offers Keep both. Also start once from a history that 0.1.1 created, and verify that the updated device opens it and continues it.

One NAS has been tested, with the second device simulated on the same computer. Steps that need the settings screens, a second computer, or a physically disconnected, full, or read-only NAS still have to be done by hand. Additional loaders, game versions, and automatic replaced-copy cleanup remain outside this change.
