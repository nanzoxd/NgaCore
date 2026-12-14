package me.smpcore.module;

import io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent;
import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import me.smpcore.SMPCore;
import me.smpcore.util.DataFile;
import me.smpcore.util.Msg;
import me.smpcore.util.Theme;
import org.bukkit.Bukkit;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.scheduler.BukkitTask;

/**
 * Random teleport: new players are sent to a random safe spot between random-tp.min-radius and random-tp.radius blocks
 * from the centre (default: the spawn), and, when the glide is on, dropped from random-tp.glide.height blocks above it
 * (see {@link GlideModule}). The same engine handles random respawns after death.
 *
 * <p>Spots are found ahead of time, off the critical path: a small pool of already-checked spots is kept ready, each one
 * holding a plugin chunk ticket so it can be re-checked without loading anything. A join or respawn is then instant and
 * never loads chunks on the main thread.
 *
 * <p>Fixed spots: {@code random-tp.spots.count} (default 100) safe spots are found once, saved in rtp-spots.yml and
 * kept loaded with chunk tickets. A new player is spawned straight in the air above one of them while still joining
 * (no stop at spawn, no search, no waiting), then the glide starts. Everything below (the queue and the shared searches)
 * is only the fallback while the spots are still being found, e.g. right after the first start.
 *
 * <p>Join waves (60-70 players at once): nobody searches for their own spot. Players wait in one queue; a few shared
 * background searches ({@code random-tp.search-threads}) keep the pool filled, sized to the queue, and a 1-tick drain
 * task sends at most {@code random-tp.max-per-tick} players per tick, so the teleports, chunk tickets and glide starts
 * are spread over a second or two instead of landing in one tick.
 */
public final class RandomTpModule implements Listener {
    private static final Set<Material> UNSAFE = EnumSet.of(Material.MAGMA_BLOCK, Material.CACTUS, Material.CAMPFIRE,
            Material.SOUL_CAMPFIRE, Material.FIRE, Material.SOUL_FIRE, Material.POWDER_SNOW, Material.SWEET_BERRY_BUSH,
            Material.WITHER_ROSE, Material.LAVA, Material.WATER, Material.COBWEB, Material.BEDROCK,
            Material.POINTED_DRIPSTONE, Material.BUBBLE_COLUMN);

    private final SMPCore plugin;
    private final GlideModule glide;

    /** Spots found ahead of time (async). Each one has a chunk ticket until it is used or dropped. */
    private final Deque<Location> pool = new ArrayDeque<>();
    /** Searches running right now (each one looks for a single spot). */
    private int searching;
    /** Players waiting for a spot, oldest first. */
    private final Deque<Pending> waiting = new ArrayDeque<>();
    private BukkitTask drainTask;

    private record Pending(Player p, boolean tell, boolean first, boolean useGlide, long deadline) {}
    /** Bumped when the radius/centre/world change, so searches that are still running for the old ones are dropped. */
    private int generation;

    public RandomTpModule(SMPCore plugin, GlideModule glide) {
        this.plugin = plugin;
        this.glide = glide;
        this.spotFile = new File(plugin.getDataFolder(), "rtp-spots.yml");
        try {
            Bukkit.getPluginManager().registerEvents(new AirJoin(), plugin);
        } catch (Throwable t) {   // an older Paper without the async spawn location event: joins use the queue instead
            plugin.getLogger().warning("Spawning new players in the air needs Paper 1.21.9+; using the queue instead.");
        }
        Bukkit.getScheduler().runTask(plugin, this::initBank);
        Bukkit.getScheduler().runTaskLater(plugin, this::warmUp, 200L);
    }

    public GlideModule glide() {
        return glide;
    }

    public boolean enabled() {
        return plugin.getConfig().getBoolean("random-tp.enabled", false);
    }

    public boolean respawnEnabled() {
        return plugin.getConfig().getBoolean("random-tp.respawn.enabled", false);
    }

    /** Call after any random-tp.* setting changed (menus, /smp reload): the ready spots may no longer fit. */
    public void settingsChanged() {
        glide.refresh();
        generation++;
        searching = 0;
        releasePool();
        initBank();
        warmUp();
    }

    public void shutdown() {
        if (drainTask != null) {
            drainTask.cancel();
            drainTask = null;
        }
        waiting.clear();
        clearBank();
        releasePool();
        glide.shutdown();
    }

    // ───────────────────────── settings ─────────────────────────

    private World world() {
        String name = plugin.getConfig().getString("random-tp.world", "");
        World w = name == null || name.isBlank() ? null : Bukkit.getWorld(name);
        return w != null ? w : Bukkit.getWorlds().get(0);
    }

    private int maxRadius() {
        return Math.max(50, plugin.getConfig().getInt("random-tp.radius", 5000));
    }

    private int minRadius() {
        return Math.max(0, Math.min(plugin.getConfig().getInt("random-tp.min-radius", 0), maxRadius() - 50));
    }

    /** centre of the search: "spawn", "world" (the world spawn) or "x,z". */
    private double[] centre(World w) {
        String c = plugin.getConfig().getString("random-tp.center", "spawn");
        if (c != null && c.contains(",")) {
            try {
                String[] p = c.split(",");
                return new double[] {Double.parseDouble(p[0].trim()), Double.parseDouble(p[1].trim())};
            } catch (NumberFormatException ignored) {
                // fall through to the spawn
            }
        }
        Location l = "world".equalsIgnoreCase(c) ? w.getSpawnLocation() : plugin.spawn.spawn();
        if (l.getWorld() != w) l = w.getSpawnLocation();
        return new double[] {l.getX(), l.getZ()};
    }

    /** Uniform over the ring between min-radius and radius (min-radius 0 = the whole disc). */
    private int[] randomPoint(World w) {
        double max = maxRadius(), min = minRadius();
        double[] c = centre(w);
        ThreadLocalRandom r = ThreadLocalRandom.current();
        double angle = r.nextDouble() * Math.PI * 2;
        double dist = Math.sqrt(r.nextDouble() * (max * max - min * min) + min * min);
        return new int[] {(int) Math.floor(c[0] + Math.cos(angle) * dist), (int) Math.floor(c[1] + Math.sin(angle) * dist)};
    }

    // ───────────────────────── the pool of ready spots ─────────────────────────

    private void warmUp() {
        if (!plugin.isEnabled() || !(enabled() || respawnEnabled()) || spotsOn()) return;   // the fixed spots replace the pool
        World w = world();
        if (w.getEnvironment() == World.Environment.NORMAL) refill(w);
    }

    /** Spots we want ready: the configured pool, grown to the number of waiting players (capped). */
    private int wantPool() {
        int base = Math.max(1, Math.min(16, plugin.getConfig().getInt("random-tp.respawn.pool", 4)));
        return Math.min(64, Math.max(base, waiting.size()));
    }

    /** Starts shared background searches until the pool (plus what is being searched) covers the demand. */
    private void refill(World w) {
        if (!(enabled() || respawnEnabled())) return;
        int threads = Math.max(1, Math.min(8, plugin.getConfig().getInt("random-tp.search-threads", 3)));
        int tries = Math.max(1, plugin.getConfig().getInt("random-tp.tries", 30));
        int want = wantPool();
        while (searching < threads && pool.size() + searching < want) {
            searching++;
            fill(w, 0, tries, generation);
        }
    }

    /** One search: random points until a safe one is found (it joins the pool), or {@code max} points were tried. */
    private void fill(World w, int n, int max, int gen) {
        if (gen != generation) return;   // settings changed: searching was reset
        if (n >= max || !plugin.isEnabled()) {
            searching = Math.max(0, searching - 1);
            return;
        }
        int[] pt = randomPoint(w);
        int x = pt[0], z = pt[1];
        w.getChunkAtAsync(x >> 4, z >> 4).orTimeout(8, TimeUnit.SECONDS).whenComplete((chunk, err) -> sync(() -> {
            if (gen != generation) return;
            Location spot = null;
            try {
                spot = err == null && chunk != null ? safe(w, x, z) : null;
            } catch (Throwable ignored) {
                // try the next one
            }
            if (spot == null) {
                fill(w, n + 1, max, gen);
                return;
            }
            w.addPluginChunkTicket(x >> 4, z >> 4, plugin);
            pool.addLast(spot);
            searching = Math.max(0, searching - 1);
            refill(w);   // more demand? start the next search
        }));
    }

    /** Next ready spot, checked again (blocks may have changed). Its chunk ticket stays until {@link #release}. */
    private Location takePooled(World w) {
        Location c;
        while ((c = pool.pollFirst()) != null) {
            int x = c.getBlockX(), z = c.getBlockZ();
            Location l = c.getWorld() == w && w.isChunkLoaded(x >> 4, z >> 4) ? safe(w, x, z) : null;
            if (l != null) return l;
            release(c);
        }
        return null;
    }

    private void release(Location l) {
        if (l == null || l.getWorld() == null) return;
        if (bankChunks.contains(key(l.getBlockX() >> 4, l.getBlockZ() >> 4))) return;   // a fixed spot keeps its chunk
        l.getWorld().removePluginChunkTicket(l.getBlockX() >> 4, l.getBlockZ() >> 4, plugin);
    }

    private void releasePool() {
        Location l;
        while ((l = pool.pollFirst()) != null) release(l);
    }

    private void sync(Runnable r) {
        if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, r);
    }

    // ───────────────────────── fixed spots ─────────────────────────

    private final File spotFile;
    /** Ready spots in shuffled order; players take them round-robin, so 70 joins spread over the 100 spots. */
    private volatile Location[] bank = new Location[0];
    private final AtomicInteger cursor = new AtomicInteger();
    /** Main thread only: every spot found so far (the source of {@link #bank}). */
    private final List<Location> building = new ArrayList<>();
    private final Set<Long> bankChunks = ConcurrentHashMap.newKeySet();
    private volatile Map<Long, Location> byColumn = Map.of();
    private volatile boolean airJoinOn;
    private int bankSearching;
    private int bankGen;
    private String bankSig = "";

    private static long key(int a, int b) {
        return ((long) a << 32) ^ (b & 0xffffffffL);
    }

    private boolean spotsOn() {
        return plugin.getConfig().getBoolean("random-tp.spots.enabled", true);
    }

    private int spotCount() {
        return Math.max(5, Math.min(500, plugin.getConfig().getInt("random-tp.spots.count", 100)));
    }

    /** Thread-safe: the next fixed spot, or null while none is ready. */
    private Location pick() {
        Location[] b = bank;
        if (b.length == 0) return null;
        return b[Math.floorMod(cursor.getAndIncrement(), b.length)];
    }

    /** Main thread: a fixed spot checked again (blocks may have changed); an unsafe one is dropped and replaced. */
    private Location bankPick(World w) {
        for (int i = 0; i < 4; i++) {
            Location l = pick();
            if (l == null || l.getWorld() != w) return null;
            Location ok = w.isChunkLoaded(l.getBlockX() >> 4, l.getBlockZ() >> 4) ? safe(w, l.getBlockX(), l.getBlockZ()) : null;
            if (ok != null) return ok;
            dropSpot(w, l);
        }
        return null;
    }

    private void dropSpot(World w, Location l) {
        building.removeIf(b -> b.getBlockX() == l.getBlockX() && b.getBlockZ() == l.getBlockZ());
        int cx = l.getBlockX() >> 4, cz = l.getBlockZ() >> 4;
        boolean shared = building.stream().anyMatch(b -> (b.getBlockX() >> 4) == cx && (b.getBlockZ() >> 4) == cz);
        if (!shared) {
            bankChunks.remove(key(cx, cz));
            w.removePluginChunkTicket(cx, cz, plugin);
        }
        publish();
        fillBank(w);
    }

    private void refreshFlags() {
        World w = world();
        airJoinOn = enabled() && spotsOn() && glide.enabled() && glide.onJoin() && w.getEnvironment() == World.Environment.NORMAL;
    }

    private String signature(World w) {
        double[] c = centre(w);
        return w.getName() + "|" + (int) c[0] + "|" + (int) c[1] + "|" + minRadius() + "|" + maxRadius();
    }

    /** Loads the saved spots (or finds new ones). Safe to call again: the same area only tops up or trims the list. */
    private void initBank() {
        refreshFlags();
        if (!plugin.isEnabled() || !spotsOn() || !(enabled() || respawnEnabled())) return;
        World w = world();
        if (w.getEnvironment() != World.Environment.NORMAL) return;
        String sig = signature(w);
        if (sig.equals(bankSig)) {
            fillBank(w);
            return;
        }
        clearBank();
        bankSig = sig;
        int gen = ++bankGen;
        YamlConfiguration y = DataFile.load(spotFile, plugin.getLogger());
        List<int[]> saved = new ArrayList<>();
        if (sig.equals(y.getString("signature"))) {
            for (String line : y.getStringList("spots")) {
                try {
                    String[] a = line.split(",");
                    saved.add(new int[] {Integer.parseInt(a[0].trim()), Integer.parseInt(a[1].trim()), Integer.parseInt(a[2].trim())});
                } catch (RuntimeException ignored) {
                    // skip a broken line
                }
            }
        }
        loadNext(w, saved, 0, gen);
    }

    private void loadNext(World w, List<int[]> saved, int i, int gen) {
        if (gen != bankGen) return;
        if (i >= saved.size() || building.size() >= spotCount()) {
            publish();
            fillBank(w);
            return;
        }
        int[] s = saved.get(i);
        w.getChunkAtAsync(s[0] >> 4, s[2] >> 4).orTimeout(8, TimeUnit.SECONDS).whenComplete((chunk, err) -> sync(() -> {
            if (gen != bankGen) return;
            try {
                Location l = err == null && chunk != null ? safe(w, s[0], s[2]) : null;
                if (l != null) addBankSpot(w, l);
            } catch (Throwable ignored) {
                // that spot is not usable any more: a new one is found below
            }
            if (i % 5 == 0) publish();
            loadNext(w, saved, i + 1, gen);
        }));
    }

    private void addBankSpot(World w, Location l) {
        int cx = l.getBlockX() >> 4, cz = l.getBlockZ() >> 4;
        w.addPluginChunkTicket(cx, cz, plugin);
        bankChunks.add(key(cx, cz));
        building.add(l);
    }

    /** Finds the missing spots in the background (shared searches) and trims extra ones. */
    private void fillBank(World w) {
        if (!plugin.isEnabled() || !spotsOn()) return;
        int want = spotCount();
        boolean trimmed = false;
        while (building.size() > want) {
            Location l = building.remove(building.size() - 1);
            int cx = l.getBlockX() >> 4, cz = l.getBlockZ() >> 4;
            if (building.stream().noneMatch(b -> (b.getBlockX() >> 4) == cx && (b.getBlockZ() >> 4) == cz)) {
                bankChunks.remove(key(cx, cz));
                w.removePluginChunkTicket(cx, cz, plugin);
            }
            trimmed = true;
        }
        if (trimmed) {
            publish();
            saveBank();
        }
        int threads = Math.max(1, Math.min(8, plugin.getConfig().getInt("random-tp.search-threads", 3)));
        while (bankSearching < threads && building.size() + bankSearching < want) {
            bankSearching++;
            findSpot(w, 0, 80, bankGen);
        }
    }

    private void findSpot(World w, int n, int max, int gen) {
        if (gen != bankGen) return;
        if (n >= max || !plugin.isEnabled()) {
            bankSearching = Math.max(0, bankSearching - 1);
            plugin.getLogger().warning("Random TP: no safe spot found after " + max + " tries (" + building.size() + "/" + spotCount() + " ready).");
            return;
        }
        int[] pt = randomPoint(w);
        int x = pt[0], z = pt[1];
        w.getChunkAtAsync(x >> 4, z >> 4).orTimeout(8, TimeUnit.SECONDS).whenComplete((chunk, err) -> sync(() -> {
            if (gen != bankGen) return;
            Location spot = null;
            try {
                spot = err == null && chunk != null ? safe(w, x, z) : null;
            } catch (Throwable ignored) {
                // try the next point
            }
            if (spot == null) {
                findSpot(w, n + 1, max, gen);
                return;
            }
            addBankSpot(w, spot);
            bankSearching = Math.max(0, bankSearching - 1);
            publish();   // usable right away
            if (building.size() >= spotCount() || building.size() % 10 == 0) saveBank();
            fillBank(w);
        }));
    }

    /** Rebuilds the shuffled array and the column lookup the join code reads from other threads. */
    private void publish() {
        List<Location> copy = new ArrayList<>(building);
        Collections.shuffle(copy);
        Map<Long, Location> cols = new HashMap<>();
        for (Location l : copy) cols.put(key(l.getBlockX(), l.getBlockZ()), l);
        byColumn = cols;
        bank = copy.toArray(new Location[0]);
    }

    private void saveBank() {
        YamlConfiguration y = new YamlConfiguration();
        y.set("signature", bankSig);
        List<String> out = new ArrayList<>();
        for (Location l : building) out.add(l.getBlockX() + "," + l.getBlockY() + "," + l.getBlockZ());
        y.set("spots", out);
        try {
            DataFile.save(y, spotFile);
        } catch (IOException ex) {
            plugin.getLogger().warning("Could not save " + spotFile.getName() + ": " + ex.getMessage());
        }
    }

    private void clearBank() {
        World w = world();
        for (Location l : building) w.removePluginChunkTicket(l.getBlockX() >> 4, l.getBlockZ() >> 4, plugin);
        building.clear();
        bankChunks.clear();
        bankSearching = 0;
        bankSig = "";
        bankGen++;
        publish();
    }

    // ───────────────────────── respawn ─────────────────────────

    /** Random spawn after death: players without a bed respawn at a random safe spot (gliding down, if the glide is on). */
    @EventHandler(priority = EventPriority.HIGH)
    public void onRespawn(PlayerRespawnEvent e) {
        if (!respawnEnabled()) return;
        Player p = e.getPlayer();
        if (p.hasPermission("smpcore.randomtp.bypass")) return;
        if (plugin.getConfig().getBoolean("random-tp.respawn.only-without-bed", true) && (e.isBedSpawn() || e.isAnchorSpawn())) return;
        World w = world();
        if (w.getEnvironment() != World.Environment.NORMAL) return;
        Location found = bankPick(w);
        if (found == null) {
            found = takePooled(w);
            refill(w);
        }
        if (found == null) return;
        final Location ground = found;   // nothing ready: normal respawn rather than loading chunks on the main thread

        boolean gl = glide.canGlide(p) && glide.onRespawn();
        if (gl) {
            glide.protect(p, 12_000);   // a failed launch must never end in a fatal fall
            e.setRespawnLocation(glide.launchPoint(p, ground));
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (!p.isOnline() || p.isDead()) return;
                if (!glide.start(p, false)) p.teleportAsync(ground, PlayerTeleportEvent.TeleportCause.PLUGIN);
            }, 2L);
        } else {
            e.setRespawnLocation(ground);
        }
        final Location spotRef = ground;
        Bukkit.getScheduler().runTaskLater(plugin, () -> release(spotRef), 100L);
        if (plugin.getConfig().getBoolean("random-tp.respawn.message", true)) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (p.isOnline()) Msg.send(p, "You respawned at a random spot: " + Theme.yellow(spotRef.getBlockX() + ", " + spotRef.getBlockY() + ", " + spotRef.getBlockZ()) + ".");
            }, 5L);
        }
    }

    // ───────────────────────── first join / command ─────────────────────────

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        if (!enabled() || p.hasPlayedBefore()) return;
        Location col = byColumn.get(key(p.getLocation().getBlockX(), p.getLocation().getBlockZ()));
        if (col != null && p.getLocation().getY() > col.getY() + 5) {   // already spawned in the air above a fixed spot
            airJoin(p, col);
            return;
        }
        if (p.hasPermission("smpcore.randomtp.bypass")) return;
        Bukkit.getScheduler().runTask(plugin, () -> send(p, false, true, glide.onJoin()));
    }

    /** The player was spawned in the air above {@code spot} while joining: start the glide (or put them on the ground). */
    private void airJoin(Player p, Location spot) {
        boolean bypass = p.hasPermission("smpcore.randomtp.bypass");
        if (bypass || !glide.canGlide(p)) {
            p.teleportAsync(bypass ? plugin.spawn.spawn() : spot, PlayerTeleportEvent.TeleportCause.PLUGIN);
            return;
        }
        glide.protect(p, 12_000);   // a failed launch must never end in a fatal fall
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!p.isOnline() || p.isDead()) return;
            if (glide.start(p, true)) {
                Msg.send(p, "Welcome! You were launched above " + Theme.yellow(spot.getBlockX() + ", " + spot.getBlockY() + ", " + spot.getBlockZ()) + ".");
            } else {
                p.teleportAsync(spot, PlayerTeleportEvent.TeleportCause.PLUGIN);
            }
        });
    }

    /** Runs while a new player is still joining (async): picks a fixed spot and spawns them in the air above it. */
    private final class AirJoin implements Listener {
        @EventHandler
        public void onSpawnLocation(AsyncPlayerSpawnLocationEvent e) {
            if (!airJoinOn || !e.isNewPlayer()) return;
            Location spot = pick();
            if (spot == null) return;   // spots not ready yet: normal join, the queue takes over
            e.setSpawnLocation(glide.launchPoint(spot, ThreadLocalRandom.current().nextFloat() * 360f));
        }
    }

    /** Sends the player to a random spot now (the menu's Test button and /smp rtp). {@code tell} also reports failures. */
    public void teleport(Player p, boolean tell) {
        send(p, tell, true, true);
    }

    /**
     * @param tell  report failures to the player
     * @param first true for a first join or a test: the glide intro titles are shown
     * @param useGlide false = a plain teleport even when the glide is on (random-tp.glide.on-join: false)
     */
    private void send(Player p, boolean tell, boolean first, boolean useGlide) {
        World w = world();
        if (w.getEnvironment() != World.Environment.NORMAL) {
            if (tell) Msg.send(p, Theme.red("Random TP only works in a normal (overworld) world."));
            return;
        }
        Location fixed = bankPick(w);
        if (fixed != null) {   // a fixed spot is ready: no queue, no search
            arrive(p, fixed, tell, first, useGlide);
            return;
        }
        long timeout = Math.max(5, plugin.getConfig().getInt("random-tp.timeout-seconds", 20)) * 1000L;
        if (pool.isEmpty()) Msg.bar(p, Theme.c(Theme.DIM, "Finding a spot..."));
        waiting.addLast(new Pending(p, tell, first, useGlide, System.currentTimeMillis() + timeout));
        if (drainTask == null) drainTask = Bukkit.getScheduler().runTaskTimer(plugin, this::drain, 1L, 1L);
        refill(w);
    }

    /** Sends the waiting players, a few per tick, as soon as spots are ready. Runs only while somebody waits. */
    private void drain() {
        World w = world();
        int budget = Math.max(1, Math.min(20, plugin.getConfig().getInt("random-tp.max-per-tick", 3)));
        long now = System.currentTimeMillis();
        while (budget > 0 && !waiting.isEmpty()) {
            Pending pe = waiting.peekFirst();
            if (!pe.p().isOnline()) {
                waiting.pollFirst();
                continue;
            }
            if (now > pe.deadline()) {
                waiting.pollFirst();
                if (pe.tell()) Msg.send(pe.p(), Theme.red("Couldn't find a safe spot."));
                continue;
            }
            Location spot = takePooled(w);
            if (spot == null) break;   // the shared searches are still working on it
            waiting.pollFirst();
            arrive(pe.p(), spot, pe.tell(), pe.first(), pe.useGlide());
            budget--;
        }
        if (waiting.isEmpty()) {
            drainTask.cancel();
            drainTask = null;
        } else {
            refill(w);
        }
    }

    /** Teleports the player to {@code spot} (a safe ground spot), or high above it when the glide is on, then starts the glide. */
    private void arrive(Player p, Location spot, boolean tell, boolean first, boolean useGlide) {
        if (!p.isOnline() || p.isDead()) {
            release(spot);
            return;
        }
        boolean gl = useGlide && glide.canGlide(p);
        if (useGlide && !gl && tell) {
            String why = glide.whyNot(p);
            if (why != null) Msg.send(p, Theme.red(why));
        }
        Location dest = gl ? glide.launchPoint(p, spot) : spot;
        if (p.isInsideVehicle()) p.leaveVehicle();
        if (gl) glide.protect(p, 12_000);   // a failed launch must never end in a fatal fall
        p.teleportAsync(dest, PlayerTeleportEvent.TeleportCause.PLUGIN).whenComplete((ok, err) -> sync(() -> {
            release(spot);
            if (err != null || !Boolean.TRUE.equals(ok) || !p.isOnline()) return;
            String where = Theme.yellow(spot.getBlockX() + ", " + spot.getBlockY() + ", " + spot.getBlockZ());
            if (gl) {
                if (glide.start(p, first)) {
                    Msg.send(p, "Welcome! You were launched above " + where + ".");
                    return;
                }
                p.teleportAsync(spot, PlayerTeleportEvent.TeleportCause.PLUGIN);   // glide refused: put them on the ground
            }
            Msg.send(p, "Welcome! You were sent to " + where + ".");
            Msg.sound(p, "minecraft:entity.enderman.teleport", 0.8f, 1.1f);
        }));
    }

    /** A safe ground spot at x, z (the feet position), or null. The chunk must already be loaded. */
    private Location safe(World w, int x, int z) {
        int y = w.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
        if (y <= w.getMinHeight() + 1 || y >= w.getMaxHeight() - 4) return null;
        Block ground = w.getBlockAt(x, y, z);
        Material t = ground.getType();
        if (!t.isSolid() || UNSAFE.contains(t) || Tag.LEAVES.isTagged(t)) return null;
        Block feet = w.getBlockAt(x, y + 1, z), head = w.getBlockAt(x, y + 2, z);
        if (!feet.isPassable() || !head.isPassable() || feet.isLiquid() || head.isLiquid()) return null;
        Location l = new Location(w, x + 0.5, y + 1, z + 0.5);
        return w.getWorldBorder().isInside(l) ? l : null;
    }
}
