package me.smpcore.module;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;

import me.smpcore.SMPCore;
import me.smpcore.util.Theme;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.io.BukkitObjectInputStream;

/**
 * Double ender chest (from LeastieEchest) with a safe size switch.
 *
 * Every player always has 54 stored slots in plugins/SMPCore/enderchests/&lt;uuid&gt;.yml. The "single" size only SHOWS
 * the first 27 of them: the other 27 are never touched, deleted or moved, and come back as soon as the size is
 * "double" again. Switching the size needs a confirmation (menu or chat) and makes a backup of every chest first.
 *
 * Items in the vanilla ender chest are moved into the new storage the first time the player opens it (backup first,
 * vanilla slots are only cleared after the new file was written and read back correctly).
 */
public final class EnderChestModule implements Listener {

    public static final int LARGE = 54;
    public static final int SMALL = 27;
    private static final String PERM = "smpcore.echest.admin";
    private static final long CONFIRM_MS = 60_000L;
    private static final UUID CONSOLE = new UUID(0L, 0L);

    private final SMPCore plugin;
    private final File dir;
    private final File backups;
    private final Map<UUID, Data> cache = new HashMap<>();
    private final Map<UUID, EcHolder> openByOwner = new HashMap<>();
    private final Map<UUID, Pending> pending = new HashMap<>();
    private final BukkitTask watcher;
    private final BukkitTask autosave;
    private final Cmd command;

    public EnderChestModule(SMPCore plugin) {
        this.plugin = plugin;
        this.dir = new File(plugin.getDataFolder(), "enderchests");
        this.backups = new File(dir, "backups");
        this.command = new Cmd();
        plugin.getServer().getCommandMap().register("smpcore", command);
        // closes chests whose block is gone or too far away
        this.watcher = Bukkit.getScheduler().runTaskTimer(plugin, this::watch, 20L, 10L);
        // open chests are written to disk every 30 seconds, so a crash loses at most that much
        this.autosave = Bukkit.getScheduler().runTaskTimer(plugin, this::saveOpen, 600L, 600L);
    }

    public void shutdown() {
        watcher.cancel();
        autosave.cancel();
        for (Player p : new ArrayList<>(Bukkit.getOnlinePlayers())) {
            InventoryHolder h = p.getOpenInventory().getTopInventory().getHolder();
            if (h instanceof EcHolder || h instanceof ConfirmHolder) p.closeInventory();   // saves
        }
        try {
            command.unregister(plugin.getServer().getCommandMap());
        } catch (Throwable ignored) {
            // not important
        }
    }

    // ------------------------------------------------------------------ settings

    private boolean enabled() {
        return plugin.getConfig().getBoolean("enderchest.enabled", true);
    }

    /** true = 54 slots visible, false = 27 slots visible (the rest stays stored). */
    public boolean isDouble() {
        return plugin.getConfig().getBoolean("enderchest.double", true);
    }

    private int visible() {
        return isDouble() ? LARGE : SMALL;
    }

    private Component title() {
        return Theme.MM.deserialize(plugin.getConfig().getString("enderchest.title", "Ender Chest"));
    }

    private void send(CommandSender to, String mm) {
        to.sendMessage(Theme.MM.deserialize(plugin.getConfig().getString("prefix", "") + mm));
    }

    // ------------------------------------------------------------------ storage

    private static final class Data {
        final ItemStack[] slots = new ItemStack[LARGE];
        boolean vanillaDone;
    }

    private File file(UUID id) {
        return new File(dir, id + ".yml");
    }

    private static ItemStack clean(ItemStack it) {
        return it == null || it.getType().isAir() ? null : it;
    }

    private static ItemStack[] readItems(String base64) {
        ItemStack[] raw = ItemStack.deserializeItemsFromBytes(Base64.getDecoder().decode(base64));
        ItemStack[] out = new ItemStack[LARGE];
        for (int i = 0; i < Math.min(raw.length, LARGE); i++) out[i] = clean(raw[i]);
        return out;
    }

    private static String writeItems(ItemStack[] slots) {
        ItemStack[] out = new ItemStack[LARGE];
        for (int i = 0; i < LARGE; i++) out[i] = slots[i] == null ? new ItemStack(Material.AIR) : slots[i];
        return Base64.getEncoder().encodeToString(ItemStack.serializeItemsAsBytes(out));
    }

    /** Loads the player's storage. A damaged file throws: it is left exactly as it is and never overwritten. */
    private Data data(UUID id) {
        Data d = cache.get(id);
        if (d != null) return d;
        d = new Data();
        File f = file(id);
        if (f.isFile()) {
            YamlConfiguration y = YamlConfiguration.loadConfiguration(f);
            String b = y.getString("items", "");
            if (!b.isEmpty()) {
                ItemStack[] arr = readItems(b);
                System.arraycopy(arr, 0, d.slots, 0, LARGE);
            }
            d.vanillaDone = y.getBoolean("vanilla-migrated", false);
        }
        cache.put(id, d);
        return d;
    }

    private void write(UUID id, Data d) throws IOException {
        YamlConfiguration y = new YamlConfiguration();
        y.set("items", writeItems(d.slots));
        y.set("vanilla-migrated", d.vanillaDone);
        y.set("saved", System.currentTimeMillis());
        dir.mkdirs();
        File tmp = new File(dir, id + ".yml.tmp");
        Files.writeString(tmp.toPath(), y.saveToString(), StandardCharsets.UTF_8);
        try {
            Files.move(tmp.toPath(), file(id).toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tmp.toPath(), file(id).toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static int hiddenStacks(ItemStack[] slots) {
        int n = 0;
        for (int i = SMALL; i < LARGE; i++) if (slots[i] != null) n++;
        return n;
    }

    // ------------------------------------------------------------------ opening

    @EventHandler(priority = EventPriority.HIGH)
    public void onInteract(PlayerInteractEvent e) {
        if (!enabled() || e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Block b = e.getClickedBlock();
        if (b == null || b.getType() != Material.ENDER_CHEST) return;
        Player p = e.getPlayer();
        EquipmentSlot hand = e.getHand();
        ItemStack held = hand == EquipmentSlot.OFF_HAND ? p.getInventory().getItemInOffHand() : p.getInventory().getItemInMainHand();
        // sneaking with something in the hand places a block as usual
        if (p.isSneaking() && !held.getType().isAir()) return;
        if (e.useInteractedBlock() == Event.Result.DENY) return;
        e.setCancelled(true);
        if (hand != EquipmentSlot.HAND) return;   // the off-hand click must not open the vanilla chest either
        open(p, p.getUniqueId(), b);
    }

    /** true while this module opens the ender chests (then /endersee must use {@link #openFor}). */
    public boolean takesOver() {
        return enabled();
    }

    /** true when the viewer has somebody else's stored chest open (staff /endersee). */
    public boolean viewingOther(Player viewer) {
        for (EcHolder h : openByOwner.values()) {
            if (h.viewer.equals(viewer.getUniqueId()) && !h.owner.equals(viewer.getUniqueId())) return true;
        }
        return false;
    }

    /** A staff member looking into a chest must not keep it open once the owner leaves. */
    @EventHandler
    public void onQuit(org.bukkit.event.player.PlayerQuitEvent e) {
        EcHolder h = openByOwner.get(e.getPlayer().getUniqueId());
        if (h == null) return;
        Player v = Bukkit.getPlayer(h.viewer);
        if (v != null && !v.equals(e.getPlayer())) v.closeInventory();
    }

    /** Opens the stored chest of owner for viewer (staff tools can use this for /endersee). */
    public void openFor(Player viewer, UUID owner) {
        open(viewer, owner, null);
    }

    private void open(Player viewer, UUID owner, Block block) {
        if (openByOwner.containsKey(owner)) {
            send(viewer, "<#FF6B81>That ender chest is already open.");
            return;
        }
        Data d;
        try {
            d = data(owner);
        } catch (Throwable t) {
            plugin.getLogger().log(Level.SEVERE, "Ender chest file of " + owner + " could not be read (left untouched)", t);
            send(viewer, "<#FF6B81>Your ender chest could not be loaded. Nothing was changed, tell an admin.");
            return;
        }
        int size = visible();
        if (!d.vanillaDone) {
            Player ownerOnline = viewer.getUniqueId().equals(owner) ? viewer : Bukkit.getPlayer(owner);
            if (ownerOnline != null) migrateVanilla(ownerOnline, owner, d, size);
        }

        EcHolder h = new EcHolder(owner, viewer.getUniqueId(), size, block);
        Inventory inv = Bukkit.createInventory(h, size, title());
        h.inv = inv;
        for (int i = 0; i < size; i++) inv.setItem(i, d.slots[i]);
        openByOwner.put(owner, h);
        viewer.openInventory(inv);
        if (viewer.getOpenInventory().getTopInventory() != inv) {   // another plugin cancelled it
            openByOwner.remove(owner, h);
            return;
        }
        sound(viewer, block, Sound.BLOCK_ENDER_CHEST_OPEN);
        int hidden = size == SMALL ? hiddenStacks(d.slots) : 0;
        if (hidden > 0) {
            send(viewer, "<#9babc7>" + hidden + " more stack" + (hidden == 1 ? " is" : "s are")
                    + " stored safely and show up again if ender chests become double.");
        }
    }

    @EventHandler
    public void onClose(InventoryCloseEvent e) {
        if (e.getInventory().getHolder() instanceof EcHolder h) {
            flush(h);
            openByOwner.remove(h.owner, h);
            if (e.getPlayer() instanceof Player p) sound(p, h.block, Sound.BLOCK_ENDER_CHEST_CLOSE);
        }
    }

    /** Copies what is in the open chest into the storage and writes it. Slots that are not shown are never touched. */
    private void flush(EcHolder h) {
        Data d = cache.get(h.owner);
        if (d == null || h.inv == null) return;
        for (int i = 0; i < h.size; i++) d.slots[i] = clean(h.inv.getItem(i));
        try {
            write(h.owner, d);
        } catch (IOException ex) {
            plugin.getLogger().log(Level.SEVERE, "Could not save ender chest of " + h.owner + " (kept in memory, will retry)", ex);
        }
    }

    private void saveOpen() {
        for (EcHolder h : new ArrayList<>(openByOwner.values())) flush(h);
    }

    private void watch() {
        for (EcHolder h : new ArrayList<>(openByOwner.values())) {
            Player v = Bukkit.getPlayer(h.viewer);
            if (v == null) continue;
            if (h.block == null) continue;
            Location bl = h.block.getLocation().add(0.5, 0.5, 0.5);
            if (h.block.getType() != Material.ENDER_CHEST || v.getWorld() != bl.getWorld()
                    || v.getLocation().distanceSquared(bl) > 64.0) v.closeInventory();
        }
    }

    private void sound(Player p, Block b, Sound s) {
        Location l = b != null ? b.getLocation().add(0.5, 0.5, 0.5) : p.getLocation();
        p.getWorld().playSound(l, s, SoundCategory.BLOCKS, 0.5f, 1.0f);
    }

    // ------------------------------------------------------------------ vanilla migration

    /**
     * Moves the items of the vanilla ender chest into the storage. Order: backup of the vanilla contents, write the
     * storage, read it back and compare, and only then empty the moved vanilla slots. Anything that does not fit (or any
     * error) stays in the vanilla chest and is tried again the next time the chest is opened.
     */
    private void migrateVanilla(Player p, UUID id, Data d, int size) {
        Inventory vanilla = p.getEnderChest();
        ItemStack[] old = vanilla.getContents();
        boolean any = false;
        for (ItemStack it : old) if (clean(it) != null) { any = true; break; }
        if (!any) {
            d.vanillaDone = true;
            try { write(id, d); } catch (IOException ex) { plugin.getLogger().log(Level.WARNING, "ender chest flag", ex); }
            return;
        }
        ItemStack[] before = d.slots.clone();
        try {
            // 1. backup of what the vanilla chest holds
            File bdir = new File(backups, "vanilla");
            bdir.mkdirs();
            YamlConfiguration by = new YamlConfiguration();
            by.set("items", writeItems(pad(old)));
            Files.writeString(new File(bdir, id + "-" + System.currentTimeMillis() + ".yml").toPath(),
                    by.saveToString(), StandardCharsets.UTF_8);

            // 2. put the items into free visible slots of the storage
            boolean[] moved = new boolean[old.length];
            int left = 0;
            for (int s = 0; s < old.length; s++) {
                ItemStack it = clean(old[s]);
                if (it == null) continue;
                int free = -1;
                for (int i = 0; i < size; i++) if (d.slots[i] == null) { free = i; break; }
                if (free < 0) { left++; continue; }
                d.slots[free] = it.clone();
                moved[s] = true;
            }
            d.vanillaDone = left == 0;
            write(id, d);

            // 3. read it back before anything is removed from the vanilla chest
            cache.remove(id);
            Data check = data(id);
            for (int i = 0; i < LARGE; i++) {
                ItemStack a = d.slots[i], c = check.slots[i];
                if (a == null ? c != null : !a.equals(c)) throw new IOException("verification failed at slot " + i);
            }
            d.vanillaDone = check.vanillaDone;
            cache.put(id, d);

            // 4. now the moved vanilla slots can be emptied
            for (int s = 0; s < moved.length; s++) if (moved[s]) vanilla.setItem(s, null);
            if (left > 0) {
                send(p, "<#FFB347>" + left + " stack" + (left == 1 ? "" : "s")
                        + " did not fit and stay in your old ender chest. Make space and open it again.");
            }
        } catch (Throwable t) {
            // nothing was removed from the vanilla chest: restore the storage as it was and try again later
            System.arraycopy(before, 0, d.slots, 0, LARGE);
            d.vanillaDone = false;
            cache.put(id, d);
            plugin.getLogger().log(Level.SEVERE, "Ender chest migration of " + p.getName() + " failed (vanilla items kept)", t);
        }
    }

    private static ItemStack[] pad(ItemStack[] in) {
        ItemStack[] out = new ItemStack[LARGE];
        System.arraycopy(in, 0, out, 0, Math.min(in.length, LARGE));
        return out;
    }

    // ------------------------------------------------------------------ size switch (confirmation)

    private record Pending(boolean toDouble, int players, int stacks, long expires) {}

    private static UUID key(CommandSender s) {
        return s instanceof Player p ? p.getUniqueId() : CONSOLE;
    }

    private void requestSize(CommandSender s, boolean toDouble) {
        if (toDouble == isDouble()) {
            send(s, "<#9babc7>Ender chests are already " + (toDouble ? "double (54 slots)." : "single (27 slots)."));
            return;
        }
        send(s, "<#9babc7>Checking the stored ender chests...");
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            int players = 0, stacks = 0;
            File[] files = dir.listFiles(f -> f.isFile() && f.getName().endsWith(".yml"));
            if (files != null) {
                for (File f : files) {
                    try {
                        String b = YamlConfiguration.loadConfiguration(f).getString("items", "");
                        if (b.isEmpty()) continue;
                        int n = hiddenStacks(readItems(b));
                        if (n > 0) { players++; stacks += n; }
                    } catch (Throwable ignored) {
                        // a damaged file is reported when its owner opens it
                    }
                }
            }
            final int pl = players, st = stacks;
            Bukkit.getScheduler().runTask(plugin, () -> {
                Pending p = new Pending(toDouble, pl, st, System.currentTimeMillis() + CONFIRM_MS);
                pending.put(key(s), p);
                promptChat(s, p);
                if (s instanceof Player pp) openConfirm(pp, p);
            });
        });
    }

    private String effect(Pending p) {
        if (p.toDouble()) {
            return p.stacks() > 0
                    ? "All items in the extra 27 slots (" + p.stacks() + " stack" + (p.stacks() == 1 ? "" : "s") + " of "
                    + p.players() + " player" + (p.players() == 1 ? "" : "s") + ") show up again."
                    : "Players get 54 slots.";
        }
        return "Players only see 27 slots. Items in the extra 27 slots (" + p.stacks() + " stack" + (p.stacks() == 1 ? "" : "s")
                + " of " + p.players() + " player" + (p.players() == 1 ? "" : "s") + ") stay stored safely and are hidden, nothing is deleted.";
    }

    private void promptChat(CommandSender s, Pending p) {
        String to = p.toDouble() ? "double (54 slots)" : "single (27 slots)";
        send(s, "<#FFB347>Switch ender chests to <#F2F4F8>" + to + "<#FFB347>?");
        s.sendMessage(Theme.MM.deserialize("<#9babc7>" + effect(p)));
        s.sendMessage(Theme.MM.deserialize("<#9babc7>A backup of every chest is made first.  "
                + "<click:run_command:/echest confirm><hover:show_text:'Switch now'><#5EEAA0><bold>[CONFIRM]</bold></hover></click>  "
                + "<click:run_command:/echest cancel><hover:show_text:'Keep the current size'><#FF6B81><bold>[CANCEL]</bold></hover></click>"
                + "  <#9babc7>(or use the menu, expires in 60s)"));
    }

    private void confirm(CommandSender s) {
        Pending p = pending.remove(key(s));
        if (p == null || p.expires() < System.currentTimeMillis()) {
            send(s, "<#FF6B81>Nothing to confirm. Use /echest size [double|single] first.");
            return;
        }
        if (p.toDouble() == isDouble()) {
            send(s, "<#9babc7>Already done.");
            return;
        }
        // 1. everybody closes their chest (this saves it)
        for (EcHolder h : new ArrayList<>(openByOwner.values())) {
            Player v = Bukkit.getPlayer(h.viewer);
            if (v != null) v.closeInventory();
            openByOwner.remove(h.owner, h);
        }
        // 2. backup of every chest; if it fails nothing is changed
        try {
            File out = new File(backups, "size-" + System.currentTimeMillis());
            out.mkdirs();
            File[] files = dir.listFiles(f -> f.isFile() && f.getName().endsWith(".yml"));
            if (files != null) {
                for (File f : files) Files.copy(f.toPath(), new File(out, f.getName()).toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            plugin.getLogger().log(Level.SEVERE, "Ender chest backup failed, size not changed", ex);
            send(s, "<#FF6B81>The backup failed, so nothing was changed. See the console.");
            return;
        }
        // 3. switch
        plugin.getConfig().set("enderchest.double", p.toDouble());
        plugin.saveConfig();
        send(s, "<#5EEAA0>Ender chests are now " + (p.toDouble() ? "double (54 slots)." : "single (27 slots)."));
        s.sendMessage(Theme.MM.deserialize("<#9babc7>" + effect(p)));
    }

    private void cancel(CommandSender s) {
        if (pending.remove(key(s)) != null) send(s, "<#9babc7>Cancelled, nothing changed.");
        else send(s, "<#9babc7>Nothing to cancel.");
    }

    // ------------------------------------------------------------------ confirmation menu

    private static final class ConfirmHolder implements InventoryHolder {
        Inventory inv;
        @Override public Inventory getInventory() { return inv; }
    }

    private ItemStack icon(Material m, String name, String... lore) {
        ItemStack it = new ItemStack(m);
        ItemMeta meta = it.getItemMeta();
        meta.displayName(Theme.MM.deserialize(name).decoration(TextDecoration.ITALIC, false));
        List<Component> l = new ArrayList<>();
        for (String s : lore) l.add(Theme.MM.deserialize(s).decoration(TextDecoration.ITALIC, false));
        meta.lore(l);
        it.setItemMeta(meta);
        return it;
    }

    private void openConfirm(Player p, Pending pend) {
        ConfirmHolder h = new ConfirmHolder();
        Inventory inv = Bukkit.createInventory(h, 27, Theme.MM.deserialize("<#FFB347>Switch ender chest size"));
        h.inv = inv;
        String to = pend.toDouble() ? "Double (54 slots)" : "Single (27 slots)";
        inv.setItem(11, icon(Material.LIME_CONCRETE, "<#5EEAA0><bold>Confirm", "<#9babc7>Switch to <#F2F4F8>" + to,
                "<#9babc7>A backup is made first."));
        inv.setItem(13, icon(Material.ENDER_CHEST, "<#F2F4F8>" + to,
                "<#9babc7>" + (pend.toDouble() ? "Hidden items show up again." : "Extra rows are hidden, never deleted."),
                "<#9babc7>Stacks in the extra rows: <#F2F4F8>" + pend.stacks(),
                "<#9babc7>Players with such items: <#F2F4F8>" + pend.players()));
        inv.setItem(15, icon(Material.RED_CONCRETE, "<#FF6B81><bold>Cancel", "<#9babc7>Keep the current size."));
        p.openInventory(inv);
    }

    @EventHandler
    public void onConfirmClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof ConfirmHolder)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p) || e.getClickedInventory() != e.getView().getTopInventory()) return;
        if (e.getRawSlot() == 11) Bukkit.getScheduler().runTask(plugin, () -> { p.closeInventory(); confirm(p); });
        else if (e.getRawSlot() == 15) Bukkit.getScheduler().runTask(plugin, () -> { p.closeInventory(); cancel(p); });
    }

    @EventHandler
    public void onConfirmDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof ConfirmHolder) e.setCancelled(true);
    }

    // ------------------------------------------------------------------ import from LeastieEchest

    private void importLeastie(CommandSender s) {
        File db = new File(plugin.getDataFolder().getParentFile(),
                plugin.getConfig().getString("enderchest.import-file", "LeastieEchest/echests.db"));
        if (!db.isFile()) {
            send(s, "<#FF6B81>No LeastieEchest database found at plugins/" + plugin.getDataFolder().getParentFile().toPath()
                    .relativize(db.toPath()).toString().replace('\\', '/'));
            return;
        }
        send(s, "<#9babc7>Importing from LeastieEchest (the original file is only copied, never changed)...");
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            Map<UUID, ItemStack[]> all = new HashMap<>();
            File copy = new File(plugin.getDataFolder(), "leastie-import.tmp.db");
            String error = null;
            try {
                Files.copy(db.toPath(), copy.toPath(), StandardCopyOption.REPLACE_EXISTING);
                Class.forName("org.sqlite.JDBC");
                try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + copy.getAbsolutePath());
                     Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery("SELECT uuid, slot, item FROM echests")) {
                    while (rs.next()) {
                        byte[] blob = rs.getBytes("item");
                        int slot = rs.getInt("slot");
                        if (blob == null || blob.length == 0 || slot < 0 || slot >= LARGE) continue;
                        UUID id;
                        try { id = UUID.fromString(rs.getString("uuid")); } catch (IllegalArgumentException ex) { continue; }
                        try (BukkitObjectInputStream in = new BukkitObjectInputStream(new ByteArrayInputStream(blob))) {
                            Object o = in.readObject();
                            if (o instanceof ItemStack it && !it.getType().isAir()) {
                                all.computeIfAbsent(id, k -> new ItemStack[LARGE])[slot] = it;
                            }
                        } catch (Exception ex) {
                            plugin.getLogger().warning("Skipped an unreadable ender chest item of " + id + ": " + ex);
                        }
                    }
                }
            } catch (Throwable t) {
                plugin.getLogger().log(Level.SEVERE, "LeastieEchest import failed", t);
                error = String.valueOf(t);
            } finally {
                copy.delete();
            }
            final String err = error;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (err != null) {
                    send(s, "<#FF6B81>Import failed, nothing was changed: " + err);
                    return;
                }
                int imported = 0, skipped = 0, failed = 0;
                for (Map.Entry<UUID, ItemStack[]> en : all.entrySet()) {
                    UUID id = en.getKey();
                    // never overwrite a chest that already exists here, and never touch an open one
                    if (file(id).exists() || openByOwner.containsKey(id)) { skipped++; continue; }
                    Data d = new Data();
                    System.arraycopy(en.getValue(), 0, d.slots, 0, LARGE);
                    try {
                        write(id, d);
                        imported++;
                    } catch (IOException ex) {
                        failed++;
                        plugin.getLogger().log(Level.SEVERE, "Could not import ender chest of " + id, ex);
                    }
                }
                send(s, "<#5EEAA0>Imported " + imported + " chest" + (imported == 1 ? "" : "s") + "<#9babc7>, skipped " + skipped
                        + " that already exist" + (failed > 0 ? ", <#FF6B81>" + failed + " failed (see console)" : "") + ".");
                send(s, "<#9babc7>Now remove LeastieEchest.jar so only one plugin opens ender chests.");
            });
        });
    }

    // ------------------------------------------------------------------ holders and command

    private static final class EcHolder implements InventoryHolder {
        final UUID owner;
        final UUID viewer;
        final int size;
        final Block block;
        Inventory inv;

        EcHolder(UUID owner, UUID viewer, int size, Block block) {
            this.owner = owner;
            this.viewer = viewer;
            this.size = size;
            this.block = block;
        }

        @Override public Inventory getInventory() { return inv; }
    }

    private final class Cmd extends org.bukkit.command.Command {
        Cmd() {
            super("echest");
            setDescription("Double ender chest settings");
            setUsage("/echest [status|size|confirm|cancel|import]");
            setPermission(PERM);
        }

        @Override
        public boolean execute(CommandSender s, String label, String[] a) {
            if (!testPermission(s)) return true;
            String sub = a.length == 0 ? "status" : a[0].toLowerCase(Locale.ROOT);
            switch (sub) {
                case "status" -> {
                    send(s, "<#9babc7>Ender chests: <#F2F4F8>" + (enabled() ? (isDouble() ? "double (54 slots)" : "single (27 slots)") : "off (vanilla)"));
                    send(s, "<#9babc7>/echest size [double|single], /echest confirm, /echest cancel, /echest import");
                }
                case "size" -> {
                    if (a.length < 2) { send(s, "<#FF6B81>/echest size [double|single]"); return true; }
                    switch (a[1].toLowerCase(Locale.ROOT)) {
                        case "double", "large", "54" -> requestSize(s, true);
                        case "single", "small", "27" -> requestSize(s, false);
                        default -> send(s, "<#FF6B81>/echest size [double|single]");
                    }
                }
                case "confirm" -> confirm(s);
                case "cancel" -> cancel(s);
                case "import" -> importLeastie(s);
                default -> send(s, "<#FF6B81>" + getUsage());
            }
            return true;
        }

        @Override
        public List<String> tabComplete(CommandSender s, String alias, String[] a) {
            if (!s.hasPermission(PERM)) return List.of();
            List<String> out = new ArrayList<>();
            if (a.length == 1) out.addAll(List.of("status", "size", "confirm", "cancel", "import"));
            else if (a.length == 2 && a[0].equalsIgnoreCase("size")) out.addAll(List.of("double", "single"));
            String last = a.length == 0 ? "" : a[a.length - 1].toLowerCase(Locale.ROOT);
            out.removeIf(x -> !x.startsWith(last));
            return out;
        }
    }
}
