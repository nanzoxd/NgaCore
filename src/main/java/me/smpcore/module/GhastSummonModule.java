package me.smpcore.module;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import me.smpcore.SMPCore;
import me.smpcore.util.Msg;
import me.smpcore.util.Theme;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Directional;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitTask;

/**
 * Summoning a happy ghast with a Summon Harness (the Flash Harness cannot summon).
 * <p>
 * Right click a block with the harness: a dried ghast block is placed there and turns slowly while a hologram counts
 * down (default 2 minutes). Then the block turns into a normal happy ghast (without a harness). Only the owner can stop
 * it, by right clicking the block, and gets the summon back. Every harness can summon a limited number of ghasts
 * (default 3) and the player has a cooldown between two summons (default 20 minutes).
 */
public final class GhastSummonModule implements Listener {
    private static final String ROOT = "custom-items.summon-harness.";
    private static final BlockFace[] TURN = {BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST};
    private static final int BAR = 12;

    private record Key(UUID world, int x, int y, int z) {}

    private static final class Cast {
        UUID owner;
        String ownerName;
        Key key;
        long start;
        long end;
        long previousCooldown;
        int turn;
        UUID holo;
    }

    private final SMPCore plugin;
    private final CustomItemsModule items;
    private final Material dried;
    private final NamespacedKey cooldownKey;
    private final NamespacedKey ownerKey;
    private final Map<Key, Cast> casts = new HashMap<>();
    private final BukkitTask task;

    public GhastSummonModule(SMPCore plugin, CustomItemsModule items) {
        this.plugin = plugin;
        this.items = items;
        this.dried = Material.matchMaterial("DRIED_GHAST");
        this.cooldownKey = new NamespacedKey(plugin, "ghast_cooldown_until");
        this.ownerKey = new NamespacedKey(plugin, "ghast_owner");
        this.task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L);
    }

    /** Server stops or plugin reloads: nothing is left half done, the owners get their summons back. */
    public void shutdown() {
        task.cancel();
        for (Cast c : new ArrayList<>(casts.values())) cancel(c, true);
    }

    // ------------------------------------------------------------------ settings

    private boolean summonEnabled() {
        return plugin.getConfig().getBoolean(ROOT + "summon-enabled", false);
    }

    private int castSeconds() {
        return Math.max(5, plugin.getConfig().getInt(ROOT + "summon-seconds", 120));
    }

    private long cooldownMillis() {
        return Math.max(0, plugin.getConfig().getInt(ROOT + "summon-cooldown-seconds", 1200)) * 1000L;
    }

    private static Key keyOf(Block b) {
        return new Key(b.getWorld().getUID(), b.getX(), b.getY(), b.getZ());
    }

    // ------------------------------------------------------------------ start / stop

    @EventHandler(priority = EventPriority.HIGH)
    public void onInteract(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND || e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Block clicked = e.getClickedBlock();
        if (clicked == null) return;
        Player p = e.getPlayer();

        Cast running = casts.get(keyOf(clicked));
        if (running != null) {
            e.setCancelled(true);
            stop(p, running);
            return;
        }

        ItemStack item = e.getItem();
        if (!CustomItemsModule.SUMMON_HARNESS.equals(items.idOf(item)) || !items.enabled(CustomItemsModule.SUMMON_HARNESS) || !summonEnabled()) return;
        // opening a chest, door, button ... still works unless the player sneaks
        if (clicked.getType().isInteractable() && !p.isSneaking()) return;
        e.setCancelled(true);
        start(p, item, clicked, e.getBlockFace());
    }

    private void start(Player p, ItemStack item, Block clicked, BlockFace face) {
        if (dried == null) {
            Msg.bar(p, Theme.red("Summoning needs Minecraft 1.21.6 or newer."));
            return;
        }
        for (Cast c : casts.values()) {
            if (c.owner.equals(p.getUniqueId())) {
                Msg.bar(p, Theme.red("A ghast is already on its way for you."));
                return;
            }
        }
        int left = items.summonsLeft(item);
        if (left <= 0) {
            Msg.bar(p, Theme.red("This harness has no summons left."));
            return;
        }
        long now = System.currentTimeMillis();
        long until = p.getPersistentDataContainer().getOrDefault(cooldownKey, PersistentDataType.LONG, 0L);
        if (until > now) {
            Msg.bar(p, Theme.red("Ghast cooldown: " + CustomItemsModule.clock((until - now + 999) / 1000)));
            return;
        }
        Block target = clicked.getRelative(face);
        if (!target.getType().isAir() || !fits(target)) {
            Msg.bar(p, Theme.red("Not enough room. A ghast needs 4x4x4 free blocks."));
            return;
        }

        // the summon is used up now and given back if the owner stops it
        p.getInventory().setItemInMainHand(items.harnessWith(left - 1, items.summonsMax(item)));
        long cd = cooldownMillis();
        if (cd > 0) p.getPersistentDataContainer().set(cooldownKey, PersistentDataType.LONG, now + cd);

        target.setType(dried, false);
        Cast c = new Cast();
        c.owner = p.getUniqueId();
        c.ownerName = p.getName();
        c.key = keyOf(target);
        c.start = now;
        c.end = now + castSeconds() * 1000L;
        c.previousCooldown = until;
        casts.put(c.key, c);
        updateHolo(c, target.getWorld(), now);
        p.getWorld().playSound(target.getLocation(), Sound.BLOCK_BEACON_ACTIVATE, 0.8f, 1.5f);
        Msg.send(p, "A ghast is arriving in " + Theme.yellow(CustomItemsModule.clock(castSeconds()))
                + ". Right click the block to stop it.");
    }

    /** Room for the 4x4x4 ghast around the block (the block itself is free). */
    private boolean fits(Block target) {
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                for (int dy = 0; dy <= 3; dy++) {
                    if (dx == 0 && dy == 0 && dz == 0) continue;
                    Block b = target.getRelative(dx, dy, dz);
                    if (!b.isPassable() || b.isLiquid()) return false;
                }
            }
        }
        return true;
    }

    private void stop(Player p, Cast c) {
        if (!p.getUniqueId().equals(c.owner) && !p.hasPermission("smpcore.admin")) {
            Msg.bar(p, Theme.red("Only " + Theme.esc(c.ownerName) + " can stop this."));
            return;
        }
        boolean back = cancel(c, true);
        Msg.send(p, "Summoning stopped." + (back ? " Your summon was given back." : ""));
    }

    /** Removes the block and hologram. With refund, the owner gets the summon and the cooldown back (if online). */
    private boolean cancel(Cast c, boolean refund) {
        casts.remove(c.key);
        World w = Bukkit.getWorld(c.key.world());
        if (w != null) {
            Block b = w.getBlockAt(c.key.x(), c.key.y(), c.key.z());
            if (b.getType() == dried) b.setType(Material.AIR, false);   // no drop
        }
        removeHolo(c);
        Player owner = Bukkit.getPlayer(c.owner);
        if (!refund || owner == null) return false;
        if (c.previousCooldown > System.currentTimeMillis()) {
            owner.getPersistentDataContainer().set(cooldownKey, PersistentDataType.LONG, c.previousCooldown);
        } else {
            owner.getPersistentDataContainer().remove(cooldownKey);
        }
        return refundSummon(owner);
    }

    private boolean refundSummon(Player p) {
        PlayerInventory inv = p.getInventory();
        ItemStack[] slots = inv.getStorageContents();
        for (int i = 0; i < slots.length; i++) {
            if (!CustomItemsModule.SUMMON_HARNESS.equals(items.idOf(slots[i]))) continue;
            int max = items.summonsMax(slots[i]);
            int left = items.summonsLeft(slots[i]);
            if (left < max) {
                slots[i] = items.harnessWith(left + 1, max);
                inv.setStorageContents(slots);
                return true;
            }
        }
        ItemStack off = inv.getItemInOffHand();
        if (CustomItemsModule.SUMMON_HARNESS.equals(items.idOf(off)) && items.summonsLeft(off) < items.summonsMax(off)) {
            inv.setItemInOffHand(items.harnessWith(items.summonsLeft(off) + 1, items.summonsMax(off)));
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ the countdown

    private void tick() {
        if (casts.isEmpty()) return;
        long now = System.currentTimeMillis();
        for (Cast c : new ArrayList<>(casts.values())) {
            World w = Bukkit.getWorld(c.key.world());
            if (w == null || !w.isChunkLoaded(c.key.x() >> 4, c.key.z() >> 4)) continue;   // waits until it loads again
            Block b = w.getBlockAt(c.key.x(), c.key.y(), c.key.z());
            if (b.getType() != dried) {
                // pushed away or destroyed by something else
                cancel(c, true);
                Player o = Bukkit.getPlayer(c.owner);
                if (o != null) Msg.send(o, Theme.red("The ghast block was destroyed. Your summon was given back."));
                continue;
            }
            if (now >= c.end) {
                complete(c, b);
                continue;
            }
            if (b.getBlockData() instanceof Directional d) {
                c.turn = (c.turn + 1) % TURN.length;
                d.setFacing(TURN[c.turn]);
                b.setBlockData(d, false);
            }
            updateHolo(c, w, now);
        }
    }

    private void complete(Cast c, Block b) {
        casts.remove(c.key);
        removeHolo(c);
        World w = b.getWorld();
        b.setType(Material.AIR, false);
        org.bukkit.Location loc = b.getLocation().add(0.5, 0, 0.5);
        try {
            LivingEntity ghast = (LivingEntity) w.spawnEntity(loc, EntityType.HAPPY_GHAST);
            ghast.setPersistent(true);
            ghast.setRemoveWhenFarAway(false);
            ghast.getPersistentDataContainer().set(ownerKey, PersistentDataType.STRING, c.owner.toString());
        } catch (RuntimeException ex) {
            Player o = Bukkit.getPlayer(c.owner);
            if (o != null) {
                refundSummon(o);
                Msg.send(o, Theme.red("The ghast could not be summoned. Your summon was given back."));
            }
            return;
        }
        w.spawnParticle(Particle.END_ROD, loc.clone().add(0, 2, 0), 60, 1.5, 1.5, 1.5, 0.02);
        w.playSound(loc, Sound.BLOCK_BEACON_POWER_SELECT, 1.0f, 1.3f);
        Player o = Bukkit.getPlayer(c.owner);
        if (o != null) Msg.send(o, Theme.green("Your ghast has arrived.") + " Put your harness on it.");
    }

    // ------------------------------------------------------------------ hologram

    private Component holoText(Cast c, long now) {
        long total = Math.max(1, c.end - c.start);
        long remain = Math.max(0, c.end - now);
        int filled = (int) Math.max(0, Math.min(BAR, Math.round(BAR * (1.0 - remain / (double) total))));
        String time = CustomItemsModule.clock((remain + 999) / 1000);
        String mm = "<#FF6B81><bold>" + CustomItemsModule.sc("Ghast arriving") + "</bold><newline>"
                + "<#FFA6C9>" + "●".repeat(filled) + "<#4b5563>" + "●".repeat(BAR - filled)
                + " <#9FD3FF>" + time + "<newline>"
                + "<#FFA6C9>" + CustomItemsModule.sc("Right click the block to stop") + "<newline>"
                + "<#9FD3FF>" + CustomItemsModule.sc("Owner") + " <#F2F4F8>" + Theme.esc(c.ownerName);
        return Theme.parse(mm);
    }

    private void updateHolo(Cast c, World w, long now) {
        Component text = holoText(c, now);
        Entity e = c.holo == null ? null : Bukkit.getEntity(c.holo);
        if (e instanceof TextDisplay td) {
            td.text(text);
            return;
        }
        org.bukkit.Location loc = new org.bukkit.Location(w, c.key.x() + 0.5, c.key.y() + 1.7, c.key.z() + 0.5);
        TextDisplay td = w.spawn(loc, TextDisplay.class, d -> {
            d.setBillboard(Display.Billboard.CENTER);
            d.setPersistent(false);
            d.setDefaultBackground(false);
            d.setBackgroundColor(Color.fromARGB(120, 16, 0, 16));
            d.setShadowed(true);
            d.text(text);
        });
        c.holo = td.getUniqueId();
    }

    private void removeHolo(Cast c) {
        if (c.holo == null) return;
        Entity e = Bukkit.getEntity(c.holo);
        if (e != null) e.remove();
        c.holo = null;
    }

    // ------------------------------------------------------------------ protection of the block

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        Cast c = casts.get(keyOf(e.getBlock()));
        if (c == null) return;
        e.setCancelled(true);
        stop(e.getPlayer(), c);
    }

    @EventHandler(ignoreCancelled = true)
    public void onExplode(EntityExplodeEvent e) {
        if (!casts.isEmpty()) e.blockList().removeIf(b -> casts.containsKey(keyOf(b)));
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) {
        if (!casts.isEmpty()) e.blockList().removeIf(b -> casts.containsKey(keyOf(b)));
    }
}
