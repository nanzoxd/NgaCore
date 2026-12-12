package me.smpcore.module;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import me.smpcore.SMPCore;
import me.smpcore.util.Msg;
import me.smpcore.util.Theme;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRegisterChannelEvent;

/**
 * Mod Blocker. Client mods announce themselves through plugin channels ("wurst:init", "xaerominimap:main" ...). The part before
 * the colon is the mod's real identifier and it does not change when a player renames the jar or the mod, so that is what is
 * matched (ignoring case and - _ spaces). The client brand is compared as well.
 * Players who get turned away are remembered in modblocker.yml for the attempts menu.
 */
public final class ModBlockerModule implements Listener {
    public static final String BYPASS = "smpcore.modblocker.bypass";

    /** One player who tried to join with blocked mods. */
    public record Attempt(UUID uuid, String name, List<String> mods, String brand, long last, int count) {}

    private static final Set<String> ALWAYS_OK = Set.of("minecraft", "paper", "bukkit", "spigot", "bungeecord", "velocity");

    private final SMPCore plugin;
    private final File file;
    private final Map<UUID, Attempt> attempts = new LinkedHashMap<>();
    private final Set<UUID> turnedAway = ConcurrentHashMap.newKeySet();
    /** Channels registered by a player since their last check was queued, so a burst of registrations costs one check. */
    private final Map<UUID, Set<String>> queuedChannels = new ConcurrentHashMap<>();
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9]");

    public ModBlockerModule(SMPCore plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "modblocker.yml");
        load();
    }

    // ---------------------------------------------------------------- storage

    public synchronized void load() {
        attempts.clear();
        if (!file.exists()) return;
        YamlConfiguration y = me.smpcore.util.DataFile.load(file, plugin.getLogger());
        ConfigurationSection s = y.getConfigurationSection("attempts");
        if (s == null) return;
        for (String k : s.getKeys(false)) {
            ConfigurationSection a = s.getConfigurationSection(k);
            if (a == null) continue;
            try {
                UUID id = UUID.fromString(k);
                attempts.put(id, new Attempt(id, a.getString("name", "?"), new ArrayList<>(a.getStringList("mods")),
                        a.getString("brand", ""), a.getLong("last"), a.getInt("count", 1)));
            } catch (IllegalArgumentException ignored) {
                // broken uuid, skip
            }
        }
    }

    private synchronized void save() {
        YamlConfiguration y = new YamlConfiguration();
        for (Attempt a : attempts.values()) {
            String p = "attempts." + a.uuid();
            y.set(p + ".name", a.name());
            y.set(p + ".mods", a.mods());
            y.set(p + ".brand", a.brand());
            y.set(p + ".last", a.last());
            y.set(p + ".count", a.count());
        }
        try {
            me.smpcore.util.DataFile.save(y, file);
        } catch (IOException ex) {
            plugin.getLogger().warning("Could not save modblocker.yml: " + ex.getMessage());
        }
    }

    // ---------------------------------------------------------------- blocked list (config.yml)

    public boolean enabled() {
        return plugin.getConfig().getBoolean("mod-blocker.enabled", true);
    }

    public List<String> blocked() {
        List<String> out = new ArrayList<>(plugin.getConfig().getStringList("mod-blocker.blocked"));
        out.sort(String.CASE_INSENSITIVE_ORDER);
        return out;
    }

    /** Mods that are never blocked, e.g. Replay Mod and Flashback (mod-blocker.allowed-mods). */
    public List<String> allowed() {
        return plugin.getConfig().getStringList("mod-blocker.allowed-mods");
    }

    /** True when the name (or channel) matches an entry of the list, ignoring case and - _ spaces. */
    public static boolean matches(List<String> list, String name) {
        String n = norm(name);
        if (n.isEmpty()) return false;
        for (String a : list) {
            String na = norm(a.contains(":") ? a.substring(0, a.indexOf(':')) : a);
            if (!na.isEmpty() && (n.equals(na) || (na.length() >= 5 && n.startsWith(na)))) return true;
        }
        return false;
    }

    private static String norm(String s) {
        return s == null ? "" : NON_ALNUM.matcher(s.toLowerCase(Locale.ROOT)).replaceAll("");
    }

    /** @return false when it was empty or already blocked */
    public boolean add(String id) {
        String v = id == null ? "" : id.trim().toLowerCase(Locale.ROOT).replace(' ', '-');
        if (norm(v).isEmpty() || ALWAYS_OK.contains(v)) return false;
        List<String> list = new ArrayList<>(plugin.getConfig().getStringList("mod-blocker.blocked"));
        for (String s : list) if (norm(s).equals(norm(v)) && s.contains(":") == v.contains(":")) return false;
        list.add(v);
        plugin.getConfig().set("mod-blocker.blocked", list);
        plugin.saveConfig();
        // someone who is online right now with that mod is caught immediately
        for (Player p : Bukkit.getOnlinePlayers()) check(p, null);
        return true;
    }

    /** @return false when it wasn't in the list */
    public boolean remove(String id) {
        List<String> list = new ArrayList<>(plugin.getConfig().getStringList("mod-blocker.blocked"));
        boolean gone = list.removeIf(s -> s.equalsIgnoreCase(id));
        if (gone) {
            plugin.getConfig().set("mod-blocker.blocked", list);
            plugin.saveConfig();
        }
        return gone;
    }

    // ---------------------------------------------------------------- attempts

    public synchronized List<Attempt> attempts() {
        List<Attempt> out = new ArrayList<>(attempts.values());
        out.sort(Comparator.comparingLong(Attempt::last).reversed());
        return out;
    }

    public synchronized Attempt attempt(UUID id) {
        return attempts.get(id);
    }

    public synchronized void clear(UUID id) {
        if (attempts.remove(id) != null) save();
    }

    public synchronized void clearAll() {
        attempts.clear();
        save();
    }

    private synchronized void record(Player p, List<String> mods, String brand) {
        Attempt old = attempts.get(p.getUniqueId());
        Set<String> all = new LinkedHashSet<>();
        if (old != null) all.addAll(old.mods());
        all.addAll(mods);
        attempts.put(p.getUniqueId(), new Attempt(p.getUniqueId(), p.getName(), new ArrayList<>(all), brand == null ? "" : brand,
                System.currentTimeMillis(), old == null ? 1 : old.count() + 1));
        save();
    }

    // ---------------------------------------------------------------- detection

    /** The blocked entries this set of plugin channels (and the client brand) trips. */
    public List<String> findBlocked(Collection<String> channels, String brand) {
        Set<String> hits = new LinkedHashSet<>();
        boolean useBrand = plugin.getConfig().getBoolean("mod-blocker.check-brand", true);
        List<String> okList = allowed();
        for (String b : blocked()) {
            String nb = norm(b);
            if (nb.isEmpty() || matches(okList, b)) continue;
            boolean full = b.contains(":");
            for (String ch : channels) {
                String ns = ch.contains(":") ? ch.substring(0, ch.indexOf(':')) : ch;
                if (ALWAYS_OK.contains(ns.toLowerCase(Locale.ROOT)) || matches(okList, ns)) continue;
                String nns = norm(ns);
                boolean hit = full ? norm(ch).equals(nb)
                        : nns.equals(nb) || norm(ch).equals(nb) || (nb.length() >= 5 && nns.startsWith(nb));
                if (hit) {
                    hits.add(b);
                    break;
                }
            }
            if (!full && useBrand && brand != null && nb.length() >= 3 && norm(brand).contains(nb)) hits.add(b);
        }
        return new ArrayList<>(hits);
    }

    private void check(Player p, Collection<String> extraChannels) {
        if (!enabled() || !p.isOnline() || p.hasPermission(BYPASS) || turnedAway.contains(p.getUniqueId())) return;
        Set<String> channels = new LinkedHashSet<>(p.getListeningPluginChannels());
        if (extraChannels != null) channels.addAll(extraChannels);
        String brand = null;
        try {
            brand = p.getClientBrandName();
        } catch (Throwable ignored) {
            // older API
        }
        List<String> hits = findBlocked(channels, brand);
        if (!hits.isEmpty()) turnAway(p, hits, brand);
    }

    private void turnAway(Player p, List<String> mods, String brand) {
        turnAway(p, mods, brand, true, false);
    }

    private void turnAway(Player p, List<String> mods, String brand, boolean kick, boolean noAnswer) {
        if (kick && !turnedAway.add(p.getUniqueId())) return;
        record(p, mods, brand);
        plugin.getLogger().info(p.getName() + (kick ? " was turned away" : " was flagged") + ": blocked mods " + String.join(", ", mods));
        if (plugin.getConfig().getBoolean("mod-blocker.notify-staff", true)) {
            for (Player a : Bukkit.getOnlinePlayers()) {
                if (a != p && a.hasPermission("smpcore.admin")) {
                    Msg.send(a, Theme.red(Theme.smallCaps("Mod Blocker")) + " " + Theme.yellow(Theme.esc(p.getName()))
                            + (noAnswer ? " failed the sign check: " : kick ? " tried to join with " : " is using ")
                            + Theme.red(Theme.esc(String.join(", ", pretty(mods)))));
                }
            }
        }
        if (kick) p.kick(noAnswer ? screenNoAnswer(p) : screen(p, mods));
    }

    /** Called by the keybinding probes: the player has these mods. Kicks unless mod-blocker.probes.kick is false. */
    public void flag(Player p, List<String> mods) {
        if (mods.isEmpty() || !p.isOnline() || p.hasPermission(BYPASS)) return;
        String brand = null;
        try {
            brand = p.getClientBrandName();
        } catch (Throwable ignored) {
            // older API
        }
        turnAway(p, mods, brand, plugin.getConfig().getBoolean("mod-blocker.probes.kick", true), false);
    }

    /** Called by the keybinding probes: the client never gave a usable answer (mod-blocker.probes.kick-no-answer). */
    public void flagNoAnswer(Player p) {
        if (!p.isOnline() || p.hasPermission(BYPASS)) return;
        String brand = null;
        try {
            brand = p.getClientBrandName();
        } catch (Throwable ignored) {
            // older API
        }
        turnAway(p, List.of("Unverified client (sign check)"), brand, true, true);
    }

    /** Shows the kick screen in chat, for a player with a mod and for one who never answered the sign check. Nobody is kicked. */
    public void preview(CommandSender to) {
        Player who = to instanceof Player pl ? pl : null;
        Component line = Component.text("───────── kick screen preview ─────────", NamedTextColor.DARK_GRAY);
        to.sendMessage(Component.empty());
        to.sendMessage(line);
        to.sendMessage(Component.text("Player with a blocked mod:", NamedTextColor.GRAY));
        to.sendMessage(screen(who, List.of("Freecam")));
        to.sendMessage(Component.empty());
        to.sendMessage(Component.text("Player who never answered the sign check:", NamedTextColor.GRAY));
        to.sendMessage(screenNoAnswer(who));
        to.sendMessage(line);
        to.sendMessage(Component.empty());
    }

    /** "meteor-client" or "wurst:init" -> "Meteor Client" / "Wurst". Names that already have capitals are left alone. */
    public static String pretty(String s) {
        if (s == null) return "";
        String n = s.contains(":") ? s.substring(0, s.indexOf(':')) : s;
        n = n.trim();
        if (n.isEmpty() || n.chars().anyMatch(Character::isUpperCase)) return n;
        StringBuilder out = new StringBuilder();
        for (String w : n.split("[-_\\s]+")) {
            if (w.isEmpty()) continue;
            if (out.length() > 0) out.append(' ');
            out.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1));
        }
        return out.toString();
    }

    private static List<String> pretty(List<String> mods) {
        List<String> out = new ArrayList<>();
        for (String m : mods) {
            String v = pretty(m);
            if (!v.isEmpty() && !out.contains(v)) out.add(v);
        }
        return out;
    }

    /** Same look as FreecamGuard's screen: red heading, then "You are using <mod>". */
    private static final List<String> DEFAULT_SCREEN = List.of(
            "<bold><#FF1919>\u2716 Disallowed Mod Detected</#FF1919></bold>",
            " ",
            "<gray>You are using <bold><#FF1919><mods></#FF1919></bold><gray>.",
            "<gray>This is <#FF1919>not allowed</#FF1919><gray> on this server.",
            "<gray>Remove it and rejoin to play.");

    private static final List<String> DEFAULT_SCREEN_NO_ANSWER = List.of(
            "<bold><#FF1919>\u2716 Anti-Cheat Check Failed</#FF1919></bold>",
            " ",
            "<gray>You did not close the verification sign.",
            "<gray>Please <bold><white>rejoin</white></bold><gray> and <white>close the sign</white><gray> that pops up.",
            "<gray>Do not ignore it \u2014 it is required to play here.");

    public Component screen(Player p, List<String> mods) {
        return build(p, pretty(mods), "mod-blocker.screen", DEFAULT_SCREEN);
    }

    /** Kick screen for a client that never answered the sign check. */
    public Component screenNoAnswer(Player p) {
        return build(p, List.of(), "mod-blocker.screen-no-response", DEFAULT_SCREEN_NO_ANSWER);
    }

    private Component build(Player p, List<String> mods, String path, List<String> fallback) {
        TagResolver r = TagResolver.resolver(
                Placeholder.unparsed("player", p == null ? "" : p.getName()),
                Placeholder.unparsed("mods", String.join(", ", mods)),
                Placeholder.unparsed("mod", String.join(", ", mods)),
                Placeholder.unparsed("appeal", plugin.getConfig().getString("tempban.appeal", "")));
        List<String> src = plugin.getConfig().getStringList(path);
        if (src.isEmpty()) src = fallback;
        List<Component> lines = new ArrayList<>();
        for (String l : src) lines.add(Theme.MM.deserialize(l, r));
        return Component.join(JoinConfiguration.newlines(), lines);
    }

    @EventHandler
    public void onRegister(PlayerRegisterChannelEvent e) {
        Player p = e.getPlayer();
        UUID id = p.getUniqueId();
        Set<String> fresh = ConcurrentHashMap.newKeySet();
        Set<String> set = queuedChannels.putIfAbsent(id, fresh);
        if (set != null) {
            // a check is already queued for this tick: just hand it the extra channel
            set.add(e.getChannel());
            return;
        }
        fresh.add(e.getChannel());
        Bukkit.getScheduler().runTask(plugin, () -> {
            Set<String> channels = queuedChannels.remove(id);
            check(p, channels);
        });
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        turnedAway.remove(p.getUniqueId());
        long delay = Math.max(1, plugin.getConfig().getLong("mod-blocker.check-delay-ticks", 40));
        Bukkit.getScheduler().runTaskLater(plugin, () -> check(p, null), delay);
    }

    /** Turned-away players leave silently. Runs after the chat module has set its own leave message. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent e) {
        queuedChannels.remove(e.getPlayer().getUniqueId());
        if (turnedAway.remove(e.getPlayer().getUniqueId())) e.quitMessage(null);
    }
}
