package me.smpcore.command;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import me.smpcore.SMPCore;
import me.smpcore.util.Msg;
import me.smpcore.util.Theme;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;

/**
 * /enchant remove <enchantment|all> [player]. Everything else is handed to the vanilla /enchant, so
 * "/enchant <player> <enchantment> [level]" works exactly as before. Custom (datapack / plugin registered)
 * enchantments are listed as namespace:name.
 */
public final class EnchantCommand implements TabExecutor {
    private final SMPCore plugin;

    public EnchantCommand(SMPCore plugin) {
        this.plugin = plugin;
    }

    /** Vanilla enchantments by plain name, custom ones as namespace:name. */
    private static String display(Enchantment e) {
        NamespacedKey k = e.getKey();
        return k.getNamespace().equals("minecraft") ? k.getKey() : k.toString();
    }

    private static Enchantment find(String in) {
        String s = in.toLowerCase(Locale.ROOT);
        NamespacedKey k = s.contains(":") ? NamespacedKey.fromString(s) : NamespacedKey.minecraft(s);
        if (k != null) {
            Enchantment e = Registry.ENCHANTMENT.get(k);
            if (e != null) return e;
        }
        if (!s.contains(":")) {
            for (Enchantment e : Registry.ENCHANTMENT) if (e.getKey().getKey().equals(s)) return e;
        }
        return null;
    }

    private static String nice(Enchantment e) {
        return Theme.pretty(e.getKey().getKey());
    }

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        if (a.length == 0 || !a[0].equalsIgnoreCase("remove")) {
            // vanilla behaviour
            if (!s.hasPermission("minecraft.command.enchant")) {
                Msg.send(s, Theme.red("You don't have permission to do that."));
                return true;
            }
            Bukkit.dispatchCommand(s, "minecraft:enchant " + String.join(" ", a));
            return true;
        }
        if (!s.hasPermission("smpcore.enchant.remove")) {
            Msg.send(s, Theme.red("You don't have permission to remove enchantments."));
            return true;
        }
        if (a.length < 2) {
            Msg.send(s, "Usage " + Theme.blue("/enchant remove <enchantment|all> [player]"));
            return true;
        }
        Player target;
        if (a.length > 2) {
            target = Bukkit.getPlayerExact(a[2]);
            if (target == null) {
                Msg.send(s, Theme.red("Player " + Theme.esc(a[2]) + " isn't online."));
                return true;
            }
        } else if (s instanceof Player p) {
            target = p;
        } else {
            Msg.send(s, Theme.red("The console must name a player: ") + Theme.blue("/enchant remove <enchantment|all> <player>"));
            return true;
        }
        ItemStack item = target.getInventory().getItemInMainHand();
        String who = target == s ? "your" : Theme.yellow(Theme.esc(target.getName())) + "'s";
        if (item.getType().isAir()) {
            Msg.send(s, Theme.red(target == s ? "Hold the item you want to change." : target.getName() + " isn't holding an item."));
            return true;
        }
        var meta = item.getItemMeta();
        boolean book = meta instanceof EnchantmentStorageMeta;
        Map<Enchantment, Integer> have = book ? ((EnchantmentStorageMeta) meta).getStoredEnchants() : item.getEnchantments();
        String itemName = Theme.pretty(item.getType().name());

        if (a[1].equalsIgnoreCase("all")) {
            if (have.isEmpty()) {
                Msg.send(s, Theme.red("That item has no enchantments."));
                return true;
            }
            int n = have.size();
            for (Enchantment e : new ArrayList<>(have.keySet())) strip(item, e);
            Msg.send(s, "Removed " + Theme.yellow(n) + (n == 1 ? " enchantment" : " enchantments") + " from " + who + " " + Theme.green(itemName) + ".");
            return true;
        }
        Enchantment en = find(a[1]);
        if (en == null) {
            Msg.send(s, Theme.red("Unknown enchantment ") + Theme.yellow(Theme.esc(a[1])) + Theme.red(". Press Tab to see them all."));
            return true;
        }
        if (!have.containsKey(en)) {
            Msg.send(s, Theme.red("That " + itemName + " doesn't have ") + Theme.yellow(nice(en)) + Theme.red("."));
            return true;
        }
        strip(item, en);
        Msg.send(s, "Removed " + Theme.yellow(nice(en)) + " from " + who + " " + Theme.green(itemName) + ".");
        return true;
    }

    private static void strip(ItemStack item, Enchantment e) {
        if (item.getItemMeta() instanceof EnchantmentStorageMeta esm) {
            esm.removeStoredEnchant(e);
            item.setItemMeta(esm);
        } else {
            item.removeEnchantment(e);
        }
    }

    private static void add(List<String> out, String typed, String opt) {
        if (opt.toLowerCase(Locale.ROOT).startsWith(typed.toLowerCase(Locale.ROOT))) out.add(opt);
    }

    private static void players(List<String> out, String typed) {
        for (Player p : Bukkit.getOnlinePlayers()) add(out, typed, p.getName());
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String label, String[] a) {
        List<String> out = new ArrayList<>();
        boolean remove = a.length > 0 && a[0].equalsIgnoreCase("remove");
        if (a.length == 1) {
            if (s.hasPermission("smpcore.enchant.remove")) add(out, a[0], "remove");
            players(out, a[0]);
            for (String sel : new String[] {"@s", "@a", "@p", "@r", "@e"}) add(out, a[0], sel);
        } else if (a.length == 2) {
            if (remove) add(out, a[1], "all");
            List<String> names = new ArrayList<>();
            for (Enchantment e : Registry.ENCHANTMENT) names.add(display(e));
            names.sort(String.CASE_INSENSITIVE_ORDER);
            for (String n : names) add(out, a[1], n);
        } else if (a.length == 3) {
            if (remove) {
                players(out, a[2]);
            } else {
                Enchantment e = find(a[1]);
                int max = e == null ? 5 : Math.max(1, Math.min(10, e.getMaxLevel()));
                for (int i = 1; i <= max; i++) add(out, a[2], String.valueOf(i));
            }
        }
        return out;
    }
}
