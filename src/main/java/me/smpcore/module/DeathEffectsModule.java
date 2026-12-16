package me.smpcore.module;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import me.smpcore.SMPCore;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.FireworkEffect;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Registry;
import org.bukkit.SoundCategory;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Firework;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.inventory.meta.FireworkMeta;

/**
 * Death effects: when a player dies, a preset of sounds, particles and fireworks plays where they died.
 * Everything is proximity based: only players near the spot hear and see it (death-effects.radius).
 * Presets are listed in config.yml under death-effects.presets, each one is a list of steps.
 */
public final class DeathEffectsModule implements Listener {
    private static final String TAG = "ngacore-fx";

    private final SMPCore plugin;

    private final SoulRise soulRise;

    public DeathEffectsModule(SMPCore plugin) {
        this.plugin = plugin;
        this.soulRise = new SoulRise(plugin);
    }

    public boolean enabled() {
        return plugin.getConfig().getBoolean("death-effects.enabled", false);
    }

    public void shutdown() {
        soulRise.shutdown();
    }

    /** Preset names for menus and tab completion (RANDOM picks a different one every death). */
    public List<String> presets() {
        List<String> out = new ArrayList<>();
        ConfigurationSection s = plugin.getConfig().getConfigurationSection("death-effects.presets");
        if (s != null) out.addAll(s.getKeys(false));
        out.add(SoulRise.NAME);
        out.add("RANDOM");
        return out;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent e) {
        if (!enabled()) return;
        Player v = e.getEntity();
        if (plugin.staff != null && plugin.staff.isVanished(v)) return;   // vanished staff don't announce their death
        play(v.getLocation().add(0, 1, 0), null, v);
    }

    /** The firework burst of a preset must not hurt the people standing around. */
    @EventHandler(ignoreCancelled = true)
    public void onFireworkDamage(EntityDamageByEntityEvent e) {
        if (e.getDamager() instanceof Firework fw && fw.getScoreboardTags().contains(TAG)) e.setCancelled(true);
    }

    /** Plays a preset (null = the configured one) at the location. */
    public void play(Location loc, String presetName, Player who) {
        World w = loc.getWorld();
        ConfigurationSection root = plugin.getConfig().getConfigurationSection("death-effects.presets");
        if (w == null) return;
        List<String> keys = root == null ? new ArrayList<>() : new ArrayList<>(root.getKeys(false));
        keys.add(SoulRise.NAME);   // built in, so existing configs get it without editing
        String want = presetName != null ? presetName : plugin.getConfig().getString("death-effects.preset", keys.get(0));
        String key = null;
        if ("RANDOM".equalsIgnoreCase(want)) {
            key = keys.get(ThreadLocalRandom.current().nextInt(keys.size()));
        } else {
            for (String k : keys) if (k.equalsIgnoreCase(want)) key = k;
        }
        if (key == null) return;
        double radius = Math.max(8, plugin.getConfig().getDouble("death-effects.radius", 40));
        if (key.equals(SoulRise.NAME)) {
            soulRise.play(loc, who, radius);
            return;
        }
        if (root == null) return;
        for (Map<?, ?> step : root.getMapList(key)) {
            long delay = num(step.get("delay"), 0).longValue();
            Runnable run = () -> {
                try {
                    step(w, loc, step, radius);
                } catch (Throwable ignored) {
                    // a bad entry in the config must never break a death
                }
            };
            if (delay <= 0) run.run();
            else Bukkit.getScheduler().runTaskLater(plugin, run, delay);
        }
    }

    private static Number num(Object o, Number def) {
        return o instanceof Number n ? n : def;
    }

    private void step(World w, Location loc, Map<?, ?> m, double radius) {
        Object snd = m.get("sound");
        if (snd != null) {
            float vol = num(m.get("volume"), 1.0).floatValue();
            float pitch = num(m.get("pitch"), 1.0).floatValue();
            // a volume above 1 only widens the range: radius / 16 blocks makes the sound carry about "radius" blocks
            w.playSound(loc, String.valueOf(snd), SoundCategory.PLAYERS, vol * (float) Math.max(0.5, radius / 16.0), pitch);
        }
        Object part = m.get("particle");
        if (part != null) {
            Particle pt = Registry.PARTICLE_TYPE.get(NamespacedKey.minecraft(String.valueOf(part).toLowerCase(Locale.ROOT)));
            if (pt != null) {
                int count = num(m.get("count"), 20).intValue();
                double spread = num(m.get("spread"), 0.4).doubleValue();
                double speed = num(m.get("speed"), 0.05).doubleValue();
                double up = num(m.get("height"), 0).doubleValue();
                Object data = null;
                if (m.get("block") != null) {
                    Material mat = Material.matchMaterial(String.valueOf(m.get("block")));
                    if (mat != null && mat.isBlock()) data = mat.createBlockData();
                }
                w.spawnParticle(pt, loc.clone().add(0, up, 0), count, spread, spread * 1.4, spread, speed, data);
            }
        }
        if (m.get("firework") instanceof List<?> colors && !colors.isEmpty()) {
            FireworkEffect.Builder b = FireworkEffect.builder();
            for (Object c : colors) b.withColor(color(String.valueOf(c)));
            if (m.get("fade") instanceof List<?> fades) for (Object c : fades) b.withFade(color(String.valueOf(c)));
            String shape = String.valueOf(m.get("shape") == null ? "BALL_LARGE" : m.get("shape")).toUpperCase(Locale.ROOT);
            try {
                b.with(FireworkEffect.Type.valueOf(shape));
            } catch (IllegalArgumentException ex) {
                b.with(FireworkEffect.Type.BALL_LARGE);
            }
            b.flicker(Boolean.TRUE.equals(m.get("flicker"))).trail(Boolean.TRUE.equals(m.get("trail")));
            Firework fw = w.spawn(loc, Firework.class);
            fw.addScoreboardTag(TAG);
            FireworkMeta meta = fw.getFireworkMeta();
            meta.addEffect(b.build());
            fw.setFireworkMeta(meta);
            fw.detonate();
        }
    }

    private static Color color(String hex) {
        try {
            return Color.fromRGB(Integer.parseInt(hex.replace("#", "").trim(), 16));
        } catch (NumberFormatException e) {
            return Color.WHITE;
        }
    }
}
