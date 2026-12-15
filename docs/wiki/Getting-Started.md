# Getting started

This page takes you from a fresh install to a fren working for you. No AI model is needed for any of it.

## 1. Install

### Before you start

- **Minecraft Java Edition 1.21.11** (not Bedrock)
- [Fabric Loader](https://fabricmc.net/) `0.17.3` or newer
- [Fabric API](https://modrinth.com/mod/fabric-api)
- **Java 21 or newer** (bundled with the official Minecraft Launcher and the Modrinth App)
- **No AI model or Ollama is needed** to install or play
- [Carpet](https://modrinth.com/mod/carpet) is optional (recommended alongside Frens, not required)

Pick **one** install method below.

### Option A: Modrinth App (easiest, Windows and Mac)

Recommended if you have not installed Minecraft mods before.

1. Download and install the [Modrinth App](https://modrinth.com/app) for Windows or Mac, then sign in with your Minecraft (Microsoft) account.
2. Search for **Frens** inside the app and click **Install** (pick Minecraft **1.21.11** and Fabric if asked). Modrinth App downloads Minecraft 1.21.11, Fabric Loader, and Fabric API (a required dependency) automatically.
3. Click **Play**.

### Option B: Official Minecraft Launcher on Windows

1. Launch Minecraft Java **1.21.11** once to the main menu, then close both the game and the Minecraft Launcher.
2. Download and run the [Fabric Installer](https://fabricmc.net/use/installer/) (**Windows `.exe`**, no separate Java install needed). Pick Minecraft Version **1.21.11** and the latest Loader (`0.17.3` or newer), keep **Create profile** checked, and click **Install**.
3. Download [Frens](https://modrinth.com/mod/mcfrens) and [Fabric API](https://modrinth.com/mod/fabric-api) from Modrinth, picking the **1.21.11** Fabric `.jar` files. Do **not** unzip or double-click them.
4. Press `Win + R`, type `%appdata%\.minecraft`, and press Enter. Open the `mods` folder (create a folder named `mods` if it is not there) and drop both `.jar` files inside.
5. Reopen the Minecraft Launcher, pick the `fabric-loader-1.21.11` profile next to Play, and click **Play**.

### Option C: Official Minecraft Launcher on Mac (macOS)

> **Tip:** Option A (Modrinth App) is much easier on Mac, because the official Fabric installer is a `.jar` file that needs Java installed separately on macOS.

1. Launch Minecraft Java **1.21.11** once to the main menu, then close both the game and the launcher.
2. If macOS says no Java runtime is installed when opening `.jar` files, install Java 21 (for example from [Adoptium](https://adoptium.net/)).
3. Download and run the [Fabric Universal Installer (`.jar`)](https://fabricmc.net/use/installer/). If macOS Gatekeeper blocks it, right-click the file and choose **Open**, or allow it in **System Settings -> Privacy & Security**. Pick Minecraft **1.21.11** and the latest Loader (`0.17.3` or newer), keep **Create profile** checked, and click **Install**.
4. Download [Frens](https://modrinth.com/mod/mcfrens) and [Fabric API](https://modrinth.com/mod/fabric-api) for **1.21.11** (`.jar` files, do not unzip them).
5. Open **Finder**, choose **Go -> Go to Folder...** (or press `Cmd + Shift + G`), paste `~/Library/Application Support/minecraft`, and press Return. Open the `mods` folder (create a folder named `mods` if it is missing) and drag both `.jar` files inside.
6. Reopen the Minecraft Launcher, select the `fabric-loader-1.21.11` profile, and click **Play**.

### Common snags

- **Java Edition only:** Frens does not work on Minecraft Bedrock (console, mobile, or Windows Bedrock).
- **Check the version and leave `.jar` files alone:** Make sure both `.jar` files are for Fabric **1.21.11**, and never unzip them.
- **Do not install alongside `AI-Player`:** Frens is a fork of the original `AI-Player` mod and conflicts with it. Remove `AI-Player` from your `mods` folder before playing.

## 2. Pick a world mode

The first time you open a world with Frens, a **Choose Frens World Mode** screen asks how you want to get companions:

- **Admin Mode (Manual Spawn / Commands)**: you create frens yourself, by name. It's the most stable choice, so pick this one if you're unsure.
- **Questing Mode (Village Recruitment)**: you recruit frens in a village and unlock more as the friendship grows. It's still in development and buggier than Admin. See the [Companion questing guide](https://github.com/wcfcarolina13/Frens/blob/main/COMPANION_QUESTING_GUIDE.md).

Only an operator or the host can choose. If you need the screen again later, run `/bot worldmode reset` ([World Mode Reset](Guide-Admin.md#world-mode-reset)).

![Choose Frens World Mode screen shown on first load: pick Admin Mode (recommended) to create frens by name or Questing Mode for village recruitment. No AI model or Ollama is required.](img/getting_started_world_mode.png)

## 3. Spawn a fren

In Admin Mode, the **Bot Roster** opens after you choose. Type a name and spawn. You can also use a command:

```
/bot spawn Jake admin
```

Each fren needs a unique name that follows Minecraft username rules. You can reopen the roster at any time from Bot Controls. Once you have saved frens, pressing `-` while none are out also opens it ([Bot Roster](Guide-Spawning.md#bot-roster-spawn-bots)).

![Bot Roster (Spawn Bots...): tick saved frens and click Spawn Selected to bring them back, or type a new name and click Create. The bottom link opens Bot Controls.](img/getting_started_bot_roster.png)

Frens are saved with the world. When you come back, they return with their inventory, unless you turned off [Auto Spawn on Load](Guide-Spawning.md#auto-spawn-on-load).

## 4. The keys worth learning first

| Key | What it does |
|---|---|
| `]` | Open the Guide: every feature, searchable |
| `` ` `` | Toggle follow for the fren you're looking at |
| `\` | Stop the fren you're looking at (hold it for the hotkey menu) |
| `-` | Send the fren where you're looking |
| `[` | Open the Spells tab |

You can rebind all of these in Minecraft's Controls screen. The full list is on the [cheatsheet](Guide-Shortcuts.md).

## 5. Give it a job

Right-click the fren (when not holding food) or run `/bot open Jake` to open its inventory and action screen. Most jobs are buttons in the Actions menu. The same jobs are also available as commands:

```
/bot follow Jake               follow you
/bot skill woodcut Jake        cut trees until sunset
/bot skill woodcut 10 Jake     cut 10 trees
/bot skill fish Jake           fish until sunset
/bot stop Jake                 stop whatever it is doing
```

Typed `/bot` commands work for operators and for the host of a singleplayer or LAN world. On a server, other players use the buttons instead.

Give the fren tools and food by putting them in its inventory, the same way you'd use a chest. With no axe, it punches a tree and crafts one.

At sunset, a fren that is idle (not following you) or on an until-sunset job heads home and sleeps. To have one return to a far-off job each morning, see [Work loops](Work-Loops.md).

## 6. Optional: let frens talk back

Frens speak scripted lines out of the box. If you want them to chat in their own words, the Guide's **AI setup** button walks you through installing [Ollama](https://ollama.com) and a model. It runs on the machine that hosts the world: your own computer in singleplayer, the server machine in multiplayer. Voices are a separate, optional add-on. See [Talking with frens (AI chat)](AI-Chat.md).

## Next

- [In-game Guide](Guide.md): every card from the Guide screen.
- [FAQ](FAQ.md): common questions and fixes.
