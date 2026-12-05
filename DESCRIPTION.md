Keep your singleplayer worlds backed up on your own NAS, ready when you move to another computer.

WorldVault copies the worlds you choose to an SMB share on your NAS or server, so they survive a dead PC or a Minecraft reinstall and can be opened on another computer. No cloud account is needed, and your normal Minecraft saves stay local.

## What it does

- Backs up enabled worlds automatically when you pause and after Save & Quit.
- Downloads a newer backup when you open a world if the local copy is unchanged.
- Asks before replacing anything if the copies differ: Keep both / Use cloud / Cancel.
- Tells you if a world is open on another computer, with Take over / Cancel.
- New worlds start with backups off.

## Requirements

- Minecraft Java Edition 1.20.1
- Fabric Loader 0.16.10 or newer
- Fabric API
- Java 17 or newer
- An SMB share on your own NAS or server
- Singleplayer only. This is a client mod.

## Setup

1. Open **Options → WorldVault → SMB Connection** and enter the server address, share name, username, and password. Add a subfolder or domain if your setup needs one. Select Test Connection & Connect.
2. Open **Manage Worlds** and set **Backup: ON/OFF** for the worlds you want.
3. To turn backups on while creating a world, enable **Cloud Save** on the Create New World screen.

## Before you install

This is an alpha build. Back up your `saves/` folder first.

- If Minecraft reports a save error, that world stops uploading, even after a restart, until you open it and quit cleanly once.
- Use the same Minecraft version and modpack on every computer, and the same Minecraft account.
- The mod only connects to the SMB share you set up. It has no telemetry.
- World files are uploaded to that share. Your computer's name is shown to your other computers so you can see which one has a world open.
- The SMB password is saved obscured, not encrypted, in your game folder. Anyone who can read that folder can recover it.
- Most testing so far is on macOS; Windows and real NAS use are still limited.

## Links

[![Requires Fabric API](https://cdn.jsdelivr.net/npm/@intergrav/devins-badges@3/assets/cozy/requires/fabric-api_vector.svg)](https://modrinth.com/mod/fabric-api)
[![GitHub source](https://cdn.jsdelivr.net/npm/@intergrav/devins-badges@3/assets/cozy/available/github_vector.svg)](https://github.com/johnnymayodev/WorldVault)

Source code: [github.com/johnnymayodev/WorldVault](https://github.com/johnnymayodev/WorldVault). Licensed under Apache-2.0.
