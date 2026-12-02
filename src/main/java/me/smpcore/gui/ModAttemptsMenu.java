package me.smpcore.gui;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.function.Supplier;
import me.smpcore.SMPCore;
import me.smpcore.module.ModBlockerModule.Attempt;
import me.smpcore.util.Items;
import me.smpcore.util.Lore;
import me.smpcore.util.Theme;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.ItemStack;

/** Players who tried to join with a blocked mod, each as their head. Click a head for the details. */
public final class ModAttemptsMenu extends PagedGui<Attempt> {
    private final Supplier<Gui> parent;

    public ModAttemptsMenu(SMPCore plugin, Player viewer, Supplier<Gui> parent) {
        super(plugin, viewer, "Blocked Attempts");
        this.parent = parent;
    }

    @Override protected Supplier<Gui> parent() { return parent; }

    @Override protected Material accent() { return Material.RED_STAINED_GLASS_PANE; }

    @Override protected List<Attempt> entries() { return plugin.modBlocker.attempts(); }

    private static String when(long t) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date(t));
    }

    @Override protected ItemStack icon(Attempt a) {
        return Items.of(Material.PLAYER_HEAD).head(Bukkit.getOfflinePlayer(a.uuid())).name(Theme.red(Theme.esc(a.name())))
                .lore(Theme.c(Theme.DIM, "Mods: ") + Theme.red(Theme.esc(String.join(", ", a.mods()))),
                        Theme.c(Theme.DIM, "Attempts: ") + Theme.yellow(a.count()),
                        Theme.c(Theme.DIM, "Last: ") + Theme.c(Theme.SAND, when(a.last())),
                        " ", Lore.left() + " " + Lore.key(true) + " " + Theme.c(Theme.DIM, "for details")).build();
    }

    @Override protected void onClick(Attempt a, InventoryClickEvent e) {
        details(a);
    }

    private void details(Attempt a) {
        List<String> body = new ArrayList<>();
        body.add(Theme.c(Theme.DIM, "Player: ") + Theme.yellow(Theme.esc(a.name())));
        body.add(Theme.c(Theme.DIM, "UUID: ") + Theme.c(Theme.SAND, a.uuid().toString()));
        body.add(Theme.c(Theme.DIM, "Blocked mods: ") + Theme.red(Theme.esc(String.join(", ", a.mods()))));
        body.add(Theme.c(Theme.DIM, "Client brand: ") + Theme.blue(Theme.esc(a.brand().isEmpty() ? "unknown" : a.brand())));
        body.add(Theme.c(Theme.DIM, "Attempts: ") + Theme.yellow(a.count()));
        body.add(Theme.c(Theme.DIM, "Last attempt: ") + Theme.c(Theme.SAND, when(a.last())));
        body.add(Theme.c(Theme.DIM, "Status: ") + (Bukkit.getPlayer(a.uuid()) != null ? Theme.green("Online") : Theme.red("Offline")));
        Dialogs.list(viewer, Theme.esc(a.name()), body, List.of(
                new Dialogs.Opt(Theme.orange("Punish"), "Open the punish menu", () ->
                        new PunishMenu(plugin, viewer, a.uuid(), a.name(), () -> this).open()),
                new Dialogs.Opt(Theme.red("Remove entry"), "Forget this attempt", () -> {
                    plugin.modBlocker.clear(a.uuid());
                    open();
                })), 2, this::open);
    }

    @Override protected void extra() {
        set(52, Items.of(Material.LAVA_BUCKET).name(Theme.red("Clear all"))
                .lore(Theme.c(Theme.DIM, "Forget every blocked attempt."), Lore.shift("+ click to confirm")).build(), e -> {
            if (!e.isShiftClick()) return;
            plugin.modBlocker.clearAll();
            refresh();
        });
    }
}
