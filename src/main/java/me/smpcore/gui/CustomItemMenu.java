package me.smpcore.gui;

import java.util.ArrayList;
import java.util.List;
import java.util.function.DoubleFunction;
import java.util.function.Supplier;
import me.smpcore.SMPCore;
import me.smpcore.module.CustomItemsModule;
import me.smpcore.util.Items;
import me.smpcore.util.Lore;
import me.smpcore.util.Msg;
import me.smpcore.util.Theme;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.inventory.ItemStack;

/**
 * Settings of one custom item: the item itself (click to take it), the on/off switch and one button per value.
 * Values: left raises, right lowers, shift moves 5 steps, middle resets.
 */
public final class CustomItemMenu extends Gui {
    private record Val(String key, Material icon, String label, double def, double step, double min, double max,
                       boolean whole, DoubleFunction<String> fmt, String note) {}

    private static final int[] SLOTS = {14, 15, 16, 23, 24, 25};

    private final String id;
    private final Supplier<Gui> parent;

    public CustomItemMenu(SMPCore plugin, Player viewer, String id, Supplier<Gui> parent) {
        super(plugin, viewer, 4, CustomItemsModule.label(id));
        this.id = id;
        this.parent = parent;
    }

    @Override protected Material accent() { return Material.YELLOW_STAINED_GLASS_PANE; }

    private String path() { return "custom-items." + id; }

    private static String num(double d) {
        return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(Math.round(d * 100) / 100.0);
    }

    private List<Val> values() {
        return switch (id) {
            case CustomItemsModule.GOLDEN_HEAD -> List.of(
                    new Val("absorption-hearts", Material.GOLDEN_APPLE, "Absorption hearts", 4, 2, 0, 40, true,
                            v -> num(v) + " hearts", "2 hearts per level. 4 hearts = Absorption II."),
                    new Val("absorption-seconds", Material.CLOCK, "Absorption time", 120, 10, 1, 1200, true,
                            v -> num(v) + "s", "How long the hearts last."),
                    new Val("regeneration-level", Material.GLISTERING_MELON_SLICE, "Regeneration level", 2, 1, 0, 10, true,
                            v -> v <= 0 ? "Off" : "Level " + num(v), "0 = no regeneration."),
                    new Val("regeneration-seconds", Material.GHAST_TEAR, "Regeneration time", 10, 1, 1, 600, true,
                            v -> num(v) + "s", "How long the regeneration lasts."),
                    new Val("cooldown-seconds", Material.SNOWBALL, "Cooldown", 20, 1, 0, 600, false,
                            v -> v <= 0 ? "None" : num(v) + "s", "Wait time between two heads."),
                    new Val("eat-seconds", Material.COOKED_BEEF, "Eating time", 0, 0.5, 0, 10, false,
                            v -> v <= 0 ? "Instant" : num(v) + "s", "0 = eaten instantly."));
            case CustomItemsModule.FLASH_SADDLE -> List.of(
                    new Val("speed-multiplier", Material.SUGAR, "Speed", 2.0, 0.25, 0.25, 10, false,
                            v -> "x" + num(v), "1.0 = normal. Only while ridden."),
                    new Val("jump-multiplier", Material.RABBIT_FOOT, "Jump height", 1.5, 0.25, 0.25, 10, false,
                            v -> "x" + num(v), "Horses, donkeys, mules. 1.0 = normal."),
                    new Val("health-bonus-percent", Material.GOLDEN_APPLE, "Extra health", 50, 5, 0, 500, true,
                            v -> "+" + num(v) + "%", "Max health of the mob wearing it."),
                    new Val("damage-reduction-percent", Material.SHIELD, "Protection", 25, 5, 0, 90, true,
                            v -> num(v) + "% less", "Damage the mob does not take."));
            case CustomItemsModule.SUMMON_HARNESS -> {
                List<Val> all = new ArrayList<>();   // speed, health and protection are the Flash Harness settings
                all.add(new Val("summon-seconds", Material.DRIED_KELP, "Summon time", 120, 10, 10, 1800, true,
                        v -> CustomItemsModule.clock((long) v), "Right click a block with the harness."));
                all.add(new Val("summon-cooldown-seconds", Material.CLOCK, "Summon cooldown", 1200, 60, 0, 7200, true,
                        v -> v <= 0 ? "None" : CustomItemsModule.clock((long) v), "Wait between two summons."));
                all.add(new Val("summon-uses", Material.GHAST_TEAR, "Summons per harness", 3, 1, 1, 20, true,
                        v -> num(v) + " ghasts", "Needs /smp item refresh."));
                yield all;
            }
            default -> harnessBase();
        };
    }

    private List<Val> harnessBase() {
        return List.of(
                new Val("speed-multiplier", Material.SUGAR, "Speed", 2.0, 0.25, 0.25, 10, false,
                        v -> "x" + num(v), "1.0 = normal. Only for ghasts wearing it."),
                new Val("health-bonus-percent", Material.GOLDEN_APPLE, "Extra health", 50, 5, 0, 500, true,
                        v -> "+" + num(v) + "%", "Max health of the ghast wearing it."),
                new Val("damage-reduction-percent", Material.SHIELD, "Protection", 25, 5, 0, 90, true,
                        v -> num(v) + "% less", "Damage the ghast does not take."));
    }

    private List<String> about() {
        return switch (id) {
            case CustomItemsModule.GOLDEN_HEAD -> List.of("Eat it for absorption and regeneration.", "Instant, with its own cooldown.");
            case CustomItemsModule.FLASH_SADDLE -> List.of("Faster, higher jumps, more health.", "Normal saddles are not affected.");
            case CustomItemsModule.SUMMON_HARNESS -> List.of("Flash Harness stats, and it can", "summon a ghast (limited uses).");
            default -> List.of("For happy ghasts: faster, more", "health, less damage taken.");
        };
    }

    @Override
    protected void build() {
        border();
        backButton(parent);
        CustomItemsModule mod = plugin.customItems;

        // the item itself: click to take it
        ItemStack preview = mod.create(id, 1);
        List<String> lore = new ArrayList<>();
        for (String l : about()) lore.add(Theme.c(Theme.MID, l));
        lore.add(" ");
        lore.add(Lore.left() + " " + Lore.key(true) + " " + Theme.c(Theme.DIM, "Take 1"));
        if (CustomItemsModule.GOLDEN_HEAD.equals(id)) lore.add(Lore.shift("Take 8"));
        lore.add(Theme.c(Theme.MID, "/smp item give " + id.replace('-', '_')));
        var meta = preview.getItemMeta();
        meta.lore(lore.stream().map(Theme::parse).toList());
        preview.setItemMeta(meta);
        set(10, preview, e -> {
            if (!e.isLeftClick()) return;
            int n = e.isShiftClick() && CustomItemsModule.GOLDEN_HEAD.equals(id) ? 8 : 1;
            mod.give(viewer, id, n);
            Msg.send(viewer, "Gave you " + Theme.yellow(n) + " " + Theme.green(CustomItemsModule.label(id)) + ".");
        });

        toggleButton(12, Material.LEVER, "Enabled", path() + ".enabled",
                CustomItemsModule.GOLDEN_HEAD.equals(id) ? "Off: Golden Heads can't be eaten." : "Off: the speed boost stops.");

        if (CustomItemsModule.SUMMON_HARNESS.equals(id)) {
            toggleButton(13, Material.GHAST_TEAR, "Ghast summoning", path() + ".summon-enabled",
                    "Right click a block with the harness to summon a ghast.");
        }

        List<Val> vals = values();
        for (int i = 0; i < vals.size() && i < SLOTS.length; i++) {
            Val v = vals.get(i);
            double cur = cfg().getDouble(path() + "." + v.key(), v.def());
            set(SLOTS[i], Items.of(v.icon()).name(v.label())
                    .lore(Lore.value("Value", v.fmt().apply(cur)), Theme.c(Theme.MID, v.note()), " ",
                            Lore.inc(), Lore.dec(), Lore.reset(), Lore.shift("Change by " + num(v.step() * 5))).build(), e -> {
                double now = cfg().getDouble(path() + "." + v.key(), v.def());
                double step = v.step() * (e.isShiftClick() ? 5 : 1);
                double next;
                if (e.getClick() == ClickType.MIDDLE) next = v.def();
                else if (e.isLeftClick()) next = Math.min(v.max(), now + step);
                else if (e.isRightClick()) next = Math.max(v.min(), now - step);
                else return;
                next = Math.round(next * 100) / 100.0;
                cfg().set(path() + "." + v.key(), v.whole() ? (Object) (int) Math.round(next) : (Object) next);
                save();
                refresh();
            });
        }

        {
            // these values are written on each item when it is made, so old ones need rebuilding after a change
            set(31, Items.of(Material.ANVIL).name("Update existing items")
                    .lore(Theme.c(Theme.MID, "Some values are stored on the item"),
                            Theme.c(Theme.MID, "when it is made. This rebuilds every"),
                            Theme.c(Theme.MID, "custom item in the inventories of"),
                            Theme.c(Theme.MID, "online players."),
                            Lore.open()).build(), e -> {
                int n = mod.refreshItems();
                Msg.send(viewer, "Updated " + Theme.yellow(n) + " item stack(s) to the current settings.");
            });
        }
    }
}
