package me.smpcore.module;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import me.smpcore.SMPCore;
import me.smpcore.util.Msg;
import me.smpcore.util.Theme;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Creeper;
import org.bukkit.entity.EnderCrystal;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.Evoker;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.ExperienceOrb;
import org.bukkit.entity.Fireball;
import org.bukkit.entity.Player;
import org.bukkit.entity.Ravager;
import org.bukkit.entity.Villager;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Event;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.LeavesDecayEvent;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerEditBookEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.inventory.meta.SkullMeta;

/** More switches ported from the SMPUtils feature list. Config keys live under "tweaks." */
public final class MoreTweaksModule implements Listener {
    private final SMPCore plugin;

    public MoreTweaksModule(SMPCore plugin) {
        this.plugin = plugin;
        Bukkit.getScheduler().runTaskTimer(plugin, this::tickVoid, 20L, 10L);
        Bukkit.getScheduler().runTaskTimer(plugin, this::cleanOwnWater, 600L, 600L);
    }

    private boolean on(String key) {
        return plugin.getConfig().getBoolean("tweaks." + key);
    }

    private static boolean bypass(Player p) {
        return p.hasPermission("smpcore.bypass.tweaks");
    }

    private void tickVoid() {
        if (!on("void-protection")) return;
        for (Player p : Bukkit.getOnlinePlayers()) {
            World w = p.getWorld();
            Location l = p.getLocation();
            if (l.getY() >= w.getMinHeight() - 16) continue;
            Location to = w.getSpawnLocation();
            if (w.getEnvironment() == World.Environment.NORMAL) {
                var top = w.getHighestBlockAt(l);
                // an empty column would drop the player straight back into the void
                if (!top.getType().isAir()) to = top.getLocation().add(0.5, 1, 0.5);
            }
            p.setFallDistance(0f);
            p.teleport(to);
        }
    }

    // ---------------------------------------------------------------- combat rules

    @EventHandler(ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (on("ban-crystal-pvp") && e.getEntity() instanceof Player && e.getDamager() instanceof EnderCrystal) {
            e.setCancelled(true);
        } else if (on("ban-villager-killing") && e.getEntity() instanceof Villager && e.getDamager() instanceof Player p
                && !bypass(p)) {
            e.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onBed(PlayerInteractEvent e) {
        if (!on("ban-bed-bombing") || e.getAction() != Action.RIGHT_CLICK_BLOCK || e.getClickedBlock() == null) return;
        if (e.getClickedBlock().getType().name().endsWith("_BED")
                && e.getClickedBlock().getWorld().getEnvironment() != World.Environment.NORMAL) {
            e.setCancelled(true);
            Msg.bar(e.getPlayer(), "Bed bombing is " + Theme.red("banned") + ".");
        }
    }

    /** Ender Pearl Ban: the pearl can't be thrown, but players may still carry it. The item is never touched. */
    @EventHandler(priority = org.bukkit.event.EventPriority.HIGH)
    public void onPearlUse(PlayerInteractEvent e) {
        if (!on("ban-pearl")) return;
        Action a = e.getAction();
        if (a != Action.RIGHT_CLICK_AIR && a != Action.RIGHT_CLICK_BLOCK) return;
        ItemStack it = e.getItem();
        if (it == null || it.getType() != Material.ENDER_PEARL || bypass(e.getPlayer())) return;
        // only deny the item; opening chests, doors etc. still works
        e.setUseItemInHand(Event.Result.DENY);
        Msg.bar(e.getPlayer(), pearlMsg());
    }

    /** Backup for pearls launched some other way (dispensers aside): refuse the launch. */
    @EventHandler(ignoreCancelled = true)
    public void onLaunch(ProjectileLaunchEvent e) {
        if (on("ban-pearl") && e.getEntity() instanceof EnderPearl pearl && pearl.getShooter() instanceof Player p
                && !bypass(p)) {
            e.setCancelled(true);
            Msg.bar(p, pearlMsg());
        }
    }

    private static String pearlMsg() {
        return "Ender pearls are " + Theme.red("banned") + ". " + Theme.c(Theme.DIM, "You can still keep them.");
    }

    // ---------------------------------------------------------------- anti drain

    private void drainMsg(Player p) {
        String m = plugin.getConfig().getString("tweaks.drain-message", "Draining is not allowed in this server.");
        Msg.bar(p, Theme.red(m));
    }

    // Water a player placed with a bucket: only that player may take it back for tweaks.drain-owner-seconds, then anyone can.
    private record WaterKey(UUID world, int x, int y, int z) {
        static WaterKey of(org.bukkit.block.Block b) {
            return new WaterKey(b.getWorld().getUID(), b.getX(), b.getY(), b.getZ());
        }
    }

    private record OwnWater(UUID owner, long placedAt) {}

    private final Map<WaterKey, OwnWater> ownWater = new HashMap<>();

    private long ownMillis() {
        return Math.max(0, plugin.getConfig().getLong("tweaks.drain-owner-seconds", 60)) * 1000L;
    }

    /** Forget spots where the water is gone. Expired entries stay (anyone may drain them) until the water is taken. */
    private void cleanOwnWater() {
        ownWater.entrySet().removeIf(en -> {
            WaterKey k = en.getKey();
            World w = Bukkit.getWorld(k.world());
            if (w == null) return true;
            // Expired protection: natural-water rules apply from now on, so the entry is no longer needed.
            if (!plugin.getConfig().getBoolean("tweaks.protect-natural-water", false)
                    && System.currentTimeMillis() - en.getValue().placedAt() > ownMillis()) return true;
            if (!w.isChunkLoaded(k.x() >> 4, k.z() >> 4)) return false;
            return w.getBlockAt(k.x(), k.y(), k.z()).getType() != Material.WATER;
        });
    }

    private static boolean isWaterBucket(Material b) {
        return b == Material.WATER_BUCKET || b == Material.COD_BUCKET || b == Material.SALMON_BUCKET
                || b == Material.PUFFERFISH_BUCKET || b == Material.TROPICAL_FISH_BUCKET
                || b == Material.AXOLOTL_BUCKET || b == Material.TADPOLE_BUCKET;
    }

    /** Another player can't put water into a block that still holds someone else's protected water. */
    @EventHandler(priority = org.bukkit.event.EventPriority.HIGH, ignoreCancelled = true)
    public void onPlaceOnOthersWater(PlayerBucketEmptyEvent e) {
        if (!on("ban-draining") || bypass(e.getPlayer()) || ownMillis() <= 0) return;
        if (!isWaterBucket(e.getBucket())) return;
        org.bukkit.block.Block blk = e.getBlock();
        if (blk.getType() != Material.WATER) return;
        OwnWater w = ownWater.get(WaterKey.of(blk));
        if (w == null || w.owner().equals(e.getPlayer().getUniqueId())) return;
        if (System.currentTimeMillis() - w.placedAt() > ownMillis()) return;
        e.setCancelled(true);
        drainMsg(e.getPlayer());
    }

    /** Remember who placed a water source (all water and mob buckets). */
    @EventHandler(priority = org.bukkit.event.EventPriority.MONITOR, ignoreCancelled = true)
    public void onWaterPlaced(PlayerBucketEmptyEvent e) {
        if (ownMillis() <= 0) return;
        if (!isWaterBucket(e.getBucket())) return;
        org.bukkit.block.Block blk = e.getBlock();
        // Bucket used on water that is already a source: nothing new is placed, so nobody gains ownership of it.
        if (blk.getType() == Material.WATER && blk.getBlockData() instanceof org.bukkit.block.data.Levelled lv && lv.getLevel() == 0) return;
        if (blk.getBlockData() instanceof org.bukkit.block.data.Waterlogged wl && wl.isWaterlogged()) return;
        WaterKey key = WaterKey.of(blk);
        OwnWater cur = ownWater.get(key);
        // Never take over water another player still owns.
        if (cur != null && !cur.owner().equals(e.getPlayer().getUniqueId())
                && System.currentTimeMillis() - cur.placedAt() <= ownMillis()) return;
        ownWater.put(key, new OwnWater(e.getPlayer().getUniqueId(), System.currentTimeMillis()));
    }

    /**
     * Placed water is protected for drain-owner-seconds: only the player who placed it can take it back.
     * After that anyone can remove it. Natural water is free to take unless tweaks.protect-natural-water is true. Lava is vanilla.
     */
    private boolean mayDrain(Player p, org.bukkit.block.Block b) {
        long keep = ownMillis();
        WaterKey k = WaterKey.of(b);
        OwnWater w = keep > 0 ? ownWater.get(k) : null;
        if (w == null) {
            // Not placed by a player: natural water only protected if protect-natural-water is on.
            return !plugin.getConfig().getBoolean("tweaks.protect-natural-water", false);
        }
        if (System.currentTimeMillis() - w.placedAt() > keep) return true;
        return w.owner().equals(p.getUniqueId());
    }

    /** Switch 1 (tweaks.ban-draining): player-placed water can only be taken by the placer for 60 s, anyone after that. Natural water and lava are vanilla by default. */
    @EventHandler(priority = org.bukkit.event.EventPriority.HIGH, ignoreCancelled = true)
    public void onBucket(PlayerBucketFillEvent e) {
        if (bypass(e.getPlayer())) return;
        Material type = e.getBlock().getType();
        if (type == Material.LAVA || type == Material.LAVA_CAULDRON) {
            // Lava is vanilla unless tweaks.ban-lava-draining is on.
            if (!on("ban-lava-draining")) return;
            e.setCancelled(true);
            drainMsg(e.getPlayer());
            return;
        }
        if (!on("ban-draining")) return;
        if (mayDrain(e.getPlayer(), e.getBlock())) {
            ownWater.remove(WaterKey.of(e.getBlock()));
            return;
        }
        e.setCancelled(true);
        drainMsg(e.getPlayer());
    }

    /** True when the block holds water that a normal block placement would wipe out. */
    private static boolean holdsWater(org.bukkit.block.BlockState s) {
        Material t = s.getType();
        if (t == Material.WATER || t == Material.BUBBLE_COLUMN || t == Material.SEAGRASS
                || t == Material.TALL_SEAGRASS || t == Material.KELP || t == Material.KELP_PLANT) return true;
        return s.getBlockData() instanceof org.bukkit.block.data.Waterlogged w && w.isWaterlogged();
    }

    /**
     * Switch 2 (tweaks.ban-block-draining): placing a block (cobweb, stone, ...) into water removes the water,
     * which is draining too. Waterloggable blocks (slabs, stairs, fences...) keep the water, so they stay allowed.
     */
    @EventHandler(priority = org.bukkit.event.EventPriority.HIGH, ignoreCancelled = true)
    public void onDrainPlace(BlockPlaceEvent e) {
        if (!on("ban-block-draining") || bypass(e.getPlayer())) return;
        if (!holdsWater(e.getBlockReplacedState())) return;
        if (mayDrain(e.getPlayer(), e.getBlock())) return;
        if (e.getBlockPlaced().getBlockData() instanceof org.bukkit.block.data.Waterlogged w && w.isWaterlogged()) return;
        e.setCancelled(true);
        drainMsg(e.getPlayer());
    }

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (on("ban-spawner-mining") && e.getBlock().getType() == Material.SPAWNER && !bypass(e.getPlayer())) {
            e.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onExplode(EntityExplodeEvent e) {
        if (on("ban-explosives")) {
            e.setCancelled(true);
        } else if (on("no-mob-griefing") && (e.getEntity() instanceof Creeper || e.getEntity() instanceof Fireball)) {
            e.blockList().clear();
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) {
        if (on("ban-explosives")) e.setCancelled(true);
    }

    // ---------------------------------------------------------------- spawns and drops

    @EventHandler(ignoreCancelled = true)
    public void onSpawn(EntitySpawnEvent e) {
        if (on("ban-minecart") && e.getEntityType() == EntityType.TNT_MINECART) {
            e.setCancelled(true);
            return;
        }
        if (on("xp-clumps") && e.getEntity() instanceof ExperienceOrb orb) {
            for (ExperienceOrb o : orb.getWorld().getNearbyEntitiesByType(ExperienceOrb.class, orb.getLocation(), 2)) {
                if (o != orb && !o.isDead()) {
                    o.setExperience(o.getExperience() + orb.getExperience());
                    e.setCancelled(true);
                    return;
                }
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onCreature(CreatureSpawnEvent e) {
        if (on("disable-phantoms") && e.getEntityType() == EntityType.PHANTOM) e.setCancelled(true);
        else if (on("no-mob-spawning") && e.getSpawnReason() == CreatureSpawnEvent.SpawnReason.NATURAL) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onChange(EntityChangeBlockEvent e) {
        if (on("no-mob-griefing") && !(e.getEntity() instanceof Player)
                && e.getEntityType() != EntityType.FALLING_BLOCK) {
            e.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onLeaves(LeavesDecayEvent e) {
        if (on("apple-drops") && e.getBlock().getType() == Material.OAK_LEAVES
                && ThreadLocalRandom.current().nextDouble() < plugin.getConfig().getDouble("tweaks.apple-chance", 0.005)) {
            e.getBlock().getWorld().dropItemNaturally(e.getBlock().getLocation(), new ItemStack(Material.APPLE));
        }
    }

    @EventHandler
    public void onMobDeath(EntityDeathEvent e) {
        // Evoker Totem Drop: on (default) = vanilla, off = evokers drop no totem of undying
        if (e.getEntity() instanceof Evoker && !plugin.getConfig().getBoolean("tweaks.evoker-totem-drop", true)) {
            e.getDrops().removeIf(i -> i != null && i.getType() == Material.TOTEM_OF_UNDYING);
        }
        if (on("heavy-core-drop") && e.getEntity() instanceof Ravager
                && ThreadLocalRandom.current().nextDouble() < plugin.getConfig().getDouble("tweaks.heavy-core-chance", 0.02)) {
            e.getDrops().add(new ItemStack(Material.HEAVY_CORE));
        }
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        if (!on("player-head-drop")
                || ThreadLocalRandom.current().nextDouble() >= plugin.getConfig().getDouble("tweaks.head-chance", 1.0)) return;
        ItemStack head = new ItemStack(Material.PLAYER_HEAD);
        if (head.getItemMeta() instanceof SkullMeta sm) {
            sm.setOwningPlayer(e.getEntity());
            head.setItemMeta(sm);
        }
        e.getDrops().add(head);
    }

    // ---------------------------------------------------------------- misc

    @EventHandler(ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        if (!on("cobweb-decay") || e.getBlockPlaced().getType() != Material.COBWEB) return;
        var b = e.getBlockPlaced();
        long ticks = (long) (plugin.getConfig().getDouble("tweaks.cobweb-seconds", 10) * 20);
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (b.getType() == Material.COBWEB) b.setType(Material.AIR);
        }, ticks);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBook(PlayerEditBookEvent e) {
        if (!on("book-limit")) return;
        BookMeta m = e.getNewBookMeta();
        int maxPages = plugin.getConfig().getInt("tweaks.max-book-pages", 50);
        int maxLen = plugin.getConfig().getInt("tweaks.max-page-length", 256);
        List<String> pages = m.getPages();
        boolean tooLong = pages.stream().anyMatch(s -> s.length() > maxLen);
        if (pages.size() > maxPages || tooLong) {
            e.setCancelled(true);
            Msg.send(e.getPlayer(), "That book is " + Theme.red("too big") + ". Max " + Theme.yellow(maxPages) + " pages of "
                    + Theme.yellow(maxLen) + " characters.");
        }
    }
}
