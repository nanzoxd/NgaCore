package me.smpcore.module;

import me.smpcore.SMPCore;
import me.smpcore.util.Msg;
import org.bukkit.Material;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.CrafterCraftEvent;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.inventory.ItemStack;

/**
 * Mace ban: the mace (heavy core + breeze rod) can't be crafted, neither by hand at a crafting table nor by a Crafter.
 * Maces players already own, or find in vaults, are not touched. Bypass: smpcore.bypass.itemban.
 */
public final class MaceBanModule implements Listener {
    private static final String BYPASS = "smpcore.bypass.itemban";

    private final SMPCore plugin;

    public MaceBanModule(SMPCore plugin) {
        this.plugin = plugin;
    }

    public boolean enabled() {
        return plugin.getConfig().getBoolean("mace-ban.enabled", true);
    }

    private static boolean isMace(ItemStack item) {
        return item != null && item.getType() == Material.MACE;
    }

    private void warn(Player p) {
        Msg.bar(p, plugin.getConfig().getString("mace-ban.message",
                "The <#FF1919>Mace</#FF1919> can't be crafted on this server."));
    }

    /** The result disappears from the crafting grid, so nobody can even pick it up. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onPrepare(PrepareItemCraftEvent e) {
        if (!enabled() || !isMace(e.getInventory().getResult())) return;
        boolean any = false;
        for (HumanEntity h : e.getViewers()) {
            if (h instanceof Player p && !p.hasPermission(BYPASS)) {
                any = true;
                warn(p);
            }
        }
        if (any) e.getInventory().setResult(null);
    }

    /** Safety net for clicks on the result slot (shift-click, number keys, other plugins). */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onCraft(CraftItemEvent e) {
        if (!enabled() || !(e.getWhoClicked() instanceof Player p) || p.hasPermission(BYPASS)) return;
        if (isMace(e.getInventory().getResult()) || isMace(e.getCurrentItem())) {
            e.setCancelled(true);
            warn(p);
        }
    }

    /** Crafter blocks (redstone autocrafters) can't make maces either. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onCrafter(CrafterCraftEvent e) {
        if (enabled() && isMace(e.getResult())) e.setCancelled(true);
    }
}
