# WorldVault

Back up selected singleplayer worlds to your own SMB share, then pick them up from another device.

[![Fabric API](https://cdn.jsdelivr.net/npm/@intergrav/devins-badges@3/assets/cozy/requires/fabric-api_vector.svg)](https://modrinth.com/mod/fabric-api)
[![Modrinth](https://cdn.jsdelivr.net/npm/@intergrav/devins-badges@3/assets/cozy/available/modrinth_vector.svg)](https://modrinth.com/mod/worldvault-nas-sync)

## What it does

- Backs up enabled worlds on pause and after Save & Quit. Only the files that changed are uploaded.
- Checks the NAS before an enabled world opens and downloads a newer copy when your local world has not changed.
- Asks before replacing anything. Choose Keep both / Use cloud / Cancel.
- Shows when another device has a world open, with Take over / Cancel.
- Re-checks some of the backup on the NAS after each Save & Quit and repairs damaged files.
- Keeps gameplay on local files. The NAS stores backups and a checkout marker, not a live world.

Syncing and recovery details are in [docs/architecture.md](docs/architecture.md).

## Requirements

- Minecraft Java Edition 1.20.1
- Fabric Loader 0.16.10 or newer
- Fabric API for 1.20.1
- Java 17 or newer
- An SMB share on a NAS or server
- Singleplayer only. The mod runs on the client.

## Installation

1. Download the mod JAR:
   - [WorldVault 0.2.0 from GitHub](https://github.com/johnnymayodev/WorldVault/releases/download/v0.2.0/worldvault-fabric-1.20.1-0.2.0.jar) (latest)
   - [All versions on Modrinth](https://modrinth.com/mod/worldvault-nas-sync/versions)
2. Put the JAR in your Minecraft `mods/` folder. If you are updating, delete the old WorldVault JAR.
3. Launch the game with a Fabric 1.20.1 profile.

## Getting started

1. Open **Options → Cloud Saves → SMB Connection** and enter your share details. Test Connection & Connect checks that the share allows read, write, flush, rename, and delete.
2. Open **Manage Worlds** and set **Backup: ON/OFF** for each world. New worlds are off by default.
3. To start a new world with backups on, enable **Cloud Save** on the Create New World screen.

## Important notes

This is an alpha test build. Back up your `saves/` folder before you try it.

- **Update WorldVault on every device that shares a world.** 0.1.1 and older can't open backups made by newer versions. They show "Unsupported WorldVault archive format" and leave the backup alone. Your existing backups keep working, and the first backup after updating uploads the whole world once.
- The SMB password is stored obscured, not encrypted, in `worldvault/connection.secret`. Anyone who can read your game folder can recover it.
- If Minecraft reports a save error, that world stops uploading until you open it and quit cleanly once. The clean quit uploads normally.
- A completed backup is the cross-device recovery point. A vanilla autosave stays local.
- Use the same Minecraft version, save-data version, and modpack on every device.
- Worlds must belong to the same Minecraft account on each device.

## Building from source

```bash
./gradlew build
```

The mod JAR is in `fabric/build/libs/`. Development commands are in [AGENTS.md](AGENTS.md); design and test notes are in [docs/](docs/).

## License

Apache-2.0. See [LICENSE](LICENSE).
