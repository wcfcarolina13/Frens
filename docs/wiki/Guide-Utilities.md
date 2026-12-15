<!-- Generated from src/main/resources/assets/frens/guide/topics.json by ./gradlew wikiExport. Edit that file, not this page. -->

# Utilities

[All Guide topics](Guide.md)

## Hunting

Hunts animals for food and leather, or zombies when well armed, then cooks the meat.

- Tick every type you want: the Hunt button hunts all of them, nearest first. The ticks only steer the Hunt button, not typed hunts, Auto Hunt or the hunt hobby.
- Count sets how many. Leave it empty to hunt until nightfall. A hunt with a count keeps going through the night.
- Zone sets the search range: 48, 80 or 120 blocks.
- Depop (on by default) only hunts a type with 3 or more around and stops once fewer than 3 are left.
- Animals on a lead are not protected. Keep farm animals in a base, or name them.
- Zombies need 8 hearts of health, some armour and a melee weapon.
- When a hunt ends normally with at least one kill, it cooks the meat in a nearby furnace or smoker, then goes home.
- Auto Hunt (Starving), under Actions, Automation, hunts on its own when the bot is hungry and low on food.

**Command:** `/bot skill hunt <bot>`

**Where:** Actions &gt; Utilities &gt; Hunting

## Storage

View and manage supply chests your companions have placed in the world.

- Open via Actions → Utilities → Storage.
- Each chest shows coordinates, status, and a snapshot of its contents.
- Go: fast-travel the bot to the chest location.
- Collect: bot fast-travels to chest, takes up to about 256 items, then stays, returns to you, or returns to a base named home (or where it started if there is none).
- Dismiss: removes the chest from the registry (does not break the block).
- Go and Collect use fast travel, so the bot needs a gate (see Fast-Travel Gates). A lodestone compass or an Eye of Ender gives full speed. A Map and Compass that show the chest is slower.
- Hover a chest row to see a tooltip of its last-known contents.
- Note: Only chests this bot placed appear here (during a job or for /bot store deposit), in its current dimension. Chests it places while fishing, building a shelter or smelting are not listed. Chests it only used, and Quick Store/Fetch chests, are not tracked.

**Command:** UI-only action (Actions → Utilities → Storage)

**Where:** Switch between bots with the dropdown in the header

![Storage screen (Actions &gt; Utilities &gt; Storage): use the header dropdown to switch frens, hover a bot-placed supply chest row for its full contents, and use Go, Collect or Dismiss on any listed chest.](img/storage_screen.png)

## Protected Zones

Mark areas where bots cannot break blocks.

- Admins can create protected zones using the Zone Wand.
- Get the wand: /bot zone wand or 'New Zone' in the Base Manager.
- Right-click a block to set Corner 1, right-click again for Corner 2.
- Cyan particles appear showing the zone boundary.
- Press [=] to confirm and name the zone.
- Stripmine, Collect Dirt, Ascent and Descent stop at every zone, your own included. In your own zones, or zones you are permitted in, the message offers Resume, which lets the job continue for 60 seconds. It isn't offered inside a base that isn't yours (the Spawn base included), inside a fortified wall or its margin, in a mapped village or in a bee nest area, even your own fort or village. Other players' bots won't break blocks in your zones.
- Any player can view zone boundaries via Base Manager &gt; Show.
- Admins can rename or delete zones in the Base Manager.
- Zones persist across server restarts.
- To re-do a selection, right-click again to restart from Corner 1.

**Command:** `/bot zone wand, /bot zone list, /bot zone protect <radius> [label]`

**Where:** Confirm zone: = (Equals key)

![Zone Wand selection: right-click Corner 1 and Corner 2 to preview the protected boundary in cyan particles, then press = to confirm and name the zone.](img/protected_zones_wand.png)

![Base Manager &gt; Protected Zones: click New Zone to get the Zone Wand, use Show or Hide to toggle cyan boundary particles, or Rename and Delete zones. Every saved base also appears here as an automatic zone.](img/protected_zones_manager.png)
