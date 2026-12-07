package me.smpcore.module;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import me.smpcore.SMPCore;
import me.smpcore.util.Msg;
import me.smpcore.util.Theme;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.scheduler.BukkitTask;

/**
 * Keybinding probes (PacketEvents). Mods like Freecam or Freelook never announce themselves to the server, but they
 * ship language entries and keybindings. A fake sign editor is opened on the player's client with packets only, the
 * client answers with what the sign says, and that answer is read straight from the UPDATE_SIGN packet (FreecamGuard
 * does the same). A client with the mod shows the translated key name, a vanilla client shows the short fallback.
 *
 * Everything goes on ONE sign (a second one only when there are very many plain-text probes). The sign is closed again
 * by itself after a tick or two, so the player normally never sees it. If the client does not answer to that, the sign
 * is shown once for real and the player has to close it (like FreecamGuard).
 *
 * Players who are caught are handed to {@link ModBlockerModule#flag}, so they show up in the same attempts menu and
 * get the kick screen that names the blocked mod. The probe list lives in config.yml under mod-blocker.probes.list
 * and can be edited with /smp modprobe.
 */
public final class KeybindProbeModule implements Listener {
    /** One keybinding that gives a mod away. */
    public record Probe(String key, String mod, boolean enabled) {}

    /** One thing put on the sign: a translation key (answer = fallback token) or a keybinding (answer = raw key text). */
    private record Seg(Probe probe, boolean lang) {
        String expected() {
            return lang ? TOKEN : probe.key();
        }

        /**
         * True when the client's answer shows that it knows this key. A client without the mod shows the fallback token, or,
         * when it is too old for translation fallbacks (before 1.19.4), the raw key itself. Both mean "no mod". A blank answer
         * can't be judged. Anything else is a translated name or a bound key, which only exists with the mod.
         */
        boolean gives(String got) {
            if (got == null || got.isEmpty()) return false;
            return lang ? !got.equals(TOKEN) && !got.equals(probe.key()) : !got.equals(probe.key());
        }

        /** How many characters the client sends back for this segment. */
        int answerLen() {
            return expected().length() + SEP.length();
        }
    }

    /** Mod keys such as key.freecam.toggle are language keys too, so they are probed as translations with a one
     *  character fallback. Plain text keys (FriendGuard) can only be probed as keybindings. */
    private static final Pattern LANG_KEY = Pattern.compile("[A-Za-z0-9_\\-]+(\\.[A-Za-z0-9_\\-]+)+");

    /** What a client without the mod shows for a translation key. Any other answer means the key exists on that client. */
    private static final String TOKEN = "~";
    private static final String SEP = "\u00A6";
    /** Most mods use keys like key.modname.action, but some (FriendGuard) use plain text with spaces and slashes. */
    private static final Pattern KEY_OK = Pattern.compile("[^|\u00A6\u00A7\\p{Cntrl}]{3,120}");
    /** The client refuses to send a sign line longer than 384 characters, so stay well under it. */
    private static final int LINE_BUDGET = 300;
    private static final String PATH = "mod-blocker.probes";

    /** A scan that is waiting for the player's answer. */
    private static final class Pending {
        final Player player;
        final World world;
        final int x, y, z;
        final List<List<List<Seg>>> rounds;
        final Set<String> hits = new LinkedHashSet<>();
        final CommandSender requester;
        final AtomicBoolean awaiting = new AtomicBoolean(false);
        int round = 0;
        int attempt = 0;
        boolean legacy;         // client older than 1.19.4: no translation fallback, checked with keybindings only
        int valid = 0;          // rounds the client answered in the shape we sent
        boolean visible = false; // true once the sign had to be shown for real
        BukkitTask closeTask;
        BukkitTask stageTask;

        Pending(Player player, Block block, List<List<List<Seg>>> rounds, CommandSender requester) {
            this.player = player;
            this.world = block.getWorld();
            this.x = block.getX();
            this.y = block.getY();
            this.z = block.getZ();
            this.rounds = rounds;
            this.requester = requester;
        }
    }

    private final SMPCore plugin;
    private final ModBlockerModule blocker;
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();
    /** Sends the fake sign and reads the answer; null when PacketEvents is not installed. */
    private ProbePackets packets;

    public KeybindProbeModule(SMPCore plugin, ModBlockerModule blocker) {
        this.plugin = plugin;
        this.blocker = blocker;
        if (Bukkit.getPluginManager().getPlugin("packetevents") != null) {
            try {
                packets = new ProbePackets(plugin, new ProbePackets.Handler() {
                    @Override public boolean pending(UUID id) {
                        return pending.containsKey(id);
                    }

                    @Override public boolean onAnswer(UUID id, int x, int y, int z, String[] lines) {
                        return onPacketAnswer(id, x, y, z, lines);
                    }
                });
                packets.register();
                plugin.getLogger().info("Keybind probes: PacketEvents found, instant sign check is on.");
            } catch (Throwable t) {
                packets = null;
                plugin.getLogger().warning("Keybind probes: PacketEvents hook failed (" + t + "), the sign check is OFF.");
            }
        } else {
            plugin.getLogger().warning("Keybind probes: PacketEvents is not installed, the sign check is OFF. Install the PacketEvents plugin.");
        }
    }

    /** True when the sign check can run (PacketEvents is loaded). */
    public boolean available() {
        return packets != null;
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
        if (packets == null || !p.isOnline() || p.isDead() || pending.containsKey(p.getUniqueId())) return false;
        List<Probe> probes = active();
        if (probes.isEmpty()) return false;
        boolean legacy = packets.legacyClient(p);
        if (legacy && "skip".equalsIgnoreCase(plugin.getConfig().getString(PATH + ".legacy-clients.mode", "keybind-only"))) return false;
        Block spot = findSpot(p);
        if (spot == null) return false;
        Pending pd = new Pending(p, spot, pack(probes, legacy), requester);
        pd.legacy = legacy;
        pd.attempt = attempt;
        pending.put(p.getUniqueId(), pd);
        sendRound(pd);
        return pending.get(p.getUniqueId()) == pd;
    }

    /** Puts the probes on up to four lines per sign, a client answer line never longer than the client allows. */
    private List<List<List<Seg>>> pack(List<Probe> probes, boolean legacy) {
        boolean both = plugin.getConfig().getBoolean(PATH + ".keybind-form", true);
        List<Seg> segs = new ArrayList<>();
        for (Probe p : probes) {
            if (legacy) {
                // old clients: keybinding form only, a vanilla client answers with the raw key
                segs.add(new Seg(p, false));
            } else if (LANG_KEY.matcher(p.key()).matches()) {
                segs.add(new Seg(p, true));
                if (both) segs.add(new Seg(p, false));
            } else {
                segs.add(new Seg(p, false));
            }
        }
        List<List<List<Seg>>> rounds = new ArrayList<>();
        List<List<Seg>> sign = new ArrayList<>();
        List<Seg> line = new ArrayList<>();
        int len = 0;
        for (Seg g : segs) {
            int add = g.answerLen();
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

    /** A block close to the player, in reach of the sign editor, preferably above the head. Only used as a place for the fake sign. */
    private Block findSpot(Player p) {
        org.bukkit.Location l = p.getLocation();
        World w = l.getWorld();
        if (w == null) return null;
        int x = l.getBlockX();
        int y = l.getBlockY();
        int z = l.getBlockZ();
        int[][] offsets = {{0, 3, 0}, {0, 4, 0}, {0, 2, 0}, {1, 3, 0}, {-1, 3, 0}, {0, 3, 1}, {0, 3, -1}, {0, -2, 0}, {0, 1, 0}};
        for (int[] o : offsets) {
            int by = y + o[1];
            if (by < w.getMinHeight() || by >= w.getMaxHeight() || !w.isChunkLoaded((x + o[0]) >> 4, (z + o[2]) >> 4)) continue;
            Block b = w.getBlockAt(x + o[0], by, z + o[2]);
            // a chest or sign here would lose its data on the client when the real block is sent back
            if (!(b.getState() instanceof org.bukkit.block.TileState)) return b;
        }
        return null;
    }

    /** Sends the fake sign for the current round and schedules the auto close or the give-up timer. */
    private void sendRound(Pending pd) {
        Player p = pd.player;
        cancel(pd.closeTask);
        cancel(pd.stageTask);
        List<List<ProbePackets.Part>> lines = new ArrayList<>();
        for (List<Seg> l : pd.rounds.get(pd.round)) {
            List<ProbePackets.Part> parts = new ArrayList<>();
            for (Seg g : l) parts.add(new ProbePackets.Part(g.probe().key(), g.lang()));
            lines.add(parts);
        }
        pd.awaiting.set(true);
        try {
            packets.open(p, pd.x, pd.y, pd.z, lines, TOKEN, SEP);
        } catch (Throwable t) {
            plugin.getLogger().warning("Keybind probe could not send its sign: " + t);
            end(pd);
            return;
        }
        long autoClose = Math.max(0, plugin.getConfig().getLong(PATH + ".auto-close-ticks", 2));
        if (autoClose > 0 && !pd.visible) {
            // The real block goes back after a tick or two. The client sees its sign disappear, closes the editor by itself
            // and sends the answer, so the player never has to touch it.
            pd.closeTask = Bukkit.getScheduler().runTaskLater(plugin, () -> restoreBlock(pd), autoClose);
            long wait = Math.max(5, plugin.getConfig().getLong(PATH + ".auto-close-wait-ticks", 20));
            pd.stageTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (pending.get(p.getUniqueId()) != pd || !pd.awaiting.get()) return;
                showVisible(pd);
            }, autoClose + wait);
        } else {
            long timeout = Math.max(20, plugin.getConfig().getLong(PATH + ".answer-timeout-ticks", 300));
            pd.stageTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (pending.get(p.getUniqueId()) == pd) finish(pd, false);
            }, timeout);
        }
    }

    /** The client did not answer the invisible check: show the sign for real and wait for the player to close it. */
    private void showVisible(Pending pd) {
        if (!pd.player.isOnline()) {
            end(pd);
            return;
        }
        pd.visible = true;
        restoreBlock(pd);
        String msg = plugin.getConfig().getString(PATH + ".visible-message", "<gray>Close the verification sign to continue.");
        if (msg != null && !msg.isBlank() && pd.requester == null) pd.player.sendMessage(Theme.MM.deserialize(msg));
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (pending.get(pd.player.getUniqueId()) == pd && pd.player.isOnline()) sendRound(pd);
        }, 1L);
    }

    /** Sends the real block back to the player so the fake sign disappears. Main thread only. */
    private void restoreBlock(Pending pd) {
        Player p = pd.player;
        if (!p.isOnline()) return;
        try {
            Block b = pd.world.getBlockAt(pd.x, pd.y, pd.z);
            p.sendBlockChange(b.getLocation(), b.getBlockData());
        } catch (Throwable t) {
            plugin.getLogger().warning("Keybind probe could not restore its block: " + t.getMessage());
        }
    }

    /** Called from the network thread by the packet listener. @return true when the packet was a probe answer */
    private boolean onPacketAnswer(UUID id, int x, int y, int z, String[] lines) {
        Pending pd = pending.get(id);
        if (pd == null || pd.x != x || pd.y != y || pd.z != z) return false;
        // a second packet for the same sign (or a late one) is swallowed, it is ours
        if (!pd.awaiting.compareAndSet(true, false)) return true;
        List<String> answer = lines == null ? List.of() : new ArrayList<>(Arrays.asList(lines));
        Bukkit.getScheduler().runTask(plugin, () -> processAnswer(pd, answer));
        return true;
    }

    private void processAnswer(Pending pd, List<String> answer) {
        if (pending.get(pd.player.getUniqueId()) != pd) return;
        cancel(pd.closeTask);
        cancel(pd.stageTask);
        if (read(pd, answer)) pd.valid++;
        restoreBlock(pd);
        // anything caught: no need to ask the rest, act now
        if (pd.hits.isEmpty() && pd.round + 1 < pd.rounds.size() && pd.player.isOnline()) {
            pd.round++;
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (pending.get(pd.player.getUniqueId()) == pd && pd.player.isOnline()) sendRound(pd);
            }, 1L);
            return;
        }
        finish(pd, true);
    }

    /** @return false when the answer did not have the shape we sent (blank or changed by hand) */
    private boolean read(Pending pd, List<String> answer) {
        List<List<Seg>> lines = pd.rounds.get(pd.round);
        boolean shaped = false;
        for (int i = 0; i < lines.size() && i < answer.size(); i++) {
            List<Seg> pl = lines.get(i);
            String[] parts = answer.get(i).split(Pattern.quote(SEP), -1);
            if (parts.length != pl.size()) continue; // answer is not in the shape we sent, can't judge this line
            shaped = true;
            for (int j = 0; j < pl.size(); j++) {
                if (pl.get(j).gives(parts[j])) pd.hits.add(pl.get(j).probe().mod());
            }
        }
        return shaped;
    }

    private static void cancel(BukkitTask t) {
        if (t != null) t.cancel();
    }

    /** Stops a scan and gives the block back. @return false when it was already over */
    private boolean end(Pending pd) {
        if (!pending.remove(pd.player.getUniqueId(), pd)) return false;
        cancel(pd.closeTask);
        cancel(pd.stageTask);
        restoreBlock(pd);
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
        boolean silent = !answered || pd.valid == 0;
        if (pd.requester != null) {
            if (!hits.isEmpty()) Msg.send(pd.requester, Theme.yellow(Theme.esc(p.getName())) + " has " + Theme.red(Theme.esc(String.join(", ", hits))) + ".");
            else if (silent) Msg.send(pd.requester, Theme.orange("No valid answer") + " from " + Theme.yellow(Theme.esc(p.getName())) + " (sign screen blocked, closed by hand or lag).");
            else Msg.send(pd.requester, Theme.yellow(Theme.esc(p.getName())) + " is " + Theme.green("clean") + ".");
            return;
        }
        if (!hits.isEmpty()) {
            blocker.flag(p, hits);
            return;
        }
        if (!silent) return;
        if (pd.legacy) {
            // an old client (1.16 and the like) that doesn't answer is not a cheater: never kicked, no staff alert
            plugin.getLogger().fine(p.getName() + " (legacy client) did not answer the sign check, ignored.");
            return;
        }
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
        if (plugin.getConfig().getBoolean(PATH + ".kick-no-answer", false)) {
            blocker.flagNoAnswer(p);
            return;
        }
        if (plugin.getConfig().getBoolean(PATH + ".alert-no-response", true)) for (Player a : Bukkit.getOnlinePlayers()) {
            if (a != p && a.hasPermission("smpcore.admin")) {
                Msg.send(a, Theme.red(Theme.smallCaps("Mod Blocker")) + " " + Theme.yellow(Theme.esc(p.getName()))
                        + " did not answer the sign check " + Theme.c(Theme.DIM, "(sign screen blocked, or lag)"));
            }
        }
    }

    /** Gives every block back, used when the plugin stops. */
    public void shutdown() {
        if (packets != null) packets.unregister();
        for (Pending pd : new ArrayList<>(pending.values())) {
            cancel(pd.closeTask);
            cancel(pd.stageTask);
            try {
                restoreBlock(pd);
            } catch (Throwable ignored) {
                // server is stopping anyway
            }
        }
        pending.clear();
    }

    // ---------------------------------------------------------------- events

    /** Bedrock players (Geyser / Floodgate) have no sign editor to answer with. */
    private boolean isBedrock(Player p) {
        return plugin.getConfig().getBoolean(PATH + ".skip-bedrock", true) && p.getUniqueId().getMostSignificantBits() == 0L;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        if (!enabled() || packets == null || !plugin.getConfig().getBoolean(PATH + ".scan-on-join", true)) return;
        long delay = Math.max(1, plugin.getConfig().getLong(PATH + ".join-delay-ticks", 20));
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!p.isOnline() || !enabled() || p.hasPermission(ModBlockerModule.BYPASS) || isBedrock(p)) return;
            scan(p, null);
        }, delay);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Pending pd = pending.remove(e.getPlayer().getUniqueId());
        if (pd != null) {
            cancel(pd.closeTask);
            cancel(pd.stageTask);
        }
    }
}
