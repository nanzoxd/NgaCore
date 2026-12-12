package me.smpcore.module;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import me.smpcore.SMPCore;
import me.smpcore.util.Msg;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

/**
 * Anti water fight: a player who is in combat and stays in water longer than anti-water-fight.seconds gets Wither
 * and a warning. Players who just used a bucket (MLG, escaping) and players in a boat are left alone.
 */
public final class AntiWaterFightModule implements Listener {
    private final SMPCore plugin;
    private final Map<UUID, Long> inWaterSince = new ConcurrentHashMap<>();
    private final Map<UUID, Long> bucketUse = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastWarn = new ConcurrentHashMap<>();

    public AntiWaterFightModule(SMPCore plugin) {
        this.plugin = plugin;
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 10L, 10L);
    }

    private boolean enabled() {
        return plugin.getConfig().getBoolean("anti-water-fight.enabled", true);
    }

    @EventHandler
    public void onBucketEmpty(PlayerBucketEmptyEvent e) {
        bucketUse.put(e.getPlayer().getUniqueId(), System.currentTimeMillis());
    }

    @EventHandler
    public void onBucketFill(PlayerBucketFillEvent e) {
        bucketUse.put(e.getPlayer().getUniqueId(), System.currentTimeMillis());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        inWaterSince.remove(id);
        bucketUse.remove(id);
        lastWarn.remove(id);
    }

    private boolean exempt(Player p) {
        if (p.hasPermission("smpcore.bypass.waterfight")) return true;
        GameMode gm = p.getGameMode();
        if (gm == GameMode.CREATIVE || gm == GameMode.SPECTATOR) return true;
        if (p.getVehicle() != null) return true;   // boats and other vehicles
        long grace = (long) (plugin.getConfig().getDouble("anti-water-fight.bucket-grace-seconds", 15) * 1000);
        Long b = bucketUse.get(p.getUniqueId());
        return b != null && System.currentTimeMillis() - b <= grace;
    }

    private boolean inWater(Player p) {
        Material feet = p.getLocation().getBlock().getType();
        Material eyes = p.getEyeLocation().getBlock().getType();
        return feet == Material.WATER || eyes == Material.WATER || p.isInWater();
    }

    private void tick() {
        if (!enabled() || !plugin.combat.enabled()) {
            inWaterSince.clear();
            return;
        }
        long now = System.currentTimeMillis();
        long limit = (long) (plugin.getConfig().getDouble("anti-water-fight.seconds", 5) * 1000);
        for (Player p : Bukkit.getOnlinePlayers()) {
            UUID id = p.getUniqueId();
            if (!plugin.combat.inCombat(p) || !inWater(p) || exempt(p)) {
                inWaterSince.remove(id);
                continue;
            }
            long since = inWaterSince.computeIfAbsent(id, k -> now);
            if (now - since < limit) continue;
            int amp = Math.max(0, plugin.getConfig().getInt("anti-water-fight.wither-level", 1) - 1);
            int ticks = (int) (plugin.getConfig().getDouble("anti-water-fight.wither-seconds", 4) * 20);
            p.addPotionEffect(new PotionEffect(PotionEffectType.WITHER, ticks, amp, false, true, true));
            Long w = lastWarn.get(id);
            if (w == null || now - w > 8000) {
                lastWarn.put(id, now);
                Msg.send(p, plugin.getConfig().getString("anti-water-fight.message",
                        "<#FF1919>Water fighting is banned.</#FF1919> <#9babc7>Get out of the water."));
                Msg.sound(p, "entity.wither.hurt", 0.6f, 1.2f);
            }
        }
    }
}
