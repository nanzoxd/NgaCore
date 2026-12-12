package me.smpcore.module;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import me.smpcore.SMPCore;
import me.smpcore.util.Msg;
import me.smpcore.util.Theme;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

/**
 * String tools, both managed in the Cooldowns menu (Q switches a row on or off, left / right change the seconds):
 * <ul>
 *   <li>/string fills every empty slot of your inventory with string (cooldowns.items.string, 30s by default).</li>
 *   <li>String despawn removes dropped string right away, or after a few seconds, to stop string farm lag
 *       (string-despawn, 0 seconds = instantly).</li>
 * </ul>
 */
public final class StringModule implements Listener, TabExecutor {
    private final SMPCore plugin;
    private final Map<UUID, Long> last = new ConcurrentHashMap<>();

    public StringModule(SMPCore plugin) {
        this.plugin = plugin;
    }

    private String msg(String key) {
        String v = plugin.getConfig().getString("string.messages." + key);
        return v == null ? "" : v;
    }

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        if (!(s instanceof Player p)) {
            Msg.send(s, Theme.red("Players only."));
            return true;
        }
        if (!plugin.getConfig().getBoolean("cooldowns.items.string.enabled", false)) {
            Msg.send(p, msg("disabled"));
            return true;
        }
        boolean bypass = p.hasPermission("smpcore.bypass.cooldown");
        long wait = (long) (plugin.getConfig().getDouble("cooldowns.items.string.seconds", 30) * 1000);
        Long at = last.get(p.getUniqueId());
        if (!bypass && at != null && System.currentTimeMillis() - at < wait) {
            long left = (wait - (System.currentTimeMillis() - at) + 999) / 1000;
            Msg.send(p, msg("wait").replace("<time>", String.valueOf(left)));
            Msg.cfgSound(p, "string.sound-fail");
            return true;
        }

        int added = fill(p);
        if (added <= 0) {
            Msg.send(p, msg("no-space"));
            Msg.cfgSound(p, "string.sound-fail");
            return true;   // nothing given: no cooldown
        }
        last.put(p.getUniqueId(), System.currentTimeMillis());
        Msg.send(p, msg("filled").replace("<amount>", String.valueOf(added)));
        Msg.cfgSound(p, "string.sound-success");
        return true;
    }

    /** Fills every empty slot of the main inventory and the hotbar with string and tops up partial string stacks. */
    private int fill(Player p) {
        PlayerInventory inv = p.getInventory();
        int added = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (s == null || s.getType().isAir()) {
                inv.setItem(i, new ItemStack(Material.STRING, 64));
                added += 64;
            } else if (s.getType() == Material.STRING && s.getAmount() < s.getMaxStackSize()
                    && !s.hasItemMeta()) {
                added += s.getMaxStackSize() - s.getAmount();
                s.setAmount(s.getMaxStackSize());
                inv.setItem(i, s);
            }
        }
        return added;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String label, String[] a) {
        return List.of();
    }

    // ------------------------------------------------------------------ despawn

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSpawn(ItemSpawnEvent e) {
        if (!plugin.getConfig().getBoolean("string-despawn.enabled", false)) return;
        Item item = e.getEntity();
        if (item.getItemStack().getType() != Material.STRING) return;
        double seconds = plugin.getConfig().getDouble("string-despawn.seconds", 0);
        if (seconds <= 0) {
            e.setCancelled(true);   // gone before it even exists: nothing to tick, nothing to merge
            return;
        }
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (item.isValid()) item.remove();
        }, Math.max(1L, (long) (seconds * 20)));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        // keep running cooldowns (a relog must not reset them), drop the finished ones
        long wait = (long) (plugin.getConfig().getDouble("cooldowns.items.string.seconds", 30) * 1000);
        long now = System.currentTimeMillis();
        last.values().removeIf(at -> now - at >= wait);
    }
}
