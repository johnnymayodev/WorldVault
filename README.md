# WorldVault

A client-side Fabric mod that syncs selected Minecraft Java single-player worlds through an SMB share before play, on pause, and after Save & Quit.

The current implementation targets **Minecraft 1.20.1, Fabric Loader 0.16.10+, Fabric API for 1.20.1, and Java 17**. Install `worldvault-fabric-1.20.1-0.1.0.jar` from `fabric/build/libs/` into your profile's `mods/` directory. SMB libraries are bundled in the mod.

## Use

Open **Minecraft Options → WorldVault**. This page has two settings:

- **SMB Connection**: enter the host, share, username, password, and optional subfolder/domain. **Test Connection & Connect** checks write, flush, rename, read, and delete permissions. SMB signing is required; encryption can follow server policy or be required explicitly. Require encryption refuses a server that does not negotiate SMB 3 encryption.
- **Manage Worlds**: Local Worlds has a **Backup: ON/OFF** toggle for each world; new worlds default to off. Cloud Worlds lists compatible saves owned by your Minecraft account that are not linked on this device, with a **Download** button. Downloading creates an enabled local copy. Enabling while already playing takes effect on the next snapshot or completed Save & Quit; it does not immediately upload the open world.

Create, open, and play worlds through normal Minecraft Singleplayer. Before an enabled world opens, WorldVault checks the checkout and the cloud. A newer cloud revision downloads automatically when the local copy matches its last confirmed upload or download. Otherwise, **Keep both / Use cloud / Cancel** lets you choose: Keep both makes a separate local copy with backups off, then opens the cloud copy. Replaced local worlds are preserved in `worldvault/replaced/`; they are not automatically pruned. Older preferences without a fingerprint prompt conservatively when the cloud is ahead. Downloads and Keep both copies avoid directory names already recorded by WorldVault and Windows-reserved device names.

WorldVault records a device checkout on the NAS and refreshes it every two minutes while playing. Another device's checkout shows **Take over / Cancel**, including whether its heartbeat is stale (ten minutes); an unsent snapshot from this device is not retried until that check passes. If the NAS is unreachable, **Play anyway / Cancel** warns that you may be behind another device. A missing or older NAS history offers to play with a new cloud history, preserving old histories and pending snapshots. Use the same Minecraft version, save-data version, account, and originating modpack on both devices.

Snapshots upload in the background on pause and Save & Quit. A successful Save & Quit upload clears the checkout; failures preserve the snapshot and leave the marker to become stale. A detected vanilla save failure skips pause and Save & Quit uploads for the rest of that play session, so the checkout stays until a clean save. An upload conflict tells you to reopen the world to choose which copy to keep. A completed upload, not a vanilla autosave, is the cross-device recovery point.

Disabling backups stops future uploads and retains existing NAS revisions. A disabled world with a previous backup offers **Delete from NAS**, followed by confirmation. Deletion removes its recognized NAS archives and checkout files, leaving local saves and pending copies intact. Deleted local worlds with recorded backups appear in Cloud Worlds, where Download restores the existing mapping and Delete from NAS disables backups before deleting the remote history. Pending snapshots are preserved outside the retry queue after a restore. Cloud Worlds is inside Manage Worlds. Create New World has a default-off **Cloud Save** toggle below Allow Cheats; configure a connection in Options → WorldVault to enable it. Vanilla controls keep their size and order; the column shifts up slightly to fit the extra row. Creation avoids folder names with existing WorldVault records and starts a fresh cloud history when enabled.

## Local configuration and failed backups

Connection details are saved in `config/worldvault.properties`; per-world preferences, confirmed revision numbers, and clean-content fingerprints are in `config/worldvault-backups.properties`. Preferences are scoped to the endpoint and Minecraft account. The password is saved in `worldvault/connection.secret`, obscured but not encrypted (anyone who can read your game folder can recover it), so it survives restarts and mod updates. To change it, enter a new one and connect again; leaving the field blank keeps the saved one. **Forget** on the SMB Connection page removes the saved connection and password.

The device identity is stored in `worldvault/device.id`, outside config. Minecraft saves normally in `saves/`. Unfinished backup snapshots are preserved under `worldvault/sessions/`. A subsequent Save & Quit with backups enabled retries a complete pending upload before capturing new progress. If a save fails, that world makes no pause, Backup Now, or Save & Quit upload—even after restarting the game—until you open it and quit cleanly once; that clean quit uploads normally. The guard marker is stored in `worldvault/save-failures/` and does not change world files. A marker left by a deleted world can apply to a new world or download using the same folder name until its first clean session. After a connection failure, reconnect through WorldVault's SMB settings and save the world again. A conflicting or incomplete snapshot is retained rather than overwritten. Reopen a conflicting world to choose Keep both or Use cloud; resolved conflict snapshots remain under `worldvault/replaced/`. Earlier managed-world working copies and NAS data are not deleted by the UI change.

The NAS recovery point is the last confirmed upload. Preserve the local game directory when diagnosing a failed backup. Real NAS behavior is still pending user testing; this is a test build.

See [development commands](AGENTS.md), [storage design](docs/architecture.md), and [validation/checklist](docs/validation.md).

## License

Licensed under the Apache License 2.0; see LICENSE.
