<!-- Generated from src/main/resources/assets/frens/guide/topics.json by ./gradlew wikiExport. Edit that file, not this page. -->

# Admin

[All Guide topics](Guide.md)

## World Mode Reset

Admin command to re-trigger the world mode selection (Questing vs Admin) welcome screen.

*Operators and the host only.*

*Shown only while Questing world mode is on.*

- Useful when a recreated world inherits the old mode-selection state (save-path collision) and the welcome screen doesn't reappear.
- Run /bot worldmode reset. You'll get a chat confirmation.
- Then press the open-roster hotkey (or rejoin) and the mode selection screen will open again.
- Requires bot command permission (admin).

**Command:** `/bot worldmode reset`

![Choose Frens World Mode screen shown on first load: pick Admin Mode (recommended) to create frens by name or Questing Mode for village recruitment. No AI model or Ollama is required.](img/getting_started_world_mode.png)

## Fren With a Player's ID

Gives a fren that shares an ID with a real player's account an ID of its own.

*Operators and the host only.*

- On online-mode servers, frens made before 1.1.317 could get the ID of the real Minecraft account with their name. If that player joins, the two clash.
- /bot admin move_id &lt;fren&gt; only explains. /bot admin move_id &lt;fren&gt; confirm saves the fren, sends it away and changes its ID the next time the world starts. Its items, health, XP and memories move with it.
- The player keeps the files Minecraft saved for that ID. If the real player never joined, their file can hold the fren's items. The command names the file so you can delete it.
- It is refused while the fren is dead, busy or travelling, and when another world here has a fren with the same name.
- Pets the fren tamed still belong to the old ID.
- /bot admin move_id_undo &lt;fren&gt; confirm puts the fren's inventory and memories back to how they were at the move, at the next restart. Items and memories gained since then leave the game.
- /bot admin move_id_cancel &lt;fren&gt; calls off a change that is still waiting. Every changed file is backed up in the world folder, under frens/id-migration-backup.
- Only operators, the host and the server console can use these.

**Command:** `/bot admin move_id <bot>`

## Learning Mode (Admin)

Operator-only demonstration capture used to record player examples for later bot-control tuning.

- Admin entries like Learning Status / Start / Stop control a recording session, not normal companion progression.
- Captured traces can include movement, camera, interactions, and local context for analysis.
- Use this for testing and tuning. See the Roadmap topic for the larger ML / LLM direction.

**Command:** `/bot learn status | arm | start | stop | list | report`

**Where:** No keybind by default
