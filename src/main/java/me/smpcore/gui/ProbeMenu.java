package me.smpcore.gui;

import java.util.List;
import java.util.function.Supplier;
import me.smpcore.SMPCore;
import me.smpcore.module.KeybindProbeModule.Probe;
import me.smpcore.util.Items;
import me.smpcore.util.Lore;
import me.smpcore.util.Msg;
import me.smpcore.util.Theme;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.ItemStack;

/** Keybinding probes: one button per probe. Left click switches it on or off, right click removes it. */
public final class ProbeMenu extends PagedGui<Probe> {
    private final Supplier<Gui> parent;

    public ProbeMenu(SMPCore plugin, Player viewer, Supplier<Gui> parent) {
        super(plugin, viewer, "Keybinding Probes");
        this.parent = parent;
    }

    @Override protected Supplier<Gui> parent() { return parent; }

    @Override protected Material accent() { return Material.ORANGE_STAINED_GLASS_PANE; }

    @Override protected List<Probe> entries() { return plugin.keybindProbes.all(); }

    @Override protected ItemStack icon(Probe p) {
        return Items.of(p.enabled() ? Material.TRIPWIRE_HOOK : Material.STRING).name((p.enabled() ? Theme.red(Theme.esc(p.mod())) : Theme.c(Theme.DIM, Theme.esc(p.mod()))))
                .lore(Theme.c(Theme.DIM, "Key: ") + Theme.yellow(Theme.esc(p.key())),
                        Theme.c(Theme.DIM, "Status: ") + (p.enabled() ? Theme.green("Scanning") : Theme.red("Switched off")),
                        " ", Lore.left() + " " + Lore.key(true) + " " + Theme.c(Theme.DIM, "to Switch on / off"),
                        Lore.right() + " " + Lore.key(false) + " " + Theme.c(Theme.DIM, "to Remove")).glow(p.enabled()).build();
    }

    @Override protected void onClick(Probe p, InventoryClickEvent e) {
        if (e.isRightClick()) {
            plugin.keybindProbes.remove(p.key());
            Msg.send(viewer, "Removed probe " + Theme.yellow(Theme.esc(p.key())) + ".");
        } else if (e.isLeftClick()) {
            plugin.keybindProbes.setEnabled(p.key(), !p.enabled());
        } else {
            return;
        }
        refresh();
    }

    /** The add dialog: the key, a bar, then the mod name, in one box. */
    public void addDialog() {
        Dialogs.input(viewer, "Add a keybinding probe",
                List.of("Type the key, then " + Theme.yellow("|") + ", then the mod name:", Theme.yellow("key.freecam.toggle | Freecam"),
                        Theme.c(Theme.DIM, "Keys can have spaces, e.g. Clear Protected List | FriendGuard"),
                        Theme.c(Theme.DIM, "Find keys in the mod jar: assets/<modid>/lang/en_us.json (key.*), or the name shown in Options > Controls.")),
                "Key | mod name", "", text -> {
                    String[] e = me.smpcore.module.KeybindProbeModule.parseEntry(text);
                    if (plugin.keybindProbes.add(e[0], e[1])) Msg.send(viewer, "Added probe " + Theme.yellow(Theme.esc(e[0])) + ".");
                    else Msg.send(viewer, Theme.red("Invalid key, or it is already in the list."));
                    open();
                }, this::open);
    }

    /** "Blocks: A, B, C" as short lore lines (three mods per line). */
    public static String[] blockedLines(List<String> mods) {
        java.util.List<String> out = new java.util.ArrayList<>();
        out.add("Blocks " + mods.size() + " mods:");
        StringBuilder line = new StringBuilder();
        int n = 0;
        for (String m : mods) {
            if (n > 0) line.append(", ");
            line.append(Theme.esc(m));
            if (++n == 3) {
                out.add(line.toString());
                line.setLength(0);
                n = 0;
            }
        }
        if (n > 0) out.add(line.toString());
        return out.toArray(new String[0]);
    }

    @Override protected void extra() {
        set(4, Items.of(Material.HOPPER).name(Theme.green("Add a probe"))
                .lore(Theme.c(Theme.DIM, "Opens a dialog: key and mod name."), " ", Lore.open()).glow(true).build(),
                e -> addDialog());
        List<String> d = new java.util.ArrayList<>();
        d.add("Master switch for the sign scan.");
        d.addAll(java.util.Arrays.asList(blockedLines(plugin.keybindProbes.mods())));
        toggleButton(46, Material.LEVER, "Keybinding probes", "mod-blocker.probes.enabled", d.toArray(new String[0]));
        toggleButton(52, Material.IRON_BOOTS, "Kick on detection", "mod-blocker.probes.kick", "Off = only tell staff.");
    }
}
