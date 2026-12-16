package me.smpcore.module;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import me.smpcore.SMPCore;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.SoundCategory;
import org.bukkit.World;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.scheduler.BukkitTask;

/**
 * SOUL_RISE death animation: the victim's head floats up, spinning, inside a soul spiral and bursts at the top.
 * Cheap on purpose: one display entity per death, one shared task that only runs while needed, and a hard cap.
 */
final class SoulRise {
    static final String NAME = "SOUL_RISE";
    private static final int MAX_ACTIVE = 8;
    private static final int STEPS = 20;          // one step every 2 ticks = 2 seconds

    private static final class Anim {
        final ItemDisplay head;
        final Location base;
        int step;

        Anim(ItemDisplay head, Location base) {
            this.head = head;
            this.base = base;
        }
    }

    private final SMPCore plugin;
    private final List<Anim> active = new ArrayList<>();
    private BukkitTask task;

    SoulRise(SMPCore plugin) {
        this.plugin = plugin;
    }

    void play(Location at, Player who, double radius) {
        World w = at.getWorld();
        if (w == null || who == null || active.size() >= MAX_ACTIVE) return;
        if (at.getNearbyPlayers(radius).isEmpty()) return;   // nobody there to see it

        ItemStack skull = new ItemStack(Material.PLAYER_HEAD);
        if (skull.getItemMeta() instanceof SkullMeta meta) {
            meta.setPlayerProfile(who.getPlayerProfile());   // already loaded, no web lookup
            skull.setItemMeta(meta);
        }
        Location base = at.clone();
        base.setPitch(0);
        ItemDisplay head = w.spawn(base, ItemDisplay.class, d -> {
            d.setItemStack(skull);
            d.setPersistent(false);                          // never saved, so no leftovers after a crash
            d.setTeleportDuration(2);                        // the client smooths the movement
            d.setViewRange((float) (radius / 64.0));
        });
        active.add(new Anim(head, base));
        w.playSound(base, "particle.soul_escape", SoundCategory.PLAYERS, 2f, 0.8f);
        if (task == null) task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 2L, 2L);
    }

    private void tick() {
        for (Iterator<Anim> it = active.iterator(); it.hasNext(); ) {
            Anim a = it.next();
            if (!a.head.isValid()) {                         // chunk unloaded or removed
                it.remove();
                continue;
            }
            World w = a.base.getWorld();
            double y = ++a.step * 0.12;
            Location next = a.base.clone().add(0, y, 0);
            next.setYaw(a.step * 36f);
            a.head.teleport(next);

            double angle = a.step * 0.7;
            double x = Math.cos(angle) * 0.7;
            double z = Math.sin(angle) * 0.7;
            w.spawnParticle(Particle.SOUL_FIRE_FLAME, next.getX() + x, next.getY() - 0.3, next.getZ() + z, 1, 0, 0, 0, 0);
            w.spawnParticle(Particle.SOUL_FIRE_FLAME, next.getX() - x, next.getY() - 0.3, next.getZ() - z, 1, 0, 0, 0, 0);

            if (a.step >= STEPS) {
                w.spawnParticle(Particle.SOUL, next, 25, 0.2, 0.2, 0.2, 0.08);
                w.spawnParticle(Particle.END_ROD, next, 20, 0.1, 0.1, 0.1, 0.12);
                w.playSound(next, "block.amethyst_block.break", SoundCategory.PLAYERS, 2f, 0.7f);
                a.head.remove();
                it.remove();
            }
        }
        if (active.isEmpty()) stop();
    }

    private void stop() {
        if (task != null) task.cancel();
        task = null;
    }

    void shutdown() {
        for (Anim a : active) a.head.remove();
        active.clear();
        stop();
    }
}
