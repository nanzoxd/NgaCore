package me.smpcore.gui;

import java.util.List;
import java.util.function.Supplier;
import me.smpcore.SMPCore;
import me.smpcore.util.Items;
import me.smpcore.util.Lore;
import me.smpcore.util.Msg;
import me.smpcore.util.Theme;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.ItemStack;

/** Mod Blocker: every blocked mod as a button. Add and remove happen in dialogs. */
public final class ModBlockerMenu extends PagedGui<String> {
    private final Supplier<Gui> parent;

    public ModBlockerMenu(SMPCore plugin, Player viewer, Supplier<Gui> parent) {
        super(plugin, viewer, "Mod Blocker");
        this.parent = parent;
    }

    @Override protected Supplier<Gui> parent() { return parent; }

    @Override protected Material accent() { return Material.RED_STAINED_GLASS_PANE; }

    @Override protected List<String> entries() { return plugin.modBlocker.blocked(); }

    @Override protected ItemStack icon(String id) {
        return Items.of(Material.BARRIER).name(Theme.red(Theme.esc(id)))
                .lore(Theme.c(Theme.DIM, "Blocked: ") + Theme.red("players with this mod are turned away"),
                        Theme.c(Theme.MID, id.contains(":") ? "Matches this exact channel." : "Matches the mod's real id, whatever it's renamed to."),
                        " ", Lore.left() + " " + Lore.key(true) + " " + Theme.c(Theme.DIM, "to Remove")).glow(true).build();
    }

    @Override protected void onClick(String id, InventoryClickEvent e) {
        confirmRemove(id);
    }

    private void confirmRemove(String id) {
        Dialogs.list(viewer, "Remove " + Theme.esc(id), List.of("Players with this mod can join again."), List.of(
                new Dialogs.Opt(Theme.red("Remove"), "Stop blocking " + Theme.esc(id), () -> {
                    if (plugin.modBlocker.remove(id)) Msg.send(viewer, "Unblocked " + Theme.yellow(Theme.esc(id)) + ".");
                    open();
                }),
                new Dialogs.Opt(Theme.green("Keep"), null, this::open)), 2, this::open);
    }

    /** The add dialog; also used by the top-row buttons. */
    public void addDialog(String initial) {
        Dialogs.input(viewer, "Block a mod",
                List.of("Type the mod id, e.g. " + Theme.yellow("wurst") + " or " + Theme.yellow("meteor-client") + ".",
                        Theme.c(Theme.DIM, "Case, - and _ don't matter. Renaming the mod changes nothing.")),
                "Mod id", initial, text -> {
                    if (text.isEmpty()) {
                        Msg.send(viewer, Theme.red("Type a mod id."));
                    } else if (plugin.modBlocker.add(text)) {
                        Msg.send(viewer, "Blocked " + Theme.yellow(Theme.esc(text)) + ".");
                    } else {
                        Msg.send(viewer, Theme.red("That mod is already blocked, or can't be blocked."));
                    }
                    open();
                }, this::open);
    }

    @Override protected void extra() {
        set(4, Items.of(Material.HOPPER).name(Theme.green("Block a mod"))
                .lore(Theme.c(Theme.DIM, "Opens a dialog: type the mod id."), " ", Lore.open()).glow(true).build(),
                e -> addDialog(""));
        toggleButton(46, Material.LEVER, "Mod blocker", "mod-blocker.enabled", "Master switch.");
        List<String> probeLore = new java.util.ArrayList<>();
        for (String l : ProbeMenu.blockedLines(plugin.keybindProbes.mods())) probeLore.add(Theme.c(Theme.DIM, l));
        probeLore.add(Theme.c(Theme.DIM, "Finds mods that send nothing to the server."));
        probeLore.add(" ");
        probeLore.add(Lore.open());
        set(47, Items.of(Material.TRIPWIRE_HOOK).name(Theme.orange("Keybinding probes")).lore(probeLore).build(),
                e -> new ProbeMenu(plugin, viewer, () -> this).open());
        set(48, Items.of(Material.OAK_SIGN).name(Theme.orange("Kick screen preview"))
                .lore(Theme.c(Theme.DIM, "Shows what a turned-away player sees."),
                        Theme.c(Theme.DIM, "Nobody is kicked. Edit it under mod-blocker.screen."), " ", Lore.open()).build(),
                e -> {
                    viewer.closeInventory();
                    plugin.modBlocker.preview(viewer);
                });
        int n = plugin.modBlocker.attempts().size();
        set(52, Items.of(Material.PLAYER_HEAD).name(Theme.orange("Blocked attempts"))
                .lore(Theme.yellow(n) + " " + Theme.c(Theme.DIM, n == 1 ? "player was turned away" : "players were turned away"),
                        " ", Lore.open()).build(), e -> new ModAttemptsMenu(plugin, viewer, () -> this).open());
    }
}
