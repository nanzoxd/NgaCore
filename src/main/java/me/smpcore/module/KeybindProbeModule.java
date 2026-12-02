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

    /** One thing put on the sign: the key as a keybinding, or as a translation key with itself as fallback. */
    private record Seg(Probe probe, boolean lang) {}

    /** Mod keys such as key.freecam.toggle are also language keys, so they are probed both ways (a mod is caught when it
     *  registers the keybinding OR ships the language entry). Plain text keys (FriendGuard) are keybinding-only. */
    private static final Pattern LANG_KEY = Pattern.compile("[A-Za-z0-9_\\-]+(\\.[A-Za-z0-9_\\-]+)+");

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
        final List<List<List<Seg>>> rounds;
        final Set<String> hits = new LinkedHashSet<>();
        final CommandSender requester;
        int round = 0;
        int attempt = 0;
        volatile boolean answered = false;
        BukkitTask openTask;
        BukkitTask closeTask;
        BukkitTask timeoutTask;

        Pending(Player player, Block block, BlockState original, List<List<List<Seg>>> rounds, CommandSender requester) {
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
    /** Reads the sign answer from the packet when ProtocolLib is installed; null otherwise. */
    private ProbePacketHook hook;

    public KeybindProbeModule(SMPCore plugin, ModBlockerModule blocker) {
        this.plugin = plugin;
        this.blocker = blocker;
        if (Bukkit.getPluginManager().getPlugin("ProtocolLib") != null) {
            try {
                hook = new ProbePacketHook(plugin, this::onPacketAnswer);
                hook.register();
                plugin.getLogger().info("Keybind probes: ProtocolLib found, invisible sign check is available.");
            } catch (Throwable t) {
                hook = null;
                plugin.getLogger().warning("Keybind probes: ProtocolLib hook failed (" + t + "), the player has to close the sign himself.");
            }
        } else {
            plugin.getLogger().info("Keybind probes: ProtocolLib not found, the sign stays open until the player closes it. Install ProtocolLib for the invisible check.");
        }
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
        return scan(p, requester, 0);
    }

    private boolean scan(Player p, CommandSender requester, int attempt) {
        if (!p.isOnline() || p.isDead() || pending.containsKey(p.getUniqueId())) return false;
        List<Probe> probes = active();
        if (probes.isEmpty()) return false;
        List<List<List<Seg>>> rounds = pack(probes);
        Block spot = findSpot(p);
        if (spot == null) return false;
        Pending pd = new Pending(p, spot, spot.getState(), rounds, requester);
        pd.attempt = attempt;
        pending.put(p.getUniqueId(), pd);
        if (!startRound(pd)) {
            end(pd);
            return false;
        }
        long timeout = Math.max(20, plugin.getConfig().getLong(PATH + ".answer-timeout-ticks", 300));
        pd.timeoutTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (pending.get(p.getUniqueId()) == pd) finish(pd, false);
        }, timeout);
        return true;
    }

    /** Puts the probes on up to four lines per sign, a line never longer than the client allows. */
    private static List<List<List<Seg>>> pack(List<Probe> probes) {
        List<Seg> segs = new ArrayList<>();
        for (Probe p : probes) {
            segs.add(new Seg(p, false));
            if (LANG_KEY.matcher(p.key()).matches()) segs.add(new Seg(p, true));
        }
        List<List<List<Seg>>> rounds = new ArrayList<>();
        List<List<Seg>> sign = new ArrayList<>();
        List<Seg> line = new ArrayList<>();
        int len = 0;
        for (Seg g : segs) {
            int add = g.probe().key().length() + SEP.length();
            if (!line.isEmpty() && len + add > LINE_BUDGET) {
                sign.add(line);
                line = new ArrayList<>();
                len = 0;
                if (sign.size() == 4) {
                    rounds.add(sign);
                    sign = new ArrayList<>();
                }
            }
            line.add(g);
            len += add;
        }
        if (!line.isEmpty()) sign.add(line);
        if (!sign.isEmpty()) rounds.add(sign);
        return rounds;
    }

    /** A free block close to the player, preferably above the head where it is never in view. */
    private Block findSpot(Player p) {
        if (hook != null && plugin.getConfig().getBoolean(PATH + ".hidden-spot", true)) {
            Block far = findFarSpot(p);
            if (far != null) return far;
        }
        return findNearSpot(p);
    }

    private boolean freeBlock(World w, int x, int y, int z) {
        if (y < w.getMinHeight() || y >= w.getMaxHeight() || !w.isChunkLoaded(x >> 4, z >> 4)) return false;
        Block b = w.getBlockAt(x, y, z);
        return (b.getType().isAir() || b.isReplaceable()) && !(b.getState() instanceof org.bukkit.block.TileState);
    }

    /**
     * A free block more than the editing reach (4 blocks) away from the player, usually in the air above them. The client
     * closes a sign screen by itself when the sign is out of reach, so the screen is gone again after a tick and the player
     * never sees the sign or its text, but it still sends back what the sign said. Needs the packet hook to read that answer.
     */
    private Block findFarSpot(Player p) {
        org.bukkit.Location l = p.getLocation();
        World w = l.getWorld();
        if (w == null) return null;
        int x = l.getBlockX();
        int y = l.getBlockY();
        int z = l.getBlockZ();
        int d = Math.max(5, plugin.getConfig().getInt(PATH + ".hidden-distance", 7));
        int[] dys = {d, d + 1, d + 2, d + 4, d + 6, -d, -d - 1, -d - 2, -d - 4};
        for (int dy : dys) if (freeBlock(w, x, y + dy, z)) return w.getBlockAt(x, y + dy, z);
        int[][] flat = {{d, 0}, {-d, 0}, {0, d}, {0, -d}, {d, d}, {-d, -d}, {d, -d}, {-d, d}};
        for (int[] f : flat) for (int dy = 0; dy <= 3; dy++) if (freeBlock(w, x + f[0], y + dy, z + f[1])) return w.getBlockAt(x + f[0], y + dy, z + f[1]);
        return null;
    }

    private Block findNearSpot(Player p) {
        org.bukkit.Location l = p.getLocation();
        World w = l.getWorld();
        if (w == null) return null;
        int x = l.getBlockX();
        int y = l.getBlockY();
        int z = l.getBlockZ();
        int[][] offsets = {{0, 2, 0}, {0, 3, 0}, {1, 2, 0}, {-1, 2, 0}, {0, 2, 1}, {0, 2, -1},
                {0, 1, 0}, {0, 0, 0}, {1, 1, 0}, {-1, 1, 0}, {0, 1, 1}, {0, 1, -1},
                {1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, -1, 0}};
        for (int[] o : offsets) {
            int by = y + o[1];
            if (by < w.getMinHeight() || by >= w.getMaxHeight()) continue;
            Block b = w.getBlockAt(x + o[0], by, z + o[2]);
            Material t = b.getType();
            // air, water, grass, snow layers ... anything that is replaceable and holds no data (no chest, no sign)
            if ((t.isAir() || b.isReplaceable()) && !(b.getState() instanceof org.bukkit.block.TileState)) return b;
        }
        return null;
    }

    /** Places the sign for the current round and schedules open + close. */
    private boolean startRound(Pending pd) {
        Player p = pd.player;
        List<List<Seg>> lines = pd.rounds.get(pd.round);
        try {
            pd.block.setType(Material.OAK_SIGN, false);
            if (!(pd.block.getState() instanceof Sign sign)) return false;
            SignSide side = sign.getSide(Side.FRONT);
            for (int i = 0; i < 4; i++) {
                Component line = Component.empty();
                if (i < lines.size()) {
                    List<Seg> pl = lines.get(i);
                    for (int j = 0; j < pl.size(); j++) {
                        if (j > 0) line = line.append(Component.text(SEP));
                        Seg g = pl.get(j);
                        // with a fallback a vanilla client shows the key text itself, a client with the mod shows its translation
                        line = line.append(g.lang() ? Component.translatable(g.probe().key(), g.probe().key()) : Component.keybind(g.probe().key()));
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
        long openDelay = Math.max(1, plugin.getConfig().getLong(PATH + ".open-delay-ticks", 1));
        long closeDelay = Math.max(0, plugin.getConfig().getLong(PATH + ".auto-close-ticks", 3));
        pd.openTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (pending.get(p.getUniqueId()) != pd || !p.isOnline()) return;
            try {
                if (pd.block.getState() instanceof Sign s) p.openSign(s, Side.FRONT);
            } catch (Throwable t) {
                plugin.getLogger().warning("Keybind probe could not open its sign: " + t.getMessage());
                end(pd);
            }
        }, openDelay);
        // auto-close-ticks > 0 and ProtocolLib installed: the sign is taken away after that many ticks, the client closes the screen
        // by itself and sends its answer, which the packet hook reads (invisible check). Otherwise the player closes the sign himself.
        if (closeDelay > 0 && hook != null) {
            pd.closeTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (pending.get(p.getUniqueId()) != pd || !p.isOnline()) return;
                try {
                    pd.original.update(true, false);
                } catch (Throwable t) {
                    plugin.getLogger().warning("Keybind probe could not take its sign away: " + t.getMessage());
                }
            }, openDelay + closeDelay);
        }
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
        Bukkit.getScheduler().runTask(plugin, () -> processAnswer(pd, answer));
    }

    /** Called from the network thread by the packet hook. @return true when the packet was a probe answer */
    private boolean onPacketAnswer(Player p, List<String> lines) {
        Pending pd = pending.get(p.getUniqueId());
        if (pd == null || pd.answered) return false;
        pd.answered = true;
        List<String> answer = new ArrayList<>(lines);
        Bukkit.getScheduler().runTask(plugin, () -> processAnswer(pd, answer));
        return true;
    }

    private void processAnswer(Pending pd, List<String> answer) {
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
    }

    private void read(Pending pd, List<String> answer) {
        List<List<Seg>> lines = pd.rounds.get(pd.round);
        for (int i = 0; i < lines.size() && i < answer.size(); i++) {
            List<Seg> pl = lines.get(i);
            String[] parts = answer.get(i).split(Pattern.quote(SEP), -1);
            if (parts.length != pl.size()) continue; // answer is not in the shape we sent, can't judge this line
            for (int j = 0; j < pl.size(); j++) {
                // Not installed: the client shows the raw key text. Installed: it shows the bound key.
                if (!parts[j].equals(pl.get(j).probe().key())) pd.hits.add(pl.get(j).probe().mod());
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
        List<String> allowed = blocker.allowed();
        List<String> hits = new ArrayList<>();
        for (String h : pd.hits) if (!ModBlockerModule.matches(allowed, h)) hits.add(h);
        if (pd.requester != null) {
            if (!answered) Msg.send(pd.requester, Theme.orange("No answer") + " from " + Theme.yellow(Theme.esc(p.getName())) + " (sign screen blocked or lag).");
            else if (hits.isEmpty()) Msg.send(pd.requester, Theme.yellow(Theme.esc(p.getName())) + " is " + Theme.green("clean") + ".");
            else Msg.send(pd.requester, Theme.yellow(Theme.esc(p.getName())) + " has " + Theme.red(Theme.esc(String.join(", ", hits))) + ".");
            return;
        }
        if (!hits.isEmpty()) {
            blocker.flag(p, hits);
        } else if (!answered) {
            int retries = Math.max(0, plugin.getConfig().getInt(PATH + ".no-answer-retries", 0));
            if (pd.attempt < retries) {
                int next = pd.attempt + 1;
                Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    if (p.isOnline() && enabled() && !p.hasPermission(ModBlockerModule.BYPASS) && !pending.containsKey(p.getUniqueId())) {
                        scan(p, null, next);
                    }
                }, 20L);
                return;
            }
            if (plugin.getConfig().getBoolean(PATH + ".kick-no-answer", true)) {
                blocker.flag(p, List.of("Unverified client (sign check blocked)"));
                return;
            }
            if (plugin.getConfig().getBoolean(PATH + ".alert-no-response", true)) for (Player a : Bukkit.getOnlinePlayers()) {
                if (a != p && a.hasPermission("smpcore.admin")) {
                    Msg.send(a, Theme.red(Theme.smallCaps("Mod Blocker")) + " " + Theme.yellow(Theme.esc(p.getName()))
                            + " did not answer the keybind scan " + Theme.c(Theme.DIM, "(sign screen blocked, or lag)"));
                }
            }
        }
    }

    /** Gives every block back, used when the plugin stops. */
    public void shutdown() {
        if (hook != null) hook.unregister();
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
        long delay = Math.max(1, plugin.getConfig().getLong(PATH + ".join-delay-ticks", 20));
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
