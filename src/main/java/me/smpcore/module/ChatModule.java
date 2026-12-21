package me.smpcore.module;

import io.papermc.paper.event.player.AsyncChatEvent;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import me.smpcore.SMPCore;
import me.smpcore.util.Heads;
import me.smpcore.util.Msg;
import me.smpcore.util.Papi;
import me.smpcore.util.Theme;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextReplacementConfig;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.Style;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.scoreboard.Team;
import org.bukkit.inventory.ItemStack;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/** Chat moderation: cooldown, duplicates, filters, mentions, private messages, join/leave and death messages. */
public final class ChatModule implements Listener {
    private record Hit(UUID attacker, String name, long time, ItemStack weapon) {}

    private static final Pattern MENTION = Pattern.compile("@(\\w{1,16})");
    private static final Pattern LINK = Pattern.compile(
            "(?i)(https?://\\S+|www\\.\\S+|\\b[a-z0-9-]+\\.(com|net|org|gg|io|me|xyz|tk|ru|co)\\b)");

    private final SMPCore plugin;
    private final Map<UUID, Long> lastSent = new ConcurrentHashMap<>();
    private final Map<UUID, Long> pendingStamp = new ConcurrentHashMap<>();
    private final Map<UUID, String> lastMsg = new ConcurrentHashMap<>();
    private final Map<UUID, String> lastPm = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> replyTo = new ConcurrentHashMap<>();
    private final Map<UUID, double[]> combat = new ConcurrentHashMap<>();
    private final Map<UUID, Hit> lastHit = new ConcurrentHashMap<>();

    public ChatModule(SMPCore plugin) {
        this.plugin = plugin;
        Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, this::cleanup, 6000L, 6000L);
    }

    private FileConfiguration c() {
        return plugin.getConfig();
    }

    private boolean on(String path) {
        return c().getBoolean("chat.enabled") && c().getBoolean(path);
    }

    /** chat.safe-mode: only block / cancel (cooldown, duplicates, links, words); never rewrite or re-render a message. */
    private boolean safe() {
        return c().getBoolean("chat.safe-mode", false);
    }

    private String text(String key) {
        // no explicit default: keys missing from an older saved config.yml (like join-bracket) use the built-in text
        String v = c().getString("chat.messages." + key);
        return v == null ? "" : v;
    }

    /** Opening tag of the @mention gradient (chat.mentions.colors, default #63CEFF #D2EFFF #63CEFF). */
    private String mentionGradient() {
        StringBuilder b = new StringBuilder("<gradient");
        int n = 0;
        for (String col : c().getStringList("chat.mentions.colors")) {
            if (col != null && col.trim().matches("#[0-9a-fA-F]{6}")) {
                b.append(':').append(col.trim());
                n++;
            }
        }
        if (n < 2) return "<gradient:#63CEFF:#D2EFFF:#63CEFF>";
        return b.append('>').toString();
    }

    private void cleanup() {
        long now = System.currentTimeMillis();
        lastSent.values().removeIf(t -> now - t > 60_000);
    }

    /** Message + blocked sound, safe from any thread. */
    private void reject(Player p, String mm) {
        Msg.send(p, mm);
        Bukkit.getScheduler().runTask(plugin, () -> Msg.cfgSound(p, "chat.sounds.blocked"));
    }

    // ---------------------------------------------------------------- public chat

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void onChat(AsyncChatEvent e) {
        try {
            handle(e);
        } catch (Throwable t) {
            // never leave a player unable to chat: let the message go through as plain vanilla chat
            UUID id = e.getPlayer().getUniqueId();
            lastSent.remove(id);
            lastMsg.remove(id);
            pendingStamp.remove(id);
            e.renderer(io.papermc.paper.chat.ChatRenderer.defaultRenderer());
            plugin.getLogger().warning("Chat handling failed for " + e.getPlayer().getName() + ", sent as plain chat: " + t);
        }
    }

    /** A message that is blocked by another plugin after ours must not start our cooldown / duplicate check. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onChatResult(AsyncChatEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        Long stamp = pendingStamp.remove(id);
        if (stamp != null && e.isCancelled()) {
            lastSent.remove(id, stamp);
            lastMsg.remove(id);
        }
    }

    private void handle(AsyncChatEvent e) {
        if (!c().getBoolean("chat.enabled")) return;
        Player p = e.getPlayer();
        UUID id = p.getUniqueId();
        String plain = PlainTextComponentSerializer.plainText().serialize(e.message());
        Component msg = e.message();
        long now = System.currentTimeMillis();

        if (!p.hasPermission("smpcore.chat.bypass")) {
            if (c().getBoolean("chat.cooldown.enabled")) {
                long cd = (long) (c().getDouble("chat.cooldown.seconds", 2) * 1000);
                Long last = lastSent.get(id);
                if (last != null && now - last < cd) {
                    e.setCancelled(true);
                    reject(p, text("cooldown").replace("<time>", String.format("%.1f", (cd - (now - last)) / 1000.0)));
                    return;
                }
            }
            if (c().getBoolean("chat.duplicate.enabled")) {
                String prev = lastMsg.get(id);
                if (prev != null && prev.equalsIgnoreCase(plain.trim())) {
                    e.setCancelled(true);
                    reject(p, text("duplicate"));
                    return;
                }
            }
            if (c().getBoolean("chat.links.enabled") && LINK.matcher(plain).find()) {
                e.setCancelled(true);
                reject(p, text("links"));
                return;
            }
            if (c().getBoolean("chat.blocked-words.enabled")) {
                String censored = plain;
                boolean hit = false;
                for (String w : c().getStringList("chat.blocked-words.words")) {
                    if (w.isBlank()) continue;
                    Pattern pat = Pattern.compile(Pattern.quote(w), Pattern.CASE_INSENSITIVE);
                    if (pat.matcher(censored).find()) {
                        hit = true;
                        censored = pat.matcher(censored).replaceAll("*".repeat(w.length()));
                    }
                }
                if (hit) {
                    if ("CANCEL".equalsIgnoreCase(c().getString("chat.blocked-words.action", "CENSOR"))) {
                        e.setCancelled(true);
                        reject(p, text("blocked-word"));
                        return;
                    }
                    if (!safe()) {
                        plain = censored;
                        msg = Component.text(plain);
                    }
                }
            }
            if (c().getBoolean("chat.caps.enabled")) {
                // @names are left out of the check and never lowercased
                String scan = MENTION.matcher(plain).replaceAll("");
                int letters = 0, upper = 0;
                for (char ch : scan.toCharArray()) {
                    if (Character.isLetter(ch)) {
                        letters++;
                        if (Character.isUpperCase(ch)) upper++;
                    }
                }
                if (letters > 0 && letters >= c().getInt("chat.caps.min-length", 8)
                        && upper * 100 / letters > c().getInt("chat.caps.max-percent", 70)) {
                    if (!safe()) {
                        StringBuilder low = new StringBuilder();
                        java.util.regex.Matcher mm = MENTION.matcher(plain);
                        int last = 0;
                        while (mm.find()) {
                            low.append(plain.substring(last, mm.start()).toLowerCase()).append(mm.group());
                            last = mm.end();
                        }
                        low.append(plain.substring(last).toLowerCase());
                        plain = low.toString();
                        msg = Component.text(plain);
                    }
                }
            }
        }

        lastSent.put(id, now);
        lastMsg.put(id, plain.trim());
        pendingStamp.put(id, now);

        if (!safe() && c().getBoolean("chat.mentions.enabled")) {
            // every @name of an online player is coloured in EVERY message, no sound, no cooldown, not bold
            String grad = mentionGradient();
            msg = msg.replaceText(TextReplacementConfig.builder().match(MENTION).replacement((mr, bld) -> {
                Player t = null;
                for (Player o : Bukkit.getOnlinePlayers()) {
                    if (o.getName().equalsIgnoreCase(mr.group(1))) t = o;
                }
                if (t == null) return bld;
                return Theme.MM.deserialize(grad + "@" + t.getName() + "</gradient>");
            }).build());
        }
        if (!safe()) e.message(msg);

        if (!safe() && c().getBoolean("chat.format.enabled", true)) {
            String fmt = c().getString("chat.format.text", "<phead><teamtag><gradient:#CECECE:#E1E1E1:#CECECE><player></gradient><chatsuffix> : <white><message>");
            // The line is the same for every viewer, so it is built once (not once per viewer) and can never throw:
            // if anything in the fancy format fails, the player still gets a plain "name : message" line.
            final java.util.concurrent.atomic.AtomicReference<Component> built = new java.util.concurrent.atomic.AtomicReference<>();
            e.renderer((source, name, message, viewer) -> {
                Component line = built.get();
                if (line != null) return line;
                try {
                    Decor d = decor(source);
                    if (c().getBoolean("chat.format.vanilla", false)) {
                        // vanilla look "<name> message" (the real chat.type.text translation) with only the head added in front
                        Component who = Component.text().append(d.prefix())
                                .append(shown(source, name).applyFallbackStyle(d.carry()))
                                .append(d.suffix()).build();
                        line = Component.text()
                                .append(c().getBoolean("chat.heads.in-chat", true) ? head(source) : Component.empty())
                                .append(Component.translatable("chat.type.text", who, message)).build();
                        built.set(line);
                        return line;
                    }
                    // what other chat plugins put around the name (Teams, LuckPerms chat, Essentials...), taken automatically;
                    // the Teams placeholders are only the fallback when nothing arrived through the old chat format
                    Component tag = d.prefix().equals(Component.empty()) ? teamTag(source) : d.prefix();
                    line = Theme.MM.deserialize(Papi.apply(source, fmt),
                        TagResolver.resolver(
                                Placeholder.component("phead", c().getBoolean("chat.heads.in-chat", true) ? head(source) : Component.empty()),
                                Placeholder.component("player", shown(source, name).applyFallbackStyle(d.carry())),
                                Placeholder.component("teamtag", tag),
                                Placeholder.component("chatsuffix", d.suffix()),
                                Placeholder.component("prefix", teamPart(source, true)),
                                Placeholder.component("suffix", teamPart(source, false)),
                                Placeholder.unparsed("team", teamName(source)),
                                Placeholder.component("message", message)));
                } catch (Throwable t) {
                    plugin.getLogger().warning("Chat format failed for " + source.getName() + ", using plain format: " + t);
                    line = Component.text().append(name.colorIfAbsent(TextColor.fromHexString(Theme.TEXT)))
                            .append(Component.text(" : ", TextColor.fromHexString(Theme.TEXT)))
                            .append(message).build();
                }
                built.set(line);
                return line;
            });
        }
    }

    // ---- vanilla compatibility: whatever other plugins add through the old chat format ----

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.builder().character('\u00a7').hexColors().build();
    private final Map<UUID, String> legacyFormat = new ConcurrentHashMap<>();

    private record Decor(Component prefix, Component suffix, Style carry) {}
    private static final Decor NO_DECOR = new Decor(Component.empty(), Component.empty(), Style.empty());

    /** The chat format other plugins ended up with (prefix and suffix around the name). Runs after all of them. */
    @SuppressWarnings("deprecation")
    @EventHandler(priority = EventPriority.MONITOR)
    public void onLegacyChat(org.bukkit.event.player.AsyncPlayerChatEvent e) {
        legacyFormat.put(e.getPlayer().getUniqueId(), e.getFormat());
    }

    private static Style lastStyle(Component c) {
        List<Component> kids = c.children();
        return kids.isEmpty() ? c.style() : lastStyle(kids.get(kids.size() - 1));
    }

    /**
     * Splits the old format "(before)%1$s(between)%2$s" into what stands before and after the name. The plain vanilla
     * brackets and colon are dropped. The colour that is still active at the end of the prefix is kept for the name,
     * like in vanilla where it simply carries over.
     */
    private Decor decor(Player p) {
        String f = legacyFormat.get(p.getUniqueId());
        if (f == null) return NO_DECOR;
        int a = f.indexOf("%1$s");
        if (a < 0) return NO_DECOR;
        int b = f.indexOf("%2$s", a + 4);
        String pre = f.substring(0, a).replace("%%", "%");
        String mid = (b >= 0 ? f.substring(a + 4, b) : "").replace("%%", "%");
        // the vanilla "<" before the name can sit after a tag or colour codes ("[dll] <"): drop it wherever it ends the prefix
        pre = pre.replaceFirst("^((?:\u00a7.)*)<", "$1");
        pre = pre.replaceFirst("<((?:\\s|\u00a7.)*)$", "$1");
        mid = mid.replaceFirst("^((?:\\s|\u00a7.)*)>", "$1");

        Component pc = LEGACY.deserialize(pre);
        Component prefix = PLAIN.serialize(pc).strip().isEmpty() ? Component.empty() : pc;
        Style carry = pre.isEmpty() ? Style.empty() : lastStyle(LEGACY.deserialize(pre + "\u200b"));

        Component mc = LEGACY.deserialize(mid);
        boolean blank = PLAIN.serialize(mc).replaceAll("[\\s>:\u00bb]", "").isEmpty();
        return new Decor(prefix, blank ? Component.empty() : mc, carry);
    }

    private static final String SMALL_FROM = "abcdefghijklmnopqrstuvwxyz";
    private static final String SMALL_TO = "\u1d00\u0299\u1d04\u1d05\u1d07\ua730\u0262\u029c\u026a\u1d0a\u1d0b\u029f\u1d0d\u0274\u1d0f\u1d18\u01eb\u0280\ua731\u1d1b\u1d1c\u1d20\u1d21x\u028f\u1d22";

    private static String smallCaps(String in) {
        StringBuilder sb = new StringBuilder();
        for (char ch : in.toCharArray()) {
            int i = SMALL_FROM.indexOf(Character.toLowerCase(ch));
            sb.append(i >= 0 ? SMALL_TO.charAt(i) : ch);
        }
        return sb.toString();
    }

    /**
     * The tag from the "Teams" plugin (its own team system, not scoreboard teams), drawn like it does: [crown + tag] in
     * the team colour, small capitals, a crown for the owner. Read through its PlaceholderAPI placeholders, and empty
     * when the plugin, PlaceholderAPI or a team is missing. Teams only sets this through the old chat format, which
     * our chat renderer replaces, so it has to be added here.
     */
    private Component teamTag(Player p) {
        if (!c().getBoolean("chat.team-tag.enabled", true)) return Component.empty();
        org.bukkit.plugin.Plugin teams = Bukkit.getPluginManager().getPlugin("Teams");
        if (teams == null || !teams.isEnabled()) return Component.empty();
        var tc = teams.getConfig();
        if (!tc.getBoolean("display.chat.enabled", true)) return Component.empty();
        try {
            String what = "name".equalsIgnoreCase(tc.getString("display.chat.show", "tag")) ? "name" : "tag";
            String value = Papi.raw(p, "%teams_" + what + "%").trim();
            if (value.isEmpty()) return Component.empty();   // not in a team
            Component tag = LegacyComponentSerializer.legacyAmpersand().deserialize(
                    (tc.getBoolean("display.smallCaps", true) ? smallCaps(value.replace('\u00a7', '&')) : value.replace('\u00a7', '&')));
            String hex = Papi.raw(p, "%teams_colorhex%").trim();
            TextColor color = hex.startsWith("#") ? TextColor.fromHexString(hex) : null;
            if (color != null && tc.getBoolean("display.colorTeamName", true)) tag = tag.colorIfAbsent(color);

            Component crown = Component.empty();
            String crownText = tc.getString("display.ownerCrown", "");
            if (crownText != null && !crownText.isEmpty()
                    && Papi.raw(p, "%teams_rank%").trim().equalsIgnoreCase(c().getString("chat.team-tag.owner-rank-text", "Owner"))) {
                TextColor cc = TextColor.fromHexString(tc.getString("display.crownColor", "#FFFF5C"));
                crown = Component.text(crownText, cc == null ? TextColor.fromHexString("#FFFF5C") : cc);
            }
            return Component.text().append(Component.text("[", net.kyori.adventure.text.format.NamedTextColor.WHITE))
                    .append(crown).append(tag)
                    .append(Component.text("] ", net.kyori.adventure.text.format.NamedTextColor.WHITE)).build();
        } catch (Throwable t) {
            return Component.empty();
        }
    }

    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    private static Team teamOf(Player p) {
        try {
            return p.getScoreboard().getEntryTeam(p.getName());
        } catch (Throwable t) {
            return null;
        }
    }

    private static String teamName(Player p) {
        Team t = teamOf(p);
        return t == null ? "" : t.getName();
    }

    private static Component teamPart(Player p, boolean prefix) {
        Team t = teamOf(p);
        if (t == null) return Component.empty();
        return prefix ? t.prefix() : t.suffix();
    }

    private static boolean hasTeamColor(Team t) {
        try {
            return t != null && t.hasColor();
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * The name exactly like vanilla chat draws it: team prefix + name + team suffix, all in the team colour, with the
     * hover (entity) and click (/tell) vanilla adds. Colours set by other plugins on the display name or on the
     * prefix / suffix are kept, uncoloured parts take the team colour.
     */
    private Component shown(Player p, Component name) {
        Component base = name == null ? Component.text(p.getName()) : name;
        Team t = teamOf(p);
        Component out = base;
        if (t != null) {
            String plain = PLAIN.serialize(base);
            String pre = PLAIN.serialize(t.prefix()).strip(), suf = PLAIN.serialize(t.suffix()).strip();
            out = Component.text()
                    .append(pre.isEmpty() || plain.contains(pre) ? Component.empty() : t.prefix())
                    .append(base)
                    .append(suf.isEmpty() || plain.contains(suf) ? Component.empty() : t.suffix()).build();
            if (hasTeamColor(t)) out = out.colorIfAbsent(t.color());
        }
        return out.hoverEvent(p).clickEvent(ClickEvent.suggestCommand("/tell " + p.getName() + " "));
    }

    /** Player head sprite (with a trailing space) for chat text, empty if heads are off or unsupported. */
    private Component head(Player p) {
        return c().getBoolean("chat.heads.enabled", true) ? Heads.of(p) : Component.empty();
    }

    // ---------------------------------------------------------------- private messages

    public void sendPrivate(Player from, Player to, String message) {
        if (!c().getBoolean("chat.private-messages.enabled", true)) return;
        if (plugin.punish.muted(from.getUniqueId())) {
            plugin.punish.tellMuted(from);
            return;
        }
        String prev = lastPm.get(from.getUniqueId());
        if (prev != null && prev.equalsIgnoreCase(message) && !from.hasPermission("smpcore.chat.bypass")) {
            Msg.send(from, text("duplicate"));
            Msg.cfgSound(from, "chat.sounds.blocked");
            return;
        }
        lastPm.put(from.getUniqueId(), message);
        from.sendMessage(Msg.body(text("pm-sent")
                .replace("<target>", to.getName()).replace("<message>", Theme.esc(message))));
        to.sendMessage(Msg.body(text("pm-received")
                .replace("<sender>", from.getName()).replace("<message>", Theme.esc(message))));
        Msg.cfgSound(to, "chat.sounds.private-message");
        Msg.cfgSound(from, "chat.sounds.pm-sent");
        replyTo.put(from.getUniqueId(), to.getUniqueId());
        replyTo.put(to.getUniqueId(), from.getUniqueId());
    }

    public Player replyTarget(Player p) {
        UUID id = replyTo.get(p.getUniqueId());
        return id == null ? null : Bukkit.getPlayer(id);
    }

    public String message(String key) {
        return text(key);
    }

    // ---------------------------------------------------------------- join / leave / advancements

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        combat.remove(e.getPlayer().getUniqueId());
        if (on("chat.join-leave.enabled")) {
            Heads.ensure(e.getPlayer());
            e.joinMessage(Theme.MM.deserialize(Papi.apply(e.getPlayer(), text(joinLeaveKey("join"))), joinLeaveResolver(e.getPlayer())));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        legacyFormat.remove(id);   // lastSent stays (cleanup() prunes it), so a relog keeps the chat cooldown
        lastMsg.remove(id);
        pendingStamp.remove(id);
        lastPm.remove(id);
        replyTo.remove(id);
        combat.remove(id);
        lastHit.remove(id);
        legacyFormat.remove(id);
        Heads.forget(id);
        if (on("chat.join-leave.enabled")) {
            e.quitMessage(Theme.MM.deserialize(Papi.apply(e.getPlayer(), text(joinLeaveKey("leave"))), joinLeaveResolver(e.getPlayer())));
        }
    }

    /** chat.join-leave.old-style: false = [+] / [-], true = the old arrows (→ / ←). Toggle in /smp > Chat. */
    private String joinLeaveKey(String base) {
        return c().getBoolean("chat.join-leave.old-style", false) ? base : base + "-bracket";
    }

    private TagResolver joinLeaveResolver(Player p) {
        // plain name here, so the green / red of the join and leave text colours it too
        return TagResolver.resolver(Placeholder.component("player", Component.text(PLAIN.serialize(p.displayName()))),
                Placeholder.component("prefix", teamPart(p, true)),
                Placeholder.component("suffix", teamPart(p, false)),
                Placeholder.unparsed("team", teamName(p)),
                Placeholder.component("phead", head(p)));
    }

    @EventHandler
    public void onAdvancement(PlayerAdvancementDoneEvent e) {
        if (on("chat.hide-advancements")) e.message(null);
    }

    // ---------------------------------------------------------------- combat stats + death messages

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        double dmg = e.getFinalDamage();
        if (e.getEntity() instanceof Player victim) {
            combat.computeIfAbsent(victim.getUniqueId(), k -> new double[2])[1] += dmg;
        }
        if (e instanceof EntityDamageByEntityEvent be) {
            Entity d = be.getDamager();
            if (d instanceof Projectile pr && pr.getShooter() instanceof Entity s) d = s;
            if (d instanceof Player attacker && !attacker.equals(e.getEntity())) {
                combat.computeIfAbsent(attacker.getUniqueId(), k -> new double[2])[0] += dmg;
                if (e.getEntity() instanceof Player victim) {
                    lastHit.put(victim.getUniqueId(), new Hit(attacker.getUniqueId(), attacker.getName(), System.currentTimeMillis(), weaponOf(be.getDamager())));
                }
            }
        }
    }

    /** The item that did the damage: the bow or trident for projectiles, otherwise what the attacker holds. Null for fists. */
    private static ItemStack weaponOf(Entity damager) {
        ItemStack it = null;
        if (damager instanceof AbstractArrow arrow) it = arrow.getWeapon();
        if (it == null && damager instanceof Projectile pr && pr.getShooter() instanceof LivingEntity le) it = held(le);
        if (it == null && damager instanceof LivingEntity le) it = held(le);
        return it == null || it.getType().isAir() ? null : it.clone();
    }

    private static ItemStack held(LivingEntity le) {
        return le.getEquipment() == null ? null : le.getEquipment().getItemInMainHand();
    }

    /** " using [Sword Name]" with the item's hover, like vanilla. Empty when there is no weapon. */
    private static Component using(ItemStack weapon) {
        if (weapon == null) return Component.empty();
        return Component.text().append(gray(" using ")).append(weapon.displayName()).build();
    }

    private Component stats(Player p) {
        double[] a = combat.getOrDefault(p.getUniqueId(), new double[2]);
        return Theme.MM.deserialize("<#cdd5e3>Combat stats\n"
                + "<#9babc7>Ping <" + Theme.BLUE + ">" + p.getPing() + "ms\n"
                + "<#9babc7>Damage dealt <" + Theme.GREEN + ">" + hearts(a[0]) + " ❤\n"
                + "<#9babc7>Damage taken <" + Theme.RED + ">" + hearts(a[1]) + " ❤");
    }

    private static String hearts(double hp) {
        return String.valueOf(Math.round(hp / 2 * 10) / 10.0);
    }

    private Component name(Player p, String hex) {
        Component base = Component.text(p.getName(), TextColor.fromHexString(hex));
        Component n = shown(p, base).hoverEvent(HoverEvent.showText(stats(p)));
        return c().getBoolean("chat.heads.deaths", true) ? Component.text().append(head(p)).append(n).build() : n;
    }

    private static Component gray(String s) {
        return Component.text(s, TextColor.fromHexString(Theme.TEXT));
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDeath(PlayerDeathEvent e) {
        Player v = e.getEntity();
        if (!on("chat.death-messages.enabled")) {
            combat.remove(v.getUniqueId());
            return;
        }
        long window = (long) (c().getDouble("chat.death-messages.combat-window-seconds", 10) * 1000);
        EntityDamageEvent last = v.getLastDamageCause();
        String cause = last == null ? "" : last.getCause().name();
        Player killer = v.getKiller();
        String mob = null;
        boolean recent = false;
        ItemStack weapon = null;

        if (killer == null && last instanceof EntityDamageByEntityEvent be) {
            Entity d = be.getDamager();
            if (d instanceof Projectile pr && pr.getShooter() instanceof Entity s) d = s;
            if (d instanceof Player pl && !pl.equals(v)) killer = pl;
            else if (!(d instanceof Player)) mob = Theme.pretty(d.getType().getKey().getKey());
            weapon = weaponOf(be.getDamager());
        }
        String killerName = killer == null ? null : killer.getName();
        Hit h = lastHit.get(v.getUniqueId());
        if (killer == null) {
            if (h != null && System.currentTimeMillis() - h.time() <= window) {
                recent = true;
                killer = Bukkit.getPlayer(h.attacker());
                killerName = h.name();
                mob = null;
                weapon = h.weapon();   // they fell or burned: show what hit them last
            }
        } else if (weapon == null && h != null && h.attacker().equals(killer.getUniqueId())) {
            weapon = h.weapon();
        }

        // only a player kill gets "slain by"; every other death keeps the normal vanilla message
        boolean byMob = last instanceof EntityDamageByEntityEvent && mob != null;
        if (killerName == null || v.getName().equals(killerName) || byMob
                || cause.equals("KILL") || cause.equals("SUICIDE")) {
            otherDeath(e, v);
            combat.remove(v.getUniqueId());
            lastHit.remove(v.getUniqueId());
            return;
        }
        String deadHex = hex(c().getString("chat.death-messages.victim-color", "#ff1919"), "#ff1919");
        String slayerHex = hex(c().getString("chat.death-messages.killer-color", "#66ff66"), "#66ff66");
        Component by = killer != null ? name(killer, slayerHex) : Component.text(killerName, TextColor.fromHexString(slayerHex));
        Component result = Component.text().append(name(v, deadHex)).append(gray(" slain by ")).append(by).build();
        e.deathMessage(result);
        combat.remove(v.getUniqueId());
        lastHit.remove(v.getUniqueId());
    }

    /**
     * Deaths without a player killer (fall, lava, mobs, drowning...) keep their vanilla wording, but the player's
     * name is shown in the victim colour (red) with the combat stats on hover.
     */
    private void otherDeath(PlayerDeathEvent e, Player v) {
        if (!c().getBoolean("chat.death-messages.other-deaths", true)) return;
        Component msg = e.deathMessage();
        if (msg == null) return;
        String deadHex = hex(c().getString("chat.death-messages.victim-color", "#ff1919"), "#ff1919");
        Component styled = name(v, deadHex);
        Component out = msg.replaceText(net.kyori.adventure.text.TextReplacementConfig.builder()
                .matchLiteral(v.getName()).once().replacement(styled).build());
        e.deathMessage(out);
    }

    private static String hex(String v, String def) {
        return v != null && v.trim().matches("#[0-9a-fA-F]{6}") ? v.trim() : def;
    }
}
