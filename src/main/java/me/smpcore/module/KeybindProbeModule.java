package me.smpcore.module;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import me.smpcore.SMPCore;
import me.smpcore.util.Msg;
import me.smpcore.util.Theme;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.block.sign.SignSide;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.scheduler.BukkitTask;

/**
 * Keybinding probes. Mods like Freecam or Freelook never announce themselves to the server, but they do register
 * keybindings. A sign editor is opened for a moment on the player's screen with the text "keybind of key.xyz" on it.
 * A client that has the mod answers with the real key name (for example "Z"); a client without it answers with the
 * raw text. The answer is sent back when the sign closes, and that is compared here.
 *
 * Players who are caught are handed to {@link ModBlockerModule#flag}, so they show up in the same attempts menu.
 * The probe list lives in config.yml under mod-blocker.probes.list and can be edited with /smp modprobe.
 */
public final class KeybindProbeModule implements Listener {
    /** One keybinding that gives a mod away. */
    public record Probe(String key, String mod, boolean enabled) {}

    private static final String SEP = "\u00A6";
    /** Most mods use keys like key.modname.action, but some (FriendGuard) use plain text with spaces and slashes. */
    private static final Pattern KEY_OK = Pattern.compile("[^|\u00A6\u00A7\\p{Cntrl}]{3,120}");
    /** The client refuses to send a sign line longer than 384 characters, so stay well under it. */
    private static final int LINE_BUDGET = 300;
    private static final String PATH = "mod-blocker.probes";

    /** A scan that is waiting for the player's answer. */
    private static final class Pending {
        final Player player;
        final Block block;
        final BlockState original;
        final List<List<List<Probe>>> rounds;
        final Set<String> hits = new LinkedHashSet<>();
        final CommandSender requester;
        int round = 0;
        boolean answered = false;
        BukkitTask openTask;
        BukkitTask closeTask;
        BukkitTask timeoutTask;

        Pending(Player player, Block block, BlockState original, List<List<List<Probe>>> rounds, CommandSender requester) {
            this.player = player;
            this.block = block;
            this.original = original;
            this.rounds = rounds;
            this.requester = requester;
        }
    }

    private final SMPCore plugin;
    private final ModBlockerModule blocker;
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();

    public KeybindProbeModule(SMPCore plugin, ModBlockerModule blocker) {
        this.plugin = plugin;
        this.blocker = blocker;
    }

    // ---------------------------------------------------------------- config

    public boolean enabled() {
        return plugin.getConfig().getBoolean(PATH + ".enabled", true) && plugin.getConfig().getBoolean("mod-blocker.enabled", true);
    }

    /** Every probe in the config, including the switched-off ones. */
    public List<Probe> all() {
        List<Probe> out = new ArrayList<>();
        for (Map<?, ?> m : plugin.getConfig().getMapList(PATH + ".list")) {
            Object k = m.get("key");
            if (k == null) continue;
            String key = String.valueOf(k).trim();
            if (!KEY_OK.matcher(key).matches()) continue;
            Object n = m.get("mod");
            String mod = n == null ? key : String.valueOf(n).trim();
            if (mod.isEmpty()) mod = key;
            Object en = m.get("enabled");
            out.add(new Probe(key, mod, !(en instanceof Boolean b) || b));
        }
        return out;
    }

    private List<Probe> active() {
        List<Probe> out = new ArrayList<>();
        for (Probe p : all()) if (p.enabled()) out.add(p);
        return out;
    }

    private void saveList(List<Probe> list) {
        List<Map<String, Object>> raw = new ArrayList<>();
        for (Probe p : list) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", p.key());
            m.put("mod", p.mod());
            m.put("enabled", p.enabled());
            raw.add(m);
        }
        plugin.getConfig().set(PATH + ".list", raw);
        plugin.saveConfig();
    }

    /** Splits "key | mod name" (or "key.with.no.spaces mod name") into {key, name}; name is null when missing. */
    public static String[] parseEntry(String text) {
        String t = text == null ? "" : text.trim();
        int bar = t.indexOf('|');
        if (bar >= 0) {
            String name = t.substring(bar + 1).trim();
            return new String[] {t.substring(0, bar).trim(), name.isEmpty() ? null : name};
        }
        int sp = t.indexOf(' ');
        if (sp < 0) return new String[] {t, null};
        return new String[] {t.substring(0, sp), t.substring(sp + 1).trim()};
    }

    /** The mods that are currently scanned for, each once, in list order. */
    public List<String> mods() {
        Set<String> out = new LinkedHashSet<>();
        for (Probe p : all()) if (p.enabled()) out.add(p.mod());
        return new ArrayList<>(out);
    }

    /** Removes every probe of one mod (name matches ignoring case). @return how many were removed */
    public int removeMod(String mod) {
        List<Probe> list = all();
        int before = list.size();
        String want = mod == null ? "" : mod.trim().replace('_', ' ');
        list.removeIf(p -> p.mod().replace('_', ' ').equalsIgnoreCase(want));
        if (list.size() != before) saveList(list);
        return before - list.size();
    }

    /** @return false when the key is invalid or already in the list */
    public boolean add(String key, String mod) {
        String k = key == null ? "" : key.trim();
        if (!KEY_OK.matcher(k).matches()) return false;
        List<Probe> list = all();
        for (Probe p : list) if (p.key().equals(k)) return false;
        String name = mod == null || mod.isBlank() ? k : mod.trim();
        list.add(new Probe(k, name, true));
        saveList(list);
        return true;
    }

    /** @return false when it wasn't in the list */
    public boolean remove(String key) {
        List<Probe> list = all();
        boolean gone = list.removeIf(p -> p.key().equals(key));
        if (gone) saveList(list);
        return gone;
    }

    /** Switch one probe on or off. @return false when it wasn't in the list */
    public boolean setEnabled(String key, boolean on) {
        List<Probe> list = all();
        boolean found = false;
        for (int i = 0; i < list.size(); i++) {
            Probe p = list.get(i);
            if (p.key().equals(key)) {
                list.set(i, new Probe(p.key(), p.mod(), on));
                found = true;
            }
        }
        if (found) saveList(list);
        return found;
    }

    // ---------------------------------------------------------------- scanning

    /**
     * Scans one player. With a requester the result is sent to that person and nobody is kicked (used by /smp modprobe scan).
     * @return false when the scan could not start
     */
    public boolean scan(Player p, CommandSender requester) {
        if (!p.isOnline() || p.isDead() || pending.containsKey(p.getUniqueId())) return false;
        List<Probe> probes = active();
        if (probes.isEmpty()) return false;
        List<List<List<Probe>>> rounds = pack(probes);
        Block spot = findSpot(p);
        if (spot == null) return false;
        Pending pd = new Pending(p, spot, spot.getState(), rounds, requester);
        pending.put(p.getUniqueId(), pd);
        if (!startRound(pd)) {
            end(pd);
            return false;
        }
        long timeout = Math.max(20, plugin.getConfig().getLong(PATH + ".timeout-ticks", 100));
        pd.timeoutTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (pending.get(p.getUniqueId()) == pd) finish(pd, false);
        }, timeout);
        return true;
    }

    /** Puts the probes on up to four lines per sign, a line never longer than the client allows. */
    private static List<List<List<Probe>>> pack(List<Probe> probes) {
        List<List<List<Probe>>> rounds = new ArrayList<>();
        List<List<Probe>> sign = new ArrayList<>();
        List<Probe> line = new ArrayList<>();
        int len = 0;
        for (Probe p : probes) {
            int add = p.key().length() + SEP.length();
            if (!line.isEmpty() && len + add > LINE_BUDGET) {
                sign.add(line);
                line = new ArrayList<>();
                len = 0;
                if (sign.size() == 4) {
                    rounds.add(sign);
                    sign = new ArrayList<>();
                }
            }
            line.add(p);
            len += add;
        }
        if (!line.isEmpty()) sign.add(line);
        if (!sign.isEmpty()) rounds.add(sign);
        return rounds;
    }

    /** An empty block next to the player, so nothing that matters is ever replaced. */
    private Block findSpot(Player p) {
        org.bukkit.Location l = p.getLocation();
        World w = l.getWorld();
        if (w == null) return null;
        int x = l.getBlockX();
        int y = l.getBlockY();
        int z = l.getBlockZ();
        int[][] offsets = {{0, 1, 0}, {0, 0, 0}, {1, 1, 0}, {-1, 1, 0}, {0, 1, 1}, {0, 1, -1}, {0, 2, 0},
                {1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}};
        for (int[] o : offsets) {
            int by = y + o[1];
            if (by < w.getMinHeight() || by >= w.getMaxHeight()) continue;
            Block b = w.getBlockAt(x + o[0], by, z + o[2]);
            if (b.getType().isAir()) return b;
        }
        return null;
    }

    /** Places the sign for the current round and schedules open + close. */
    private boolean startRound(Pending pd) {
        Player p = pd.player;
        List<List<Probe>> lines = pd.rounds.get(pd.round);
        try {
            pd.block.setType(Material.OAK_SIGN, false);
            if (!(pd.block.getState() instanceof Sign sign)) return false;
            SignSide side = sign.getSide(Side.FRONT);
            for (int i = 0; i < 4; i++) {
                Component line = Component.empty();
                if (i < lines.size()) {
                    List<Probe> pl = lines.get(i);
                    for (int j = 0; j < pl.size(); j++) {
                        if (j > 0) line = line.append(Component.text(SEP));
                        line = line.append(Component.keybind(pl.get(j).key()));
                    }
                }
                side.line(i, line);
            }
            sign.update(true, false);
        } catch (Throwable t) {
            plugin.getLogger().warning("Keybind probe could not place its sign: " + t.getMessage());
            return false;
        }
        pd.answered = false;
        long openDelay = Math.max(1, plugin.getConfig().getLong(PATH + ".open-delay-ticks", 3));
        long closeDelay = Math.max(2, plugin.getConfig().getLong(PATH + ".close-delay-ticks", 6));
        pd.openTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (pending.get(p.getUniqueId()) != pd || !p.isOnline()) return;
            try {
                if (pd.block.getState() instanceof Sign s) p.openSign(s, Side.FRONT);
            } catch (Throwable t) {
                plugin.getLogger().warning("Keybind probe could not open its sign: " + t.getMessage());
                end(pd);
            }
        }, openDelay);
        pd.closeTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (pending.get(p.getUniqueId()) == pd && p.isOnline()) p.closeInventory();
        }, openDelay + closeDelay);
        return true;
    }

    /** The player's answer arrives here when the sign editor closes. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onSign(SignChangeEvent e) {
        Pending pd = pending.get(e.getPlayer().getUniqueId());
        if (pd == null || pd.answered) return;
        Block b = e.getBlock();
        if (!b.getWorld().equals(pd.block.getWorld()) || b.getX() != pd.block.getX()
                || b.getY() != pd.block.getY() || b.getZ() != pd.block.getZ()) return;
        e.setCancelled(true);
        pd.answered = true;
        List<String> answer = new ArrayList<>();
        PlainTextComponentSerializer plain = PlainTextComponentSerializer.plainText();
        for (Component c : e.lines()) answer.add(plain.serialize(c));
        // finish on the next tick, never inside the sign event
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (pending.get(pd.player.getUniqueId()) != pd) return;
            read(pd, answer);
            if (pd.round + 1 < pd.rounds.size() && pd.player.isOnline()) {
                cancel(pd.openTask);
                cancel(pd.closeTask);
                pd.original.update(true, false);
                pd.round++;
                if (startRound(pd)) return;
            }
            finish(pd, true);
        });
    }

    private void read(Pending pd, List<String> answer) {
        List<List<Probe>> lines = pd.rounds.get(pd.round);
        for (int i = 0; i < lines.size() && i < answer.size(); i++) {
            List<Probe> pl = lines.get(i);
            String[] parts = answer.get(i).split(Pattern.quote(SEP), -1);
            if (parts.length != pl.size()) continue; // answer is not in the shape we sent, can't judge this line
            for (int j = 0; j < pl.size(); j++) {
                // Not installed: the client shows the raw key text. Installed: it shows the bound key.
                if (!parts[j].equals(pl.get(j).key())) pd.hits.add(pl.get(j).mod());
            }
        }
    }

    private static void cancel(BukkitTask t) {
        if (t != null) t.cancel();
    }

    /** Stops a scan and gives the block back. @return false when it was already over */
    private boolean end(Pending pd) {
        if (!pending.remove(pd.player.getUniqueId(), pd)) return false;
        cancel(pd.openTask);
        cancel(pd.closeTask);
        cancel(pd.timeoutTask);
        try {
            pd.original.update(true, false);
        } catch (Throwable t) {
            plugin.getLogger().warning("Keybind probe could not restore its block: " + t.getMessage());
        }
        return true;
    }

    /** Ends a scan and handles the result. */
    private void finish(Pending pd, boolean answered) {
        if (!end(pd)) return;
        Player p = pd.player;
        if (!p.isOnline()) return;
        List<String> hits = new ArrayList<>(pd.hits);
        if (pd.requester != null) {
            if (!answered) Msg.send(pd.requester, Theme.orange("No answer") + " from " + Theme.yellow(Theme.esc(p.getName())) + " (sign screen blocked or lag).");
            else if (hits.isEmpty()) Msg.send(pd.requester, Theme.yellow(Theme.esc(p.getName())) + " is " + Theme.green("clean") + ".");
            else Msg.send(pd.requester, Theme.yellow(Theme.esc(p.getName())) + " has " + Theme.red(Theme.esc(String.join(", ", hits))) + ".");
            return;
        }
        if (!hits.isEmpty()) {
            blocker.flag(p, hits);
        } else if (!answered && plugin.getConfig().getBoolean(PATH + ".alert-no-response", true)) {
            for (Player a : Bukkit.getOnlinePlayers()) {
                if (a != p && a.hasPermission("smpcore.admin")) {
                    Msg.send(a, Theme.red(Theme.smallCaps("Mod Blocker")) + " " + Theme.yellow(Theme.esc(p.getName()))
                            + " did not answer the keybind scan " + Theme.c(Theme.DIM, "(sign screen blocked, or lag)"));
                }
            }
        }
    }

    /** Gives every block back, used when the plugin stops. */
    public void shutdown() {
        for (Pending pd : new ArrayList<>(pending.values())) {
            cancel(pd.openTask);
            cancel(pd.closeTask);
            cancel(pd.timeoutTask);
            try {
                pd.original.update(true, false);
            } catch (Throwable ignored) {
                // server is stopping anyway
            }
        }
        pending.clear();
    }

    // ---------------------------------------------------------------- events

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        if (!enabled() || !plugin.getConfig().getBoolean(PATH + ".scan-on-join", true)) return;
        long delay = Math.max(1, plugin.getConfig().getLong(PATH + ".join-delay-ticks", 40));
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!p.isOnline() || !enabled() || p.hasPermission(ModBlockerModule.BYPASS)) return;
            scan(p, null);
        }, delay);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Pending pd = pending.get(e.getPlayer().getUniqueId());
        if (pd != null) end(pd);
    }
}
