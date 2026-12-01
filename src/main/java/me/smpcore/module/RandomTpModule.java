package me.smpcore.module;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import me.smpcore.SMPCore;
import me.smpcore.util.Msg;
import me.smpcore.util.Theme;
import org.bukkit.Bukkit;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.EventPriority;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;

/**
 * Random teleport for new players: the first time someone joins they are sent to a random safe spot
 * within random-tp.radius blocks of the centre (default: the spawn).
 */
public final class RandomTpModule implements Listener {
    private static final Set<Material> UNSAFE = EnumSet.of(Material.MAGMA_BLOCK, Material.CACTUS, Material.CAMPFIRE,
            Material.SOUL_CAMPFIRE, Material.FIRE, Material.SOUL_FIRE, Material.POWDER_SNOW, Material.SWEET_BERRY_BUSH,
            Material.WITHER_ROSE, Material.LAVA, Material.WATER, Material.COBWEB, Material.BEDROCK);

    private final SMPCore plugin;

    /** Spots found ahead of time (async), so a respawn never has to load far away chunks while the player waits. */
    private final Deque<Location> pool = new ArrayDeque<>();
    private boolean refilling;

    public RandomTpModule(SMPCore plugin) {
        this.plugin = plugin;
        Bukkit.getScheduler().runTaskLater(plugin, this::warmUp, 200L);
    }

    public boolean respawnEnabled() {
        return plugin.getConfig().getBoolean("random-tp.respawn.enabled", false);
    }

    private void warmUp() {
        if (!respawnEnabled()) return;
        World w = world();
        if (w.getEnvironment() == World.Environment.NORMAL) refill(w);
    }

    private Location randomPoint(World w) {
        int radius = Math.max(50, plugin.getConfig().getInt("random-tp.radius", 5000));
        double[] c = centre(w);
        ThreadLocalRandom r = ThreadLocalRandom.current();
        double angle = r.nextDouble() * Math.PI * 2;
        double dist = Math.sqrt(r.nextDouble()) * radius;
        return new Location(w, Math.floor(c[0] + Math.cos(angle) * dist), 0, Math.floor(c[1] + Math.sin(angle) * dist));
    }

    private void refill(World w) {
        int want = Math.max(1, plugin.getConfig().getInt("random-tp.respawn.pool", 4));
        if (refilling || pool.size() >= want) return;
        refilling = true;
        fill(w, 0, 60, want);
    }

    private void fill(World w, int n, int max, int want) {
        if (n >= max || pool.size() >= want || !plugin.isEnabled()) {
            refilling = false;
            return;
        }
        Location pt = randomPoint(w);
        int x = pt.getBlockX(), z = pt.getBlockZ();
        w.getChunkAtAsync(x >> 4, z >> 4).whenComplete((chunk, err) -> {
            try {
                Location spot = err == null ? safe(w, x, z) : null;
                if (spot != null) pool.addLast(spot);
            } catch (Throwable ignored) {
                // try the next one
            }
            fill(w, n + 1, max, want);
        });
    }

    /** A last-resort search that loads chunks right now; only used when the pool is empty. */
    private Location findNow(World w, int tries) {
        for (int i = 0; i < tries; i++) {
            Location pt = randomPoint(w);
            Location spot = safe(w, pt.getBlockX(), pt.getBlockZ());
            if (spot != null) return spot;
        }
        return null;
    }

    /** Random spawn after death: players without a bed respawn at a random safe spot. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onRespawn(PlayerRespawnEvent e) {
        if (!respawnEnabled()) return;
        Player p = e.getPlayer();
        if (p.hasPermission("smpcore.randomtp.bypass")) return;
        if (plugin.getConfig().getBoolean("random-tp.respawn.only-without-bed", true) && (e.isBedSpawn() || e.isAnchorSpawn())) return;
        World w = world();
        if (w.getEnvironment() != World.Environment.NORMAL) return;
        Location l = null;
        Location c;
        while (l == null && (c = pool.pollFirst()) != null) l = safe(w, c.getBlockX(), c.getBlockZ());   // re-check: blocks may have changed
        if (l == null) l = findNow(w, 8);
        refill(w);
        if (l == null) return;   // nothing safe found: normal respawn
        e.setRespawnLocation(l);
        if (plugin.getConfig().getBoolean("random-tp.respawn.message", true)) {
            Location at = l;
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (p.isOnline()) Msg.send(p, "You respawned at a random spot: " + Theme.yellow(at.getBlockX() + ", " + at.getBlockY() + ", " + at.getBlockZ()) + ".");
            }, 5L);
        }
    }

    public boolean enabled() {
        return plugin.getConfig().getBoolean("random-tp.enabled", false);
    }

    private World world() {
        String name = plugin.getConfig().getString("random-tp.world", "");
        World w = name == null || name.isBlank() ? null : Bukkit.getWorld(name);
        return w != null ? w : Bukkit.getWorlds().get(0);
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

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        if (!enabled() || p.hasPlayedBefore() || p.hasPermission("smpcore.randomtp.bypass")) return;
        Bukkit.getScheduler().runTask(plugin, () -> teleport(p, false));
    }

    /** Finds a safe random spot and teleports the player there. {@code tell} also reports failures. */
    public void teleport(Player p, boolean tell) {
        World w = world();
        if (w.getEnvironment() != World.Environment.NORMAL) {
            if (tell) Msg.send(p, Theme.red("Random TP only works in a normal (overworld) world."));
            return;
        }
        Msg.bar(p, Theme.c(Theme.DIM, "Finding a spot..."));
        attempt(p, w, 0, Math.max(1, plugin.getConfig().getInt("random-tp.tries", 30)), tell);
    }

    private void attempt(Player p, World w, int n, int max, boolean tell) {
        if (!p.isOnline()) return;
        if (n >= max) {
            if (tell) Msg.send(p, Theme.red("Couldn't find a safe spot."));
            return;
        }
        int radius = Math.max(50, plugin.getConfig().getInt("random-tp.radius", 5000));
        double[] c = centre(w);
        ThreadLocalRandom r = ThreadLocalRandom.current();
        double angle = r.nextDouble() * Math.PI * 2;
        // uniform over the whole disc
        double dist = Math.sqrt(r.nextDouble()) * radius;
        int x = (int) Math.floor(c[0] + Math.cos(angle) * dist);
        int z = (int) Math.floor(c[1] + Math.sin(angle) * dist);
        w.getChunkAtAsync(x >> 4, z >> 4).thenAccept(chunk -> {
            Location spot = safe(w, x, z);
            if (spot == null) {
                attempt(p, w, n + 1, max, tell);
                return;
            }
            p.teleportAsync(spot).thenAccept(ok -> {
                if (!ok) return;
                Msg.send(p, "Welcome! You were sent to " + Theme.yellow(spot.getBlockX() + ", " + spot.getBlockY() + ", " + spot.getBlockZ()) + ".");
                Msg.sound(p, "minecraft:entity.enderman.teleport", 0.8f, 1.1f);
            });
        });
    }

    private Location safe(World w, int x, int z) {
        int y = w.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
        Block ground = w.getBlockAt(x, y, z);
        if (!ground.getType().isSolid() || UNSAFE.contains(ground.getType())) return null;
        Block feet = w.getBlockAt(x, y + 1, z), head = w.getBlockAt(x, y + 2, z);
        if (!feet.isPassable() || !head.isPassable() || feet.isLiquid() || head.isLiquid()) return null;
        Location l = new Location(w, x + 0.5, y + 1, z + 0.5);
        return w.getWorldBorder().isInside(l) ? l : null;
    }
}
