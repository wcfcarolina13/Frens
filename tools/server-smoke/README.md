# Server smoke check

```bash
JAVA_HOME=<your JDK 21> ./gradlew serverSmoke
```

Builds the Frens jar, starts it on a headless Fabric server in a temporary folder with a fresh flat
world, and prints `SERVER SMOKE: PASS` or the first failure. It checks that:

1. the server starts with no error in the log, and operator permissions resolve as `leveled-mapped`;
2. `/bot spawn` puts a live bot in the world, the bot's connection returns its packet listener,
   a bot named like a known player does not take that player's UUID, and a bot gets the UUID the
   settings hold for it;
3. every direct child of `/bot` is listed in `src/serverSmoke/resources/smoke-commands.txt`, every
   listed command is registered there and parses, and the `RUN` lines run without throwing;
4. the bot despawns and the server stops by itself;
5. the server never asked Mojang to look up a name or profile.

The server listens on 127.0.0.1 on a free port and is stopped after 120 seconds. The log of the last
run is in `build/server-smoke/last/`. The task is not part of `./gradlew build`.

The server is cut off from Mojang's services (a local stand-in answers 404, https goes to it as a
proxy and no other host name resolves), so a run does not depend on the internet. One vanilla
error that this causes (`Failed to request yggdrasil public key`) is ignored. Any other logged error
fails the check.

## Bot IDs on an online-mode server

```bash
JAVA_HOME=<your JDK 21> ./gradlew serverSmokeOnline
```

A second server, in online mode, for changes to how a bot gets its UUID. It is a separate task
because it takes about as long as `serverSmoke` again. The stand-in has a made-up account for every
name and takes 1.5 seconds to answer. The run checks that:

1. a new bot never gets the account's UUID, nor that of a player in the name cache;
2. no spawn holds the server thread for a second, and nothing asks Mojang for a name or profile;
3. a bot gets the UUID in the settings, unless its saves in this world are stored under another one:
   then it keeps that one and its inventory, also when the settings have none and after it has died;
4. `/bot admin move_id` and its undo, which run at a server start. The world is started four times:
   the bot moves off its account's ID with its items and memory, the new ID holds over a restart, and
   the undo puts it back as it was.

The log of each start is in `build/server-smoke/last-online/`. Use made-up names with a full stop in them, which no
account can have.

**When you add or rename a `/bot` command**, add or change its line in `smoke-commands.txt`.

## Setup, once per machine

The server files are not in the repo. Put these in `~/.cache/frens-server-smoke`, or in the folder
named by `FRENS_SMOKE_BASE`:

- `fabric-server-launch.jar`: the Fabric server launcher for the Minecraft and loader versions in
  `gradle.properties`.
- one `fabric-api-*.jar` that runs on that Minecraft version. The `fabric_version` this repo compiles
  against does not: its game-rule mixins target classes that 1.21.11 no longer has. 0.141.6 works.
- `eula.txt`, after you have read and accepted the Minecraft EULA yourself. Do not commit it.
- optional, to save time: `libraries/`, `versions/` and `.fabric/` from a server that has already run.

## Why not `runServer` or Fabric game tests

Both run the mod from its development classes. The Fabric API version above stops them at startup, and
the compile-time stubs in `src/main/java/net/minecraft` are excluded only from the shipped jar.
