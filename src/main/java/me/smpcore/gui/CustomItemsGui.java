package me.smpcore.gui;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import me.smpcore.SMPCore;
import me.smpcore.module.CustomItemsModule;
import me.smpcore.util.Lore;
import me.smpcore.util.Msg;
import me.smpcore.util.Theme;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

/**
 * The "Custom Items" screen: every custom item is shown as the real item.
 * Left click takes it, right click opens its settings.
 */
public final class CustomItemsGui extends Gui {
    private static final int[] SLOTS = {10, 12, 14, 16};

    private final Supplier<Gui> parent;

    public CustomItemsGui(SMPCore plugin, Player viewer, Supplier<Gui> parent) {
        super(plugin, viewer, 3, "Custom Items");
        this.parent = parent;
    }

    @Override protected Material accent() { return Material.YELLOW_STAINED_GLASS_PANE; }

    @Override
    protected void build() {
        border();
        backButton(parent);
        CustomItemsModule mod = plugin.customItems;
        List<String> ids = CustomItemsModule.IDS;
        for (int i = 0; i < ids.size() && i < SLOTS.length; i++) {
            String id = ids.get(i);
            boolean on = mod.enabled(id);
            boolean head = CustomItemsModule.GOLDEN_HEAD.equals(id);

            ItemStack icon = mod.create(id, 1);
            ItemMeta meta = icon.getItemMeta();
            List<Component> lore = new ArrayList<>();
            if (meta.lore() != null) lore.addAll(meta.lore());
            lore.add(Component.empty());
            lore.add(Theme.parse(Theme.c(Theme.DIM, "Status:") + " " + Theme.state(on)));
            lore.add(Theme.parse(Lore.left() + " " + Lore.key(true) + " " + Theme.c(Theme.DIM, head ? "Take 1" : "Take it")));
            if (head) lore.add(Theme.parse(Lore.shift("Take 8")));
            lore.add(Theme.parse(Lore.right() + " " + Lore.key(false) + " " + Theme.c(Theme.DIM, "Configure")));
            meta.lore(lore);
            icon.setItemMeta(meta);

            set(SLOTS[i], icon, e -> {
                if (e.isRightClick()) {
                    new CustomItemMenu(plugin, viewer, id, () -> this).open();
                } else if (e.isLeftClick()) {
                    int n = e.isShiftClick() && head ? 8 : 1;
                    mod.give(viewer, id, n);
                    Msg.send(viewer, "Gave you " + Theme.yellow(n) + " " + Theme.green(CustomItemsModule.label(id)) + ".");
                }
            });
        }
    }
}
