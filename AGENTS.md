# WorldVault development

Use Java 17 and the pinned Gradle wrapper. `core` is independent of Minecraft and loaders; `smb` implements explicit SMB operations; `fabric` targets Minecraft 1.20.1 only. Keep network and archive operations on the transfer worker. Read `docs/architecture.md` before changing storage or lifecycle behavior.

## Commands

- Build and run unit tests: `./gradlew build`
- Verify distributable metadata and runtime libraries: `./gradlew :fabric:verifyReleaseJar`
- Core and SMB tests without configuring Minecraft: `./gradlew :core:test :smb:test -PcoreOnly`
- Run the development client: `./gradlew :fabric:runClient`
- Run the disposable native lifecycle test: `./gradlew :fabric:runSmokeClient`
- Test a different installed JDK: `./gradlew :core:test :smb:test -PcoreOnly -PtestJava=21`

The lifecycle test opens a game window, creates isolated fixtures in `fabric/run-smoke/`, and exits itself. It uses a local fixture store, not SMB. It must never be packaged into the release JAR. Unit tests need no NAS. Actual SMB tests require an explicitly authorized disposable share/subfolder; never use live worlds for fault injection.

Enabled singleplayer worlds sync before open, use advisory checkout markers with a two-minute heartbeat and ten-minute stale threshold, and upload on pause and Save & Quit. New worlds default to backups off. Downloads and Keep both must preserve replaced worlds and pending sessions; new-device downloads link the existing NAS UUID.

Only advertise loader/platform combinations listed as verified in `docs/validation.md`. Preserve pending sessions on every failure. A completed upload, not a vanilla autosave, is the cross-device recovery point. The SMB password is saved obscured (not encrypted) in `worldvault/connection.secret` so it is entered only when adding a connection; it must never enter `config/` or diagnostics. Each worker operation opens and closes its own SMB connection.
