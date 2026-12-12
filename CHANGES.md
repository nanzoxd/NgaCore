# 1.9.1: Join-wave performance

- **Fixed spots, instant air join**: `random-tp.spots.count` (default 100) safe spots are found once in the background, saved in `rtp-spots.yml` and kept loaded. A new player is spawned straight in the air above one of them while still joining (Paper `AsyncPlayerSpawnLocationEvent`), so there is no stop at spawn, no search and no wait; the glide starts right away. Spots are handed out round-robin and checked again before respawn/test use. Changing centre, world or radius finds new spots. Random respawns and the Test button use the same spots. The queue below is only the fallback while the spots are still being found.
- **Random TP queue**: players no longer search for their own spot. They wait in one queue; `search-threads` (default 3) shared background searches keep the spot pool filled (sized to the queue, max 64) and `max-per-tick` (default 3) players are sent per tick, so 60-70 joins at once are spread over about a second. `timeout-seconds` ends the wait for anyone who gets no spot.
- **Glint**: every frame of the sweep is built once when the config loads and shared by all players. One 2-tick task runs all glints (no task per player per frame, no MiniMessage parsing while playing).
- **Sounds and countdown titles** are read from the config once, not on every play.
- **Particle trail thins out** automatically with many gliders (more than 20: half the particles; more than 40: a quarter as often). Per-player work (action bar, particles) is spread over different ticks.

# 1.9.0: Random TP glide

Not compiled or tested on a server (no JDK or Paper API in the sandbox). Run `mvn -B clean package` and test on a staging server first.

## New
- **Glide for Random TP** (`random-tp.glide` in config.yml, `/smp` -> World -> Random TP -> Glide Settings). New players (and random respawns) are dropped `height` blocks above the random spot and glide down in the real elytra pose, no elytra needed. Double-tap sneak lands (Slow Falling or a normal fall), with a 3-2-1 title, a "Successfully Landed" title, particle trail, action bar hint and sounds. Ported from GlideLaunch; Grace stays SMPCore's own.
- **Switches and values in the menu**: glide on/off, start height (20-300), glide on first join, glide after respawn, double-sneak landing, landing mode, action bar, particle trail / type / amount, sounds, landing countdown, and a Test button.
- **Min radius** (`random-tp.min-radius`): players land between min and max radius (ring, uniform by area). 0 keeps the old behaviour.
- **Editable titles**: the "⚔ Relique S2 ⚔" title, the "Started !" title and the landed title each have text and gradient colours, editable in the menu (left click = text, right click = colours, middle click = default) or in config.yml (`random-tp.glide.intro.*`, `landing.landed-title.*`). Preview button, small-caps switch, first-join-only switch. Small caps no longer breaks MiniMessage tags such as `<bold>`.
- `/smp rtp [player]` and the Test buttons now run the glide and intro too.

## Optimised
- All glide settings are read once into an immutable record (`/smp reload` and every menu change rebuild it); titles are parsed once. The tick loop touches no config, allocates no Location/Vector per tick, and uses one shared task that only exists while someone is gliding (landing has its own 5-tick task).
- Particles: hard cap per emit (`particles.max-per-emit`), no entities.
- Random TP keeps a small pool of already-checked spots (`random-tp.respawn.pool`), each holding a plugin chunk ticket, so joining and respawning are instant and re-checking a spot never loads a chunk. The pool is dropped and refilled when the radius, centre or world change.
- Chunk loads have an 8 s timeout and errors are handled, so a failed load can't stall a search.
- Random respawn no longer searches on the main thread when the pool is empty (that was the known lag spike in 1.8.0); it falls back to the normal respawn and refills.
- Pool spots reject leaves, dripstone and bubble columns as ground.

## Safety
- Fall and wall damage is cancelled while gliding and for a few seconds before the launch and after landing, so a failed launch can never be fatal. If the glide can't start, the player is put back on the ground.
- Only survival and adventure players glide; creative and spectator players get a plain teleport. Any foreign teleport, world change, death, quit, game mode change, vehicle, water or touchdown ends the glide cleanly; our own Slow Falling is removed on landing and never touches one the player already had.

## Notes
- Movement is vanilla elytra physics driven by `setGliding(true)`; strict anti-cheat may flag it, exempt the first seconds after a random TP if needed.
- Not ported from GlideLaunch: AuthMe wait-for-login (SMPCore has no AuthMe hook; first-join RTP still runs on join) and the separate grace system.

# Review changes (1.8.0)

Not compiled against Paper or tested on a server (no Paper API or network in the review sandbox).
Run `mvn -B clean package` and test on a staging server before production.

## Bugs fixed
- /warps menu closed on every click for players without smpcore.admin (menu now needs smpcore.warp; delete stays admin-only; spawn button respects smpcore.spawn and the enabled switches).
- Item Ban "block-use" was skipped for right-clicks on air (Bukkit reports them as cancelled), so banned items could still be used. Crafter blocks could also produce banned items.
- Item Limit: armour was counted but never dropped (endless notices, limit bypass); dead players were processed; picking up with two matching rules could exceed the stricter one.
- /invsee and /endersee left open on a player who logs out duplicated items. Viewers are now closed on quit.
- Vanished players were visible for one tick after rejoining. Frozen players could still be moved by a pearl or chorus fruit thrown just before.
- Freeze quit-command and combat-logout penalties fired for players kicked by a restart/stop.
- Combat: quitting again within 10 ticks after a late rejoin erased the pending penalty.
- /pvp could be toggled during combat to become immune.
- AFK protection blocked void damage and /kill, and AFK players could fight while invulnerable.
- Void protection sent players back into an empty void column in a loop.
- Item cooldowns and the /string cooldown were reset by relogging.
- Muted players could still use /msg, /reply, /me and vanilla msg commands. /msg tab-complete and /reply revealed vanished staff.
- Grace: disabling it with the scoreboard off left Resistance IV active.
- Warp teleport countdown was cancelled by damage that was itself cancelled (safe zones).
- Enchant limiter sanitised the plugin's own menu icons.
- A broken config.yml was overwritten with defaults on startup and by /smp reload; now it is backed up / the reload is refused.
- Menus stayed open (with takeable items) when the plugin was disabled.
- Deleted punish escalation / tempban / announce presets were re-added on every start.
- Data files (bans, mutes, spectators, locations, combat rejoin, mod attempts) are written atomically; an unreadable file is copied aside instead of being overwritten.
- Race: PunishManager warns list was modified on the main thread while saved from the async chat thread.
- Chat caps filter divided by zero when min-length was 0.

## Performance / memory
- BlockPhysicsEvent (very hot) reads a cached flag instead of the config.
- Item ban only builds item signatures for materials that have an exact ban.
- Item limit and enchant limiter run at most one check per player per tick instead of one per click; enchant limiter skips item meta for non-books.
- Fixed unbounded growth: InstaRestock villager map, legacy chat format map, item limit notice map.

## Known, not changed
- xp-clumps may inflate merged orbs (needs ExperienceOrb#getCount to fix safely; verify on your Paper build).
- PlayerLoginEvent (maintenance mode) is deprecated on newer Paper.
- Random respawn can load chunks on the main thread when its pool is empty.
- /warps shows at most 28 warps (no paging).
