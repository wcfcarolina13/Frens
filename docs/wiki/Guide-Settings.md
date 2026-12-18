<!-- Generated from src/main/resources/assets/frens/guide/topics.json by ./gradlew wikiExport. Edit that file, not this page. -->

# Settings

[All Guide topics](Guide.md)

## Keep Bots Quiet

Turn down what bots say, in text or out loud.

- My Voices: Soul Chat voices mutes spoken AI replies on your game only. Their text still shows.
- My Voices: Scripted voice categories picks which ready-made voice lines you hear. On someone else's world it only changes what you hear. In your own world it is the world setting.
- Bot Controls (operators and the host): Scripted Text and Scripted Voice cover the ready-made lines, and Soul Chat and Soul Voice cover AI chat, for everyone on the world.
- Each toggle works alone, so you can keep text and turn off voice.

**Where:** Guide &gt; My Voices, Admin &gt; My Voices, Bot Controls

## Let a Friend Use Bots

Who can spawn and command frens on a shared world.

- A bot's owner, an operator or the host can command it.
- Guest bots (LAN/non-op) is off by default. Turn it on in Admin &gt; World Settings or with /bot config guest_bots on.
- With Guest bots on, guests can create or respawn survival frens of their own and use owner-scoped /bot commands on their own frens only. They can never command host or other players' frens, spawn in creative mode, or use admin controls.
- To let a friend command your own bots, make them an operator on the world.

**Command:** `/bot config guest_bots on`

**Where:** Admin &gt; World Settings

## Mob Attack Filter (Ignore Specific Mobs)

Pick which mob types a fren must never attack, separate from Attack Named Mobs.

- Separate from Attack Named Mobs: ignoring a mob type stops that fren from hitting that mob whether or not it has a name tag, and turning Attack Named Mobs ON never overrides the per-mob filter.
- Applies across normal combat, self-defense, animal defense, mutual aid, guard, patrol, follow, creeper backoff, and hunting.
- If an ignored mob hits the fren, the fren flees instead of retaliating.
- Saved per fren and per world (carries across Overworld, Nether, End, despawns, and restarts).
- Commands: /bot attack_filter ignore &lt;mob&gt; &lt;bot&gt;, /bot attack_filter allow &lt;mob&gt; &lt;bot&gt;, /bot attack_filter list &lt;bot&gt;, /bot attack_filter clear &lt;bot&gt;.

**Command:** `/bot attack_filter ignore <mob> <bot>`

**Where:** Actions &gt; Automation &gt; Mob Attack Filter...

## Follow Teleport

Wolf-style catch-up teleport during follow mode.

- When enabled, the bot teleports near you when it is 15 or more blocks away and can't see you, when it is stuck for about 1.5 seconds at least 7 blocks away, when you are out of sight 10 or more blocks above or below it, or when it is 20 or more blocks away and stuck for a second.
- This only affects follow mode. It does not enable teleport during skills, sweeps, or other behaviors.
- The bot finds a safe spot behind you, so it won't teleport into lava or off cliffs.
- Toggle in Bot Controls &gt; Behavior &gt; Follow Teleport.
- Admins can control which players see this toggle in Player Settings.

## Fast Travel &amp; Navigation Tiers

Companion fast travel speed depends on held artifacts.

- Full speed: the bot holds a bound lodestone compass, the bot or you hold an Eye of Ender or a Wizard's Tome, the bot or you are within 6 blocks of an Enchanting Table, or the bot and you both hold Ender Pearls.
- Slower: the bot holds a Map and Compass that show the destination (underground it also needs a torch or lantern), or a smoke signal marks the destination base.
- There is no walk or fast-travel setting. Without a gate the bot walks.
- Cross-dimension travel adds 30 seconds. Delays run from 7 seconds to 5 minutes.

**Command:** UI-only

**Where:** Give the bot a Map and Compass for basic travel. For full speed, give the bot a bound lodestone compass, or carry an Eye of Ender yourself (one in the bot's inventory works too). See Fast-Travel Gates for every gate.

## Preserve Expensive Gear

Keep your bots from wearing out your best tools.

- When enabled, your bots refuse to use enchanted items and gear made of gold, diamond, netherite, or turtle shell once durability drops below 11%.
- In combat, the threshold drops to 3%, so the bot will push a risky item harder when lives are on the line.
- When a tool is locked out, the bot tries to swap to a cheaper alternative from its inventory, walks to a registered chest for a replacement, or crafts a new one at a nearby crafting table.
- If nothing is available, the bot pauses and speaks up. Check its inventory and give it a refill.
- Note on Mending: items with the Mending enchantment are also preserved. If you want a Mending item used continuously for XP self-repair, disable this toggle.
- Toggle this under the bot's Admin tab → Behavior section. The setting is per player and applies to every bot you own. Default: OFF.
