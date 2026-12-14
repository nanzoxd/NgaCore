package me.smpcore.module;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;
import me.smpcore.SMPCore;
import me.smpcore.util.Msg;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Registry;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityToggleGlideEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

/**
 * The glide that comes with Random TP: the player is teleported high above the random spot and glides down in the real
 * elytra pose (no elytra needed). Double-tap sneak lands. Everything lives under {@code random-tp.glide} in config.yml.
 *
 * <p>Performance: every setting is read once into the immutable {@link Settings} record by {@link #refresh()}; the
 * titles (every glint frame included) and sounds are built once and shared by all players; one shared 1-tick task runs
 * only while somebody is gliding, one 2-tick task only while a glint is playing and the 5-tick landing task only while
 * somebody is landing. The particle trail thins out when many players glide at once. Nothing here touches the config
 * on the per-tick path. Main thread only.
 */
public final class GlideModule implements Listener {
    public static final List<String> PARTICLES = List.of("FIREWORK", "FLAME", "END_ROD", "CLOUD", "SMOKE", "CRIT",
            "ELECTRIC_SPARK", "SOUL_FIRE_FLAME", "HAPPY_VILLAGER", "GLOW", "SNOWFLAKE", "WAX_ON");
    public static final List<String> LANDING_MODES = List.of("SLOW_FALL", "NORMAL_LANDING");
    public static final String BASE = "random-tp.glide.";

    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final Pattern HEX = Pattern.compile("#[0-9a-fA-F]{6}");
    private static final int GROUND_GRACE_TICKS = 10;

    private enum Reason { DOUBLE_SNEAK, LIMIT, GROUND, WATER, VEHICLE, QUIT, WORLD_CHANGE, DEATH, TELEPORT, DISABLE }

    /** Everything the tick loops need, built once per config change. */
    private record Settings(boolean enabled, int height, double push, boolean onJoin, boolean onRespawn,
            boolean sneakLand, int sneakWindow, boolean slowFall, int slowTicks, long protectMs,
            boolean countdown, int countdownSecs, int limitTicks,
            boolean bar, Component barText,
            boolean particles, Particle particle, int pInterval, int pCount, double pBack,
            boolean sounds, int fallInterval,
            boolean intro, boolean introFirstOnly, int introDelay, int introGap, int introStay,
            Spec introTitle, Spec introStarted,
            boolean landedOn, Spec landedTitle, int landedStay,
            boolean glint, int glintTicks,
            Map<String, Snd> snd, Title[] countTitles, double maxSpeed) {}

    /** One configured sound, built once. */
    private record Snd(String name, float volume, float pitch, Sound base) {}

    /** A title as text + gradient stops, so it can be redrawn every frame with a moving glint. */
    private record Spec(String text, List<int[]> stops, Title first, Title[] frames) {
        /** Builds the shared Title objects once: the plain title, and (glint on) every frame of the sweep. */
        static Spec of(String text, List<int[]> stops, int stay, int sweepTicks, boolean glint) {
            Spec proto = new Spec(text, stops, null, null);
            Duration hold = Duration.ofMillis(stay * 50L), fade = Duration.ofMillis(500);
            Title first = Title.title(proto.at(-2), Component.empty(), Title.Times.times(fade, hold, fade));
            Title[] frames = null;
            if (glint) {
                int n = sweepTicks / 2 + 1;
                frames = new Title[n + 1];
                Title.Times t = Title.Times.times(Duration.ZERO, hold, fade);
                for (int i = 0; i < n; i++) {
                    frames[i] = Title.title(proto.at(-0.25 + 1.5 * (2.0 * i) / sweepTicks), Component.empty(), t);
                }
                frames[n] = Title.title(proto.at(-2), Component.empty(), t);   // back to the plain title
            }
            return new Spec(text, stops, first, frames);
        }

        /** pos = where the glint is (0 = left edge, 1 = right edge); below -0.5 or above 1.5 = no glint. */
        Component at(double pos) {
            int n = 0;
            boolean tag = false;
            for (char ch : text.toCharArray()) {
                if (ch == '<') tag = true;
                if (!tag) n++;
                if (ch == '>') tag = false;
            }
            StringBuilder b = new StringBuilder();
            int i = 0;
            tag = false;
            for (char ch : text.toCharArray()) {
                if (ch == '<') tag = true;
                if (tag || ch == ' ') {
                    b.append(ch);
                    if (ch == '>') tag = false;
                    if (!tag && ch == ' ') i++;
                    continue;
                }
                double t = n <= 1 ? 0 : i / (double) (n - 1);
                double f = t * (stops.size() - 1);
                int a = Math.min((int) f, stops.size() - 2 < 0 ? 0 : stops.size() - 2);
                int[] c0 = stops.get(a), c1 = stops.get(Math.min(a + 1, stops.size() - 1));
                double k = f - a;
                double d = t - pos;
                double w = 0.9 * Math.exp(-(d * d) / (2 * 0.07 * 0.07));
                int rgb = 0;
                for (int ch3 = 0; ch3 < 3; ch3++) {
                    double v = c0[ch3] + (c1[ch3] - c0[ch3]) * k;
                    v = v + (255 - v) * w;
                    rgb = (rgb << 8) | Math.max(0, Math.min(255, (int) Math.round(v)));
                }
                b.append(String.format("<#%06x>", rgb)).append(ch);
                i++;
            }
            try {
                return MM.deserialize(b.toString());
            } catch (RuntimeException ex) {
                return Component.text(text);
            }
        }
    }

    private static final class Session {
        final UUID id;
        final Player player;
        final int phase;   // spreads the per-player work (action bar, particles) over different ticks
        final boolean intro;
        int ticks;
        boolean hasLast;
        double lx, ly, lz;
        double dx, dy, dz;
        long lastSneak;

        Session(Player p, boolean intro) {
            this.id = p.getUniqueId();
            this.player = p;
            this.phase = Math.floorMod(id.hashCode(), 4);
            this.intro = intro;
        }
    }

    private static final class Landing {
        final boolean owns;
        final long start;
        final long until;
        final boolean countdown;
        int shown;
        long lastFall;

        Landing(boolean owns, long start, boolean countdown) {
            this.owns = owns;
            this.start = start;
            this.until = start + 300_000L;
            this.countdown = countdown;
            this.lastFall = start;
        }
    }

    private final SMPCore plugin;
    private volatile Settings set;
    private final Map<UUID, Session> sessions = new HashMap<>();
    private final Map<UUID, Landing> landing = new HashMap<>();
    private final Map<UUID, Long> protectUntil = new HashMap<>();
    private final List<UUID> buffer = new ArrayList<>();
    private BukkitTask glideTask;
    private BukkitTask landTask;
    private BukkitTask animTask;
    private final List<Anim> anims = new ArrayList<>();

    /** A glint that is playing on one player. */
    private static final class Anim {
        final Player player;
        final Title[] frames;
        int age;

        Anim(Player player, Title[] frames) {
            this.player = player;
            this.frames = frames;
        }
    }

    public GlideModule(SMPCore plugin) {
        this.plugin = plugin;
        refresh();
    }

    // ───────────────────────── settings ─────────────────────────

    private FileConfiguration c() {
        return plugin.getConfig();
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double clamp(double v, double lo, double hi) {
        return Double.isNaN(v) ? lo : Math.max(lo, Math.min(hi, v));
    }

    /** Re-reads the config. Call after any change to random-tp.glide.* (menus, /smp reload). */
    public void refresh() {
        FileConfiguration c = c();
        String b = BASE;
        String mode = c.getString(b + "landing.mode", "SLOW_FALL");
        Particle particle = particle(c.getString(b + "particles.type", "FIREWORK"));
        int maxEmit = clamp(c.getInt(b + "particles.max-per-emit", 8), 1, 20);
        String barRaw = c.getString(b + "actionbar.text", "<#A7C7E7>Double <#FFB6C1>Shift <#A7C7E7>To Land");
        boolean small = c.getBoolean(b + "intro.small-caps", true);
        int introStay = clamp(c.getInt(b + "intro.stay-ticks", 50), 10, 200);
        int landedStay = clamp(c.getInt(b + "landing.landed-title.stay-ticks", 50), 10, 200);
        boolean glint = c.getBoolean(b + "intro.glint.enabled", true);
        int sweep = clamp(c.getInt(b + "intro.glint.sweep-ticks", 24), 6, 80);
        int countSecs = clamp(c.getInt(b + "landing.countdown.seconds", 3), 1, 10);
        set = new Settings(
                c.getBoolean(b + "enabled", true),
                clamp(c.getInt(b + "height", 110), 20, 300),
                clamp(c.getDouble(b + "push", 0.5), 0.0, 3.0),
                c.getBoolean(b + "on-join", true),
                c.getBoolean(b + "on-respawn", true),
                c.getBoolean(b + "double-sneak.enabled", true),
                clamp(c.getInt(b + "double-sneak.window-ms", 400), 100, 2000),
                !"NORMAL_LANDING".equalsIgnoreCase(mode),
                clamp(c.getInt(b + "landing.slow-falling-seconds", 20), 1, 120) * 20,
                clamp(c.getInt(b + "landing.fall-protection-ms", 3000), 0, 15000),
                c.getBoolean(b + "landing.countdown.enabled", true),
                clamp(c.getInt(b + "landing.countdown.seconds", 3), 1, 10),
                clamp(c.getInt(b + "duration-limit-seconds", 0), 0, 3600) * 20,
                c.getBoolean(b + "actionbar.enabled", true),
                parseQuiet(barRaw),
                c.getBoolean(b + "particles.enabled", true),
                particle,
                clamp(c.getInt(b + "particles.interval-ticks", 1), 1, 20),
                Math.min(clamp(c.getInt(b + "particles.count", 3), 1, 50), maxEmit),
                clamp(c.getDouble(b + "particles.back-offset", 1.4), 0.5, 4.0),
                c.getBoolean(b + "sounds.enabled", true),
                clamp(c.getInt(b + "sounds.falling.interval-ticks", 20), 5, 100),
                c.getBoolean(b + "intro.enabled", true),
                c.getBoolean(b + "intro.first-join-only", true),
                clamp(c.getInt(b + "intro.delay-ticks", 20), 0, 600),
                clamp(c.getInt(b + "intro.gap-ticks", 70), 20, 400),
                introStay,
                gradientTitle(c, b + "intro.title.", small, introStay, sweep, glint),
                gradientTitle(c, b + "intro.started.", small, introStay, sweep, glint),
                c.getBoolean(b + "landing.landed-title.enabled", true),
                gradientTitle(c, b + "landing.landed-title.", small, landedStay, sweep, glint),
                landedStay,
                glint,
                sweep,
                loadSounds(c, b + "sounds."),
                countTitles(countSecs),
                clamp(c.getDouble(b + "max-speed", 1.0), 0.0, 5.0));
    }

    private static Component parseQuiet(String mm) {
        try {
            return MM.deserialize(mm == null ? "" : mm);
        } catch (RuntimeException ex) {
            return Component.text(mm == null ? "" : mm);
        }
    }

    private static Particle particle(String name) {
        Particle p = Registry.PARTICLE_TYPE.get(NamespacedKey.minecraft(name.toLowerCase(Locale.ROOT)));
        return p != null ? p : Registry.PARTICLE_TYPE.get(NamespacedKey.minecraft("firework"));
    }

    /** Parsed once per refresh. Returns null for blank text, which means "show nothing". */
    private static Spec gradientTitle(FileConfiguration c, String base, boolean small, int stay, int sweep, boolean glint) {
        String text = c.getString(base + "text", "");
        if (text == null || text.isBlank()) return null;
        text = text.replace("\uFE0E", "").replace("\uFE0F", ""); // variation selectors render as boxes
        if (small) text = smallCaps(text);
        List<int[]> stops = new ArrayList<>();
        for (String s : c.getStringList(base + "colors")) {
            if (s == null || !HEX.matcher(s.trim()).matches()) continue;
            int v = Integer.parseInt(s.trim().substring(1), 16);
            stops.add(new int[] {(v >> 16) & 255, (v >> 8) & 255, v & 255});
        }
        if (stops.isEmpty()) stops.add(new int[] {255, 255, 255});
        if (stops.size() == 1) stops.add(stops.get(0));
        return Spec.of(text, stops, stay, sweep, glint);
    }

    /** Every sound under random-tp.glide.sounds, parsed once. */
    private static Map<String, Snd> loadSounds(FileConfiguration c, String base) {
        Map<String, Snd> out = new HashMap<>();
        ConfigurationSection sec = c.getConfigurationSection(base);
        if (sec == null) return out;
        for (String key : sec.getKeys(false)) {
            ConfigurationSection s = sec.getConfigurationSection(key);
            if (s == null) continue;
            String name = s.getString("sound", "");
            if (name == null || name.isBlank()) continue;
            try {
                float vol = (float) s.getDouble("volume", 1.0), pitch = (float) s.getDouble("pitch", 1.0);
                out.put(key, new Snd(name, vol, pitch, Sound.sound(Key.key(name), Sound.Source.MASTER, vol, pitch)));
            } catch (RuntimeException ignored) {
                // invalid key in config: that event stays silent
            }
        }
        return out;
    }

    /** The 3-2-1 titles, index = the number shown. */
    private static Title[] countTitles(int secs) {
        Title[] out = new Title[11];
        for (int n = 1; n <= secs; n++) {
            String color = n <= 1 ? "#2EFF2E" : (n == 2 ? "#FAFA33" : "#FF0000");
            out[n] = Title.title(MM.deserialize("<" + color + ">" + n), MM.deserialize("<#8AE8FF>Prepare to land"),
                    Title.Times.times(Duration.ZERO, Duration.ofMillis(900), Duration.ofMillis(100)));
        }
        return out;
    }

    private static final String SC_FROM = "abcdefghijklmnopqrstuvwxyz";
    private static final String SC_TO = "ᴀʙᴄᴅᴇꜰɢʜɪᴊᴋʟᴍɴᴏᴘǫʀꜱᴛᴜᴠᴡxʏᴢ";

    /** a-z -> small caps, but text inside {@code <tags>} is left alone so {@code <bold>} keeps working. */
    static String smallCaps(String s) {
        StringBuilder b = new StringBuilder(s.length());
        boolean tag = false;
        for (char ch : s.toCharArray()) {
            if (ch == '<') tag = true;
            if (tag) {
                b.append(ch);
                if (ch == '>') tag = false;
                continue;
            }
            int i = SC_FROM.indexOf(Character.toLowerCase(ch));
            b.append(i >= 0 ? SC_TO.charAt(i) : ch);
        }
        return b.toString();
    }

    // ───────────────────────── public API ─────────────────────────

    public boolean enabled() {
        return set.enabled();
    }

    public boolean onJoin() {
        return set.onJoin();
    }

    public boolean onRespawn() {
        return set.onRespawn();
    }

    public boolean isGliding(UUID id) {
        return sessions.containsKey(id);
    }

    /** Only players who can actually fall get the glide (not creative flyers or spectators). */
    public boolean canGlide(Player p) {
        return set.enabled() && p.getGameMode() != GameMode.SPECTATOR;   // creative glides too, like GlideLaunch
    }

    /** Why this player can't glide (shown by the Test button), or null when they can. */
    public String whyNot(Player p) {
        if (!set.enabled()) return "The glide is turned off. Switch it on in the Glide menu.";
        if (p.getGameMode() == GameMode.SPECTATOR) return "Spectators can't glide.";
        return null;
    }

    /** The spot in the air above a safe ground spot. {@code spot.getY()} is the feet height on the ground. */
    public Location launchPoint(Player p, Location spot) {
        return launchPoint(spot, p.getLocation().getYaw());
    }

    /** Same, without a player (thread-safe: used while a new player is still joining). */
    public Location launchPoint(Location spot, float yaw) {
        World w = spot.getWorld();
        double y = Math.min(w.getMaxHeight() - 4, spot.getY() + set.height());
        return new Location(w, spot.getX(), y, spot.getZ(), yaw, 12f);
    }

    /** No fall or wall damage for a while: used right before the teleport so a failed launch can't kill anyone. */
    public void protect(Player p, long ms) {
        protectUntil.merge(p.getUniqueId(), System.currentTimeMillis() + ms, Math::max);
    }

    /** Starts the glide. {@code first} = this is the player's first join (decides whether the intro titles show). */
    public boolean start(Player p, boolean first) {
        Settings s = set;
        UUID id = p.getUniqueId();
        if (!s.enabled() || !p.isOnline() || p.isDead() || p.getGameMode() == GameMode.SPECTATOR || sessions.containsKey(id)) {
            return false;
        }
        cancelLanding(p);
        boolean intro = s.intro() && (first || !s.introFirstOnly());
        sessions.put(id, new Session(p, intro));
        p.setGliding(true);
        Vector push = p.getEyeLocation().getDirection().multiply(s.push());
        p.setVelocity(push); // initial push only; vanilla elytra physics take over
        p.setFallDistance(0f);
        sound(p, "launch", 1f);
        sound(p, "glide-start", 1f);
        if (intro) playIntro(id);
        ensureGlideTask();
        return true;
    }

    /** Shows the intro titles to one player (the "Preview" button). */
    public void previewIntro(Player p) {
        playIntro(p.getUniqueId());
        Settings s = set;
        if (s.landedOn() && s.landedTitle() != null) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                Player pl = Bukkit.getPlayer(p.getUniqueId());
                if (pl != null) showTitle(pl, set.landedTitle(), "landed-title");
            }, s.introDelay() + s.introGap() * 2L);
        }
    }

    public void shutdown() {
        for (UUID id : new ArrayList<>(sessions.keySet())) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) stop(p, Reason.DISABLE); else sessions.remove(id);
        }
        for (UUID id : new ArrayList<>(landing.keySet())) {
            Player p = Bukkit.getPlayer(id);
            Landing l = landing.remove(id);
            if (p != null && l != null && l.owns && grounded(p)) removeOwned(p);
        }
        protectUntil.clear();
        cancelGlideTask();
        cancelLandTask();
        if (animTask != null) {
            animTask.cancel();
            animTask = null;
        }
        anims.clear();
    }

    // ───────────────────────── intro / titles / sounds ─────────────────────────

    private void playIntro(UUID id) {
        Settings s = set;
        Bukkit.getScheduler().runTaskLater(plugin, () -> introStep(id, true), s.introDelay());
        Bukkit.getScheduler().runTaskLater(plugin, () -> introStep(id, false), s.introDelay() + (long) s.introGap());
    }

    private void introStep(UUID id, boolean title) {
        Player p = Bukkit.getPlayer(id);
        if (p == null || !p.isOnline()) return;
        Settings s = set;
        showTitle(p, title ? s.introTitle() : s.introStarted(), title ? "intro-title" : "intro-started");
    }

    /**
     * Shows a title with its sound. With the glint on, the player is added to the shared animator, which sends the
     * pre-built sweep frames (no parsing, no per-player tasks).
     */
    private void showTitle(Player p, Spec spec, String soundKey) {
        if (spec == null) return;
        p.showTitle(spec.first());
        sound(p, soundKey, 1f);
        if (set.glint() && spec.frames() != null) {
            anims.add(new Anim(p, spec.frames()));
            if (animTask == null) animTask = Bukkit.getScheduler().runTaskTimer(plugin, this::animTick, 2L, 2L);
        }
    }

    /** One shared task for every glint: age 8 = the chime, then one frame per 2 ticks. Runs only while a glint plays. */
    private void animTick() {
        for (int i = anims.size() - 1; i >= 0; i--) {
            Anim a = anims.get(i);
            a.age += 2;
            if (!a.player.isOnline()) {
                anims.remove(i);
                continue;
            }
            if (a.age < 8) continue;
            if (a.age == 8) sound(a.player, "glint", 1f);
            int idx = (a.age - 8) / 2;
            if (idx >= a.frames.length) {
                anims.remove(i);
                continue;
            }
            a.player.showTitle(a.frames[idx]);
            if (idx == a.frames.length - 1) anims.remove(i);
        }
        if (anims.isEmpty()) {
            animTask.cancel();
            animTask = null;
        }
    }

    /** Plays random-tp.glide.sounds.<key> to the player only. A missing or blank sound is silent. */
    private void sound(Player p, String key, float pitchMul) {
        Settings s = set;
        if (!s.sounds()) return;
        Snd d = s.snd().get(key);
        if (d == null) return;
        p.playSound(pitchMul == 1f ? d.base() : Sound.sound(Key.key(d.name()), Sound.Source.MASTER, d.volume(), d.pitch() * pitchMul));
    }

    // ───────────────────────── glide loop ─────────────────────────

    private void ensureGlideTask() {
        if (glideTask == null) glideTask = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    private void cancelGlideTask() {
        if (glideTask != null) {
            glideTask.cancel();
            glideTask = null;
        }
    }

    private void tick() {
        Settings s = set;
        buffer.clear();
        buffer.addAll(sessions.keySet());
        for (UUID id : buffer) {
            Session ses = sessions.get(id);
            if (ses == null) continue;
            Player p = ses.player;
            if (!p.isOnline()) {
                sessions.remove(id);
                continue;
            }
            Reason r = move(p, ses, s);
            if (r != null) {
                stop(p, r);
                continue;
            }
            emit(p, ses, s);
            if (s.bar() && s.sneakLand() && (ses.ticks - 1 + ses.phase * 5) % 20 == 0) p.sendActionBar(s.barText());
        }
        if (sessions.isEmpty()) cancelGlideTask();
    }

    /** @return why the glide must end this tick, or null. Never moves the player: vanilla elytra physics do that. */
    private Reason move(Player p, Session ses, Settings s) {
        ses.ticks++;
        if (p.isDead() || p.getGameMode() == GameMode.SPECTATOR) return Reason.DEATH;
        if (p.isInsideVehicle()) return Reason.VEHICLE;

        double x = p.getX(), y = p.getY(), z = p.getZ();
        if (ses.hasLast) {
            ses.dx = x - ses.lx;
            ses.dy = y - ses.ly;
            ses.dz = z - ses.lz;
        }
        ses.lx = x;
        ses.ly = y;
        ses.lz = z;
        ses.hasLast = true;

        if (ses.ticks > GROUND_GRACE_TICKS) {
            // the block lookup only matters once the player has (nearly) stopped falling
            if (p.isOnGround() || (Math.abs(ses.dy) < 0.1 && solidBelow(p))) return Reason.GROUND;
            if (p.isInWater() || p.isInLava()) return Reason.WATER;
        }
        if (s.limitTicks() > 0 && ses.ticks >= s.limitTicks()) return Reason.LIMIT;

        if (!p.isGliding()) p.setGliding(true); // the server clears the pose for players without an elytra
        p.setFallDistance(0f);
        // speed cap: the client flies the elytra, so measure the real movement and slow the player down when it gets too fast
        double max = s.maxSpeed();
        if (max > 0 && ses.ticks > 1) {
            double sp = Math.sqrt(ses.dx * ses.dx + ses.dy * ses.dy + ses.dz * ses.dz);
            if (sp > max) p.setVelocity(new Vector(ses.dx, ses.dy, ses.dz).multiply(max / sp));
        }
        return null;
    }

    private void emit(Player p, Session ses, Settings s) {
        if (!s.particles() || s.particle() == null) return;
        // many gliders at once (a join wave): thin the trail out so the server never pays for hundreds of particles per tick
        int load = sessions.size();
        int thin = load > 40 ? 4 : load > 20 ? 2 : 1;
        if ((ses.ticks + ses.phase) % (s.pInterval() * thin) != 0) return;
        int count = thin > 1 ? Math.max(1, s.pCount() / 2) : s.pCount();
        double dx = ses.dx, dy = ses.dy, dz = ses.dz;
        double len2 = dx * dx + dy * dy + dz * dz;
        if (len2 < 1e-4) {
            Vector d = p.getEyeLocation().getDirection();
            dx = d.getX();
            dy = d.getY();
            dz = d.getZ();
            len2 = dx * dx + dy * dy + dz * dz;
        }
        double inv = len2 > 0 ? 1.0 / Math.sqrt(len2) : 0;
        dx *= inv;
        dy *= inv;
        dz *= inv;
        World w = p.getWorld();
        double bx = p.getX() - dx * s.pBack();
        double by = p.getY() + 0.9 - dy * s.pBack();
        double bz = p.getZ() - dz * s.pBack();
        ThreadLocalRandom r = ThreadLocalRandom.current();
        for (int i = 0; i < count; i++) {
            // count = 0: the offsets are a direction and "extra" is the speed -> the trail flies backwards
            w.spawnParticle(s.particle(), bx, by, bz, 0, -dx + r.nextDouble(-0.15, 0.15),
                    -dy + r.nextDouble(-0.15, 0.15), -dz + r.nextDouble(-0.15, 0.15), 0.12);
        }
    }

    private static boolean grounded(Player p) {
        return p.isOnGround() || solidBelow(p);
    }

    private static boolean solidBelow(Player p) {
        Block below = p.getWorld().getBlockAt((int) Math.floor(p.getX()), (int) Math.floor(p.getY() - 0.08),
                (int) Math.floor(p.getZ()));
        return !below.isPassable();
    }

    private void stop(Player p, Reason r) {
        Session ses = sessions.remove(p.getUniqueId());
        if (ses == null) return;
        if (sessions.isEmpty()) cancelGlideTask();
        if (p.isGliding()) p.setGliding(false);
        Settings s = set;
        switch (r) {
            case DOUBLE_SNEAK, LIMIT, TELEPORT ->
                    beginLanding(p, s.slowFall(), s.slowFall() ? s.protectMs() : 0, r == Reason.DOUBLE_SNEAK && s.countdown());
            case GROUND, WATER, VEHICLE -> beginLanding(p, false, s.protectMs(), false);
            case QUIT, DISABLE -> safeLogout(p);
            default -> { }
        }
    }

    // ───────────────────────── landing ─────────────────────────

    private void beginLanding(Player p, boolean slow, long protectMs, boolean countdown) {
        UUID id = p.getUniqueId();
        long now = System.currentTimeMillis();
        boolean owns = false;
        if (slow && p.getPotionEffect(PotionEffectType.SLOW_FALLING) == null) {
            p.addPotionEffect(new PotionEffect(PotionEffectType.SLOW_FALLING, set.slowTicks(), 0, false, false, true));
            owns = true;
        }
        landing.put(id, new Landing(owns, now, countdown));
        if (protectMs > 0) protectUntil.merge(id, now + protectMs, Math::max);
        if (landTask == null) landTask = Bukkit.getScheduler().runTaskTimer(plugin, this::landTick, 5L, 5L);
    }

    private void safeLogout(Player p) {
        if (!grounded(p) && p.getPotionEffect(PotionEffectType.SLOW_FALLING) == null) {
            p.addPotionEffect(new PotionEffect(PotionEffectType.SLOW_FALLING, set.slowTicks(), 0, false, false, true));
        }
    }

    private void cancelLandTask() {
        if (landTask != null) {
            landTask.cancel();
            landTask = null;
        }
    }

    private void landTick() {
        Settings s = set;
        long now = System.currentTimeMillis();
        buffer.clear();
        buffer.addAll(landing.keySet());
        for (UUID id : buffer) {
            Landing st = landing.get(id);
            Player p = Bukkit.getPlayer(id);
            if (st == null) continue;
            if (p == null || !p.isOnline()) {
                landing.remove(id);
                continue;
            }
            boolean down = grounded(p) || p.isInWater() || p.isInLava() || p.isInsideVehicle() || p.isDead();
            if (now - st.start > 250 && (down || now > st.until)) {
                finishLanding(p, st);
                continue;
            }
            if (!down) {
                if (st.countdown && st.shown < s.countdownSecs() && now - st.start >= st.shown * 1000L) {
                    int n = s.countdownSecs() - st.shown;
                    p.showTitle(s.countTitles()[n]);
                    sound(p, "countdown", 1f + 0.25f * st.shown);
                    st.shown++;
                }
                if (now - st.lastFall >= s.fallInterval() * 50L) {
                    sound(p, "falling", 1f);
                    st.lastFall = now;
                }
            }
            if (st.owns) { // keep our own Slow Falling alive until touchdown
                PotionEffect cur = p.getPotionEffect(PotionEffectType.SLOW_FALLING);
                if (cur == null || (cur.getDuration() >= 0 && cur.getDuration() < 60)) {
                    p.addPotionEffect(new PotionEffect(PotionEffectType.SLOW_FALLING, s.slowTicks(), 0, false, false, true));
                }
            }
        }
        protectUntil.values().removeIf(v -> v < now);
        if (landing.isEmpty()) cancelLandTask();
    }

    private void finishLanding(Player p, Landing st) {
        landing.remove(p.getUniqueId());
        stopFallingSound(p);
        if (st.owns) removeOwned(p);
        if (st.countdown) p.clearTitle();
        if (!p.isDead()) {
            sound(p, "landing", 1f);
            Settings s = set;
            if (s.landedOn()) showTitle(p, s.landedTitle(), "landed-title");
        }
        protectUntil.merge(p.getUniqueId(), System.currentTimeMillis() + 2000, Math::max);
    }

    /** The looping elytra sound would keep playing after touchdown otherwise. */
    private void stopFallingSound(Player p) {
        Snd d = set.snd().get("falling");
        if (d != null) p.stopSound(d.name());
        if (d == null || !"item.elytra.flying".equals(d.name())) p.stopSound("item.elytra.flying");
    }

    private void removeOwned(Player p) {
        PotionEffect cur = p.getPotionEffect(PotionEffectType.SLOW_FALLING);
        if (cur != null && cur.getAmplifier() == 0) p.removePotionEffect(PotionEffectType.SLOW_FALLING);
    }

    /** Drops landing tracking (new glide, death) and removes only our own Slow Falling. */
    private void cancelLanding(Player p) {
        Landing st = landing.remove(p.getUniqueId());
        if (st != null) {
            stopFallingSound(p);
            if (st.owns) removeOwned(p);
        }
        protectUntil.remove(p.getUniqueId());
    }

    // ───────────────────────── events ─────────────────────────

    @EventHandler(ignoreCancelled = true)
    public void onSneak(PlayerToggleSneakEvent e) {
        if (!e.isSneaking() || sessions.isEmpty()) return;
        Player p = e.getPlayer();
        Session ses = sessions.get(p.getUniqueId());
        Settings s = set;
        if (ses == null || !s.sneakLand() || ses.ticks < 10) return;
        long now = System.currentTimeMillis();
        if (ses.lastSneak > 0 && now - ses.lastSneak <= s.sneakWindow()) {
            ses.lastSneak = 0;
            sound(p, "double-sneak", 1f);
            stop(p, Reason.DOUBLE_SNEAK);
        } else {
            ses.lastSneak = now;
        }
    }

    /** Keeps the elytra pose alive in mid-air: the server would clear it because no elytra is worn. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onToggleGlide(EntityToggleGlideEvent e) {
        if (sessions.isEmpty() || e.isGliding() || !(e.getEntity() instanceof Player p)) return;
        Session ses = sessions.get(p.getUniqueId());
        if (ses == null) return;
        if (p.isInWater() || p.isInLava() || p.isInsideVehicle() || p.isDead()) return;
        if (ses.ticks > GROUND_GRACE_TICKS && grounded(p)) return; // touched down: let it end naturally
        e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        if (sessions.isEmpty() && protectUntil.isEmpty()) return;
        if (e.getCause() != EntityDamageEvent.DamageCause.FALL && e.getCause() != EntityDamageEvent.DamageCause.FLY_INTO_WALL) return;
        if (!(e.getEntity() instanceof Player p)) return;
        UUID id = p.getUniqueId();
        if (sessions.containsKey(id)) {
            e.setCancelled(true);
            return;
        }
        Long until = protectUntil.get(id);
        if (until == null) return;
        if (until > System.currentTimeMillis()) e.setCancelled(true); else protectUntil.remove(id);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        stop(p, Reason.QUIT);
        Landing st = landing.remove(p.getUniqueId());
        protectUntil.remove(p.getUniqueId());
        if (st != null && st.owns && grounded(p)) removeOwned(p);
    }

    @EventHandler
    public void onWorld(PlayerChangedWorldEvent e) {
        if (!sessions.isEmpty()) stop(e.getPlayer(), Reason.WORLD_CHANGE);
    }

    /** Any teleport that isn't ours ends the glide (our own launch teleport happens before the session exists). */
    @EventHandler(ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent e) {
        if (sessions.isEmpty()) return;
        Session ses = sessions.get(e.getPlayer().getUniqueId());
        if (ses != null && ses.ticks > 1) stop(e.getPlayer(), Reason.TELEPORT);
    }

    @EventHandler
    public void onGameMode(PlayerGameModeChangeEvent e) {
        if (sessions.isEmpty()) return;
        GameMode m = e.getNewGameMode();
        if (m == GameMode.SPECTATOR) stop(e.getPlayer(), Reason.DEATH);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent e) {
        Player p = e.getEntity();
        stop(p, Reason.DEATH);
        cancelLanding(p);
    }
}
