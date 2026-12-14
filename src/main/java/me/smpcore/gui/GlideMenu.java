package me.smpcore.gui;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import me.smpcore.SMPCore;
import me.smpcore.module.GlideModule;
import me.smpcore.util.Items;
import me.smpcore.util.Lore;
import me.smpcore.util.Msg;
import me.smpcore.util.Theme;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;

/** Random TP glide settings, kept small: one row of switches plus a test button. The texts live in {@link Texts}. */
public final class GlideMenu extends Gui {
    private final Supplier<Gui> parent;

    public GlideMenu(SMPCore plugin, Player viewer, Supplier<Gui> parent) {
        super(plugin, viewer, 3, "Random TP Glide");
        this.parent = parent;
    }

    @Override
    protected Material accent() {
        return Material.LIGHT_BLUE_STAINED_GLASS_PANE;
    }

    private void changed() {
        save();
        plugin.glide.refresh();
        refresh();
    }

    /** Q (drop) or middle click puts a value back to its default. */
    static boolean isDrop(ClickType t) {
        return t == ClickType.DROP || t == ClickType.CONTROL_DROP || t == ClickType.MIDDLE;
    }

    @Override
    protected void build() {
        border();
        backButton(parent);
        toggle(10, Material.ELYTRA, "Glide", "enabled", "Drop from the sky and glide down.");
        number(11, Material.FEATHER, "Start height", "height", 110, 10, 20, 300, " blocks");
        cycle(12, Material.PHANTOM_MEMBRANE, "Landing", "landing.mode", GlideModule.LANDING_MODES, "SLOW_FALL");
        toggle(13, Material.IRON_BOOTS, "Double-sneak landing", "double-sneak.enabled", "Double-tap sneak to land.");
        particles(14);
        speed(20);
        toggle(24, Material.TOTEM_OF_UNDYING, "Glide on respawn", "on-respawn", "Off = respawn on the ground at a random spot.");
        toggle(15, Material.NOTE_BLOCK, "Sounds", "sounds.enabled", "All glide sounds.");
        set(16, Items.of(Material.NAME_TAG).name("Titles")
                .lore(Theme.c(Theme.DIM, "Intro titles, glint and landing title."), Lore.open()).build(),
                e -> new Texts(plugin, viewer, parent).open());
        set(22, Items.of(Material.ENDER_PEARL).name(Theme.green("Test it"))
                .lore(Theme.c(Theme.DIM, "Random spot, with glide and titles."),
                        Lore.left() + " " + Theme.c(Theme.DIM, "Test")).build(), e -> {
            viewer.closeInventory();
            plugin.randomTp.teleport(viewer, true);
        });
    }

    private boolean on(String key) {
        return cfg().getBoolean(GlideModule.BASE + key);
    }

    /** One click flips the switch. */
    private void toggle(int slot, Material icon, String label, String key, String desc) {
        boolean on = on(key);
        set(slot, Items.of(icon).name(label)
                .lore(Theme.c(Theme.DIM, desc), Lore.value("Status", on ? "On" : "Off"),
                        Lore.left() + " " + Theme.c(Theme.DIM, "Toggle")).glow(on).build(), e -> {
            cfg().set(GlideModule.BASE + key, !on);
            changed();
        });
    }

    /** Left = +step, right = -step, shift = x5, Q = default. */
    private void number(int slot, Material icon, String label, String key, int def, int step, int min, int max, String unit) {
        int v = cfg().getInt(GlideModule.BASE + key, def);
        set(slot, Items.of(icon).name(label)
                .lore(Lore.value("Now", v + unit), Lore.inc(), Lore.dec(), Lore.shift("x5"),
                        Theme.yellow("Q") + " " + Theme.c(Theme.DIM, "Reset")).build(), e -> {
            int now = cfg().getInt(GlideModule.BASE + key, def);
            int d = step * (e.isShiftClick() ? 5 : 1);
            if (isDrop(e.getClick())) now = def;
            else if (e.isLeftClick()) now += d;
            else if (e.isRightClick()) now -= d;
            else return;
            cfg().set(GlideModule.BASE + key, Math.max(min, Math.min(max, now)));
            changed();
        });
    }

    /** Top glide speed in blocks per tick: left +0.1, right -0.1, shift x5, Q = default. */
    private void speed(int slot) {
        double v = cfg().getDouble(GlideModule.BASE + "max-speed", 1.0);
        set(slot, Items.of(Material.SUGAR).name("Max speed")
                .lore(Theme.c(Theme.DIM, "Lower = slower, calmer glide."),
                        Lore.value("Now", String.format(java.util.Locale.ROOT, "%.1f (%.0f blocks/s)", v, v * 20)),
                        Lore.inc(), Lore.dec(), Lore.shift("x5"),
                        Theme.yellow("Q") + " " + Theme.c(Theme.DIM, "Reset")).build(), e -> {
            double now = cfg().getDouble(GlideModule.BASE + "max-speed", 1.0);
            double d = 0.1 * (e.isShiftClick() ? 5 : 1);
            if (isDrop(e.getClick())) now = 1.0;
            else if (e.isLeftClick()) now += d;
            else if (e.isRightClick()) now -= d;
            else return;
            cfg().set(GlideModule.BASE + "max-speed", Math.round(Math.max(0.3, Math.min(3.0, now)) * 10) / 10.0);
            changed();
        });
    }

    /** One click goes to the next option, shift-click to the previous one. */
    private void cycle(int slot, Material icon, String label, String key, List<String> options, String def) {
        String cur = cfg().getString(GlideModule.BASE + key, def);
        int i = Math.max(0, options.indexOf(cur == null ? def : cur.toUpperCase()));
        set(slot, Items.of(icon).name(label)
                .lore(Lore.value("Now", Theme.pretty(options.get(i))),
                        Lore.left() + " " + Theme.c(Theme.DIM, "Next")).build(), e -> {
            int n = options.size();
            if (e.isShiftClick()) setValue(key, options.get((i + n - 1) % n));
            else setValue(key, options.get((i + 1) % n));
            changed();
        });
    }

    /** Trail: left click switches it on or off, right click picks the next look. */
    private void particles(int slot) {
        boolean on = on("particles.enabled");
        String cur = cfg().getString(GlideModule.BASE + "particles.type", "FIREWORK");
        List<String> options = GlideModule.PARTICLES;
        int i = Math.max(0, options.indexOf(cur == null ? "FIREWORK" : cur.toUpperCase()));
        set(slot, Items.of(Material.FIREWORK_ROCKET).name("Particle trail")
                .lore(Lore.value("Status", on ? "On" : "Off"), Lore.value("Look", Theme.pretty(options.get(i))),
                        Lore.left() + " " + Theme.c(Theme.DIM, "Toggle"),
                        Lore.right() + " " + Theme.c(Theme.DIM, "Next look")).glow(on).build(), e -> {
            if (e.isRightClick()) setValue("particles.type", options.get((i + 1) % options.size()));
            else if (e.isLeftClick()) cfg().set(GlideModule.BASE + "particles.enabled", !on);
            else return;
            changed();
        });
    }

    private void setValue(String key, String value) {
        cfg().set(GlideModule.BASE + key, value);
    }

    /** The editable texts: both intro titles (Relique S2 / Started) and the landed title. */
    public static final class Texts extends Gui {
        private static final Pattern HEX = Pattern.compile("#[0-9a-fA-F]{6}");
        private final Supplier<Gui> glideParent;

        public Texts(SMPCore plugin, Player viewer, Supplier<Gui> glideParent) {
            super(plugin, viewer, 3, "Glide Titles");
            this.glideParent = glideParent;
        }

        @Override
        protected Material accent() {
            return Material.LIGHT_BLUE_STAINED_GLASS_PANE;
        }

        private Gui back() {
            return new GlideMenu(plugin, viewer, glideParent);
        }

        private void changed() {
            save();
            plugin.glide.refresh();
        }

        @Override
        protected void build() {
            border();
            backButton(this::back);
            toggle(10, Material.NAME_TAG, "Titles", "intro.enabled", "Show the titles after the launch.");
            toggle(11, Material.GLOWSTONE_DUST, "Glint", "intro.glint.enabled", "A shine sweeps over the letters.");
            text(12, Material.ENCHANTED_BOOK, "First title", "intro.title");
            text(13, Material.PAPER, "Second title", "intro.started");
            text(14, Material.LIME_DYE, "Landed title", "landing.landed-title");
            set(16, Items.of(Material.ENDER_EYE).name(Theme.green("Preview"))
                    .lore(Theme.c(Theme.DIM, "Shows the titles to you now."),
                            Lore.left() + " " + Theme.c(Theme.DIM, "Preview")).build(), e -> {
                viewer.closeInventory();
                plugin.glide.previewIntro(viewer);
            });
        }

        private void toggle(int slot, Material icon, String label, String key, String desc) {
            String path = GlideModule.BASE + key;
            boolean on = cfg().getBoolean(path);
            set(slot, Items.of(icon).name(label)
                    .lore(Theme.c(Theme.DIM, desc), Lore.value("Status", on ? "On" : "Off"),
                            Lore.left() + " " + Theme.c(Theme.DIM, "Toggle")).glow(on).build(), e -> {
                cfg().set(path, !on);
                changed();
                refresh();
            });
        }

        /** One title: left click edits the text, right click the colours, middle click goes back to the default. */
        private void text(int slot, Material icon, String label, String key) {
            String base = GlideModule.BASE + key + ".";
            String txt = cfg().getString(base + "text", "");
            List<String> cols = cfg().getStringList(base + "colors");
            StringBuilder shown = new StringBuilder();
            for (String c : cols) {
                if (!HEX.matcher(c).matches()) continue;
                if (shown.length() > 0) shown.append(Theme.c(Theme.DIM, ", "));
                shown.append(Theme.c(c, c));
            }
            set(slot, Items.of(icon).name(label)
                    .lore(Lore.value("Text", txt == null || txt.isBlank() ? "(none)" : Theme.esc(txt)),
                            Theme.c(Theme.DIM, "Colours: ") + (shown.length() == 0 ? Theme.c(Theme.DIM, "(white)") : shown.toString()),
                            Lore.left() + " " + Theme.c(Theme.DIM, "Edit text"),
                            Lore.right() + " " + Theme.c(Theme.DIM, "Edit colours"),
                            Theme.yellow("Q") + " " + Theme.c(Theme.DIM, "Reset")).build(), e -> {
                if (GlideMenu.isDrop(e.getClick())) {
                    var def = cfg().getDefaults();
                    if (def != null) {
                        cfg().set(base + "text", def.getString(base + "text"));
                        cfg().set(base + "colors", def.getStringList(base + "colors"));
                        changed();
                        refresh();
                    }
                } else if (e.isLeftClick()) {
                    Dialogs.input(viewer, label, List.of(
                            Theme.c(Theme.DIM, "Type the new text. MiniMessage works, e.g. " + Theme.esc("<bold>") + "."),
                            Theme.c(Theme.DIM, "Leave it empty to show nothing.")),
                            "Text", txt, v -> {
                                cfg().set(base + "text", v);
                                changed();
                                new Texts(plugin, viewer, glideParent).open();
                            }, () -> new Texts(plugin, viewer, glideParent).open());
                } else if (e.isRightClick()) {
                    Dialogs.input(viewer, label + " colours", List.of(
                            Theme.c(Theme.DIM, "Up to 5 hex colours, comma separated."),
                            Theme.c(Theme.DIM, "They are drawn as a gradient, e.g. #00CCFF, #8AE8FF.")),
                            "Colours", String.join(", ", cols), v -> {
                                List<String> parsed = parseColours(v);
                                if (parsed == null) {
                                    Msg.send(viewer, Theme.red("Use hex colours like #00CCFF, separated by commas."));
                                } else {
                                    cfg().set(base + "colors", parsed);
                                    changed();
                                }
                                new Texts(plugin, viewer, glideParent).open();
                            }, () -> new Texts(plugin, viewer, glideParent).open());
                }
            });
        }

        /** "00ccff, #8AE8FF" -> [#00ccff, #8AE8FF]; null if anything is not a hex colour. */
        static List<String> parseColours(String raw) {
            List<String> out = new ArrayList<>();
            for (String part : raw.split("[,\\s]+")) {
                if (part.isEmpty()) continue;
                String c = part.startsWith("#") ? part : "#" + part;
                if (!HEX.matcher(c).matches() || out.size() >= 5) return null;
                out.add(c);
            }
            return out.isEmpty() ? null : out;
        }
    }
}
