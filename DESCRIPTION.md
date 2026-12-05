Keep a backup of chosen singleplayer worlds on your own SMB share, and move them between computers without a cloud account.

WorldVault NAS Sync is a client-side Fabric mod for Minecraft Java 1.20.1. It suits players who already have a NAS or file server and want backups they control. Minecraft still plays from local files; enabled worlds are copied to the share you configure, and a checkout marker on the share shows which device has a world open.

## What it does

- Backs up enabled worlds when you pause and after Save & Quit.
- Checks the share before an enabled world opens. If the backup is newer and your local copy has not changed, the newer copy downloads automatically.
- If the local and backed-up copies differ, asks before replacing anything: Keep both / Use cloud / Cancel.
- Shows when another device has a world open, with Take over / Cancel.
- Leaves backups off by default. Turn them on per world in Manage Worlds.

## Requirements

- Minecraft Java Edition 1.20.1
- Fabric Loader 0.16.10 or newer
- Fabric API for 1.20.1
- Java 17 or newer
- An SMB share on a NAS or server that you control
- Singleplayer only. This is a client mod, not a server mod.

## Setup

1. Open **Options → WorldVault → SMB Connection** and enter the host, share, username, password, and optional subfolder or domain. Select Test Connection & Connect to check access.
2. Open **Manage Worlds** and set **Backup: ON/OFF** for each world. New worlds are off by default.
3. To enable backups while creating a world, turn on **Cloud Save** on the Create New World screen.
4. Play normally. Uploads run on pause and Save & Quit.

## Network and data

- WorldVault connects only to the SMB server you enter on the SMB Connection page. It has no telemetry, analytics, or other outbound connections.
- Enabled world files are uploaded to that share. The share also stores a checkout marker with a random device ID and your computer's hostname, so another device can show who has the world open.
- Connection settings are saved in `config/worldvault.properties`; per-world settings are in `config/worldvault-backups.properties`; the device ID is in `worldvault/device.id`.
- The SMB password is stored obscured, not encrypted, in `worldvault/connection.secret`. Anyone who can read your game folder can recover it.

## Before you install

- This is an alpha test build. Back up your `saves/` folder first.
- If Minecraft reports a save error, that world stops uploading, even after a restart, until you open it and quit cleanly once. The clean quit uploads normally.
- Use the same Minecraft version, save-data version, and modpack on every device.
- Worlds must belong to the same Minecraft account on each device.
- In-game testing on Windows and against a real NAS has not been verified yet. The mod has been tested in-game on macOS ARM64; core tests run in CI on Windows, macOS, and Linux.

## Links

[![Requires Fabric API](https://cdn.jsdelivr.net/npm/@intergrav/devins-badges@3/assets/cozy/requires/fabric-api_vector.svg)](https://modrinth.com/mod/fabric-api)
[![GitHub source](https://cdn.jsdelivr.net/npm/@intergrav/devins-badges@3/assets/cozy/available/github_vector.svg)](https://github.com/johnnymayodev/WorldVault)

Source code: [github.com/johnnymayodev/WorldVault](https://github.com/johnnymayodev/WorldVault). Licensed under Apache-2.0.
