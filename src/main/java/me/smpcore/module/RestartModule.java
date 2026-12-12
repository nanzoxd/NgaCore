package me.smpcore.module;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import me.smpcore.SMPCore;
import me.smpcore.util.Theme;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.server.ServerCommandEvent;
import org.bukkit.scheduler.BukkitTask;

/**
 * /restart 5m: BossBar countdown, chat warnings every minute (and at 30s, 15s, 10s), a title for the last ten seconds
 * (bold small caps "ʀᴇꜱᴛᴀʀᴛɪɴɢ ɪɴ" with "10 Sec", 9, 8 ... under it), pling sounds for everyone from 5 seconds on, then
 * everyone sees the custom kick screen and the server restarts.
 */
public final class RestartModule implements Listener {
    private final SMPCore plugin;
    private BukkitTask task;
    private BossBar bar;
    private int total;
    private int left;
    private volatile boolean restarting;

    /** True once players are being kicked for a restart or stop. */
    public boolean isRestarting() {
        return restarting;
    }
    /** The title is on screen (or was) for this countdown; used to clear it on cancel. */
    private boolean titleShown;

    public RestartModule(SMPCore plugin) {
        this.plugin = plugin;
    }

    public boolean active() {
        return task != null;
    }

    public int remaining() {
        return left;
    }

    /** "5m", "4m 30s", "45s" */
    public static String format(int seconds) {
        int m = seconds / 60;
        int s = seconds % 60;
        if (m > 0 && s > 0) return m + "m " + s + "s";
        if (m > 0) return m + "m";
        return s + "s";
    }

    // ---------------------------------------------------------------- start / cancel

    public void schedule(int seconds) {
        stopTask();
        total = Math.max(1, seconds);
        left = total;
        titleShown = false;
        if (plugin.getConfig().getBoolean("restart.bossbar", true)) {
            bar = BossBar.bossBar(title(left), 1f, BossBar.Color.YELLOW, BossBar.Overlay.PROGRESS);
            Bukkit.getServer().showBossBar(bar);
        }
        warn(left);
        countdownTitle(left);   // a restart in 10 seconds or less starts with the title right away
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L);
    }

    public boolean cancel() {
        if (task == null) return false;
        stopTask();
        if (titleShown) {
            Bukkit.getServer().clearTitle();
            titleShown = false;
        }
        Bukkit.broadcast(Theme.MM.deserialize(plugin.getConfig().getString("restart.cancel-message", "The restart was cancelled.")));
        return true;
    }

    private void stopTask() {
        if (task != null) task.cancel();
        task = null;
        if (bar != null) Bukkit.getServer().hideBossBar(bar);
        bar = null;
    }

    // ---------------------------------------------------------------- countdown

    /** Boss bar text, bold small caps: coral heading, yellow time. */
    private Component title(int seconds) {
        return Theme.MM.deserialize("<bold><" + Theme.WARN + ">" + Theme.smallCaps("Server Restarting in") + "</" + Theme.WARN + "> <"
                + Theme.NOTICE + ">" + Theme.smallCaps(format(seconds)) + "</" + Theme.NOTICE + "></bold>");
    }

    /**
     * The last seconds as a title for everyone: bold small caps "ʀᴇꜱᴛᴀʀᴛɪɴɢ ɪɴ" with the countdown under it. The first one
     * reads "10 Sec", then 9, 8, 7 ... 1. From 5 on the number turns red.
     */
    private void countdownTitle(int sec) {
        if (sec < 1 || !plugin.getConfig().getBoolean("restart.title.enabled", true)) return;
        int from = Math.max(1, plugin.getConfig().getInt("restart.title.from", 10));
        if (sec > from) return;
        String number = sec == from || !titleShown ? sec + " Sec" : String.valueOf(sec);
        String colour = sec <= 5 ? Theme.ALERT : Theme.NOTICE;
        Component head = Theme.MM.deserialize("<bold><" + Theme.WARN + ">" + Theme.smallCaps("Restarting in"));
        Component sub = Theme.MM.deserialize("<bold><" + colour + ">" + number);
        // each title lasts a little longer than a second so it never flickers, the next one replaces it
        Bukkit.getServer().showTitle(Title.title(head, sub,
                Title.Times.times(Duration.ZERO, Duration.ofMillis(1150), Duration.ofMillis(150))));
        titleShown = true;
    }

    /** The countdown tick, played once for the whole server. */
    private void countdownSound(int sec) {
        String key = plugin.getConfig().getString("restart.sound.sound", "block.note_block.pling");
        double volume = plugin.getConfig().getDouble("restart.sound.volume", 1.0);
        double pitch = sec == 1 ? plugin.getConfig().getDouble("restart.sound.last-pitch", 2.0)
                : plugin.getConfig().getDouble("restart.sound.pitch", 1.0);
        try {
            Bukkit.getServer().playSound(Sound.sound(Key.key(key), Sound.Source.MASTER, (float) volume, (float) pitch));
        } catch (Exception ignored) {
            // invalid sound key in config.yml
        }
    }

    private void warn(int seconds) {
        Bukkit.broadcast(Theme.MM.deserialize(plugin.getConfig().getString("restart.warn-message", "[Warning] Restarting in <time>"),
                Placeholder.unparsed("time", format(seconds))));
    }

    private void tick() {
        left--;
        if (left <= 0) {
            finish();
            return;
        }
        if (bar != null) {
            bar.name(title(left));
            bar.progress(Math.max(0f, Math.min(1f, left / (float) total)));
        }
        countdownTitle(left);
        if (left <= 5) {
            // the last five seconds only: 5, 4, 3, 2, 1, for every player
            countdownSound(left);
        } else if (left % 60 == 0 || left == 30 || left == 15 || left == 10) {
            warn(left);
        }
    }

    private void finish() {
        graceful(true);
    }

    /** Kicks everyone with the restart screen first, then restarts (or stops) the server. Safe to call twice. */
    public void graceful(boolean restart) {
        stopTask();
        if (restarting) return;
        restarting = true;
        for (Player p : new ArrayList<>(Bukkit.getOnlinePlayers())) p.kick(screen());
        long delay = Math.max(1L, plugin.getConfig().getLong("restart.stop-delay-ticks", 20L));
        Bukkit.getScheduler().runTaskLater(plugin, restart ? this::restartNow : Bukkit::shutdown, delay);
    }

    /** Called when the plugin is disabled (panel stop button, SIGTERM ...): nobody sees "Server closed". */
    public void onShutdown() {
        if (restarting || !plugin.getConfig().getBoolean("restart.kick-on-shutdown", true)) return;
        restarting = true;
        for (Player p : new ArrayList<>(Bukkit.getOnlinePlayers())) {
            try {
                p.kick(screen());
            } catch (Throwable ignored) {
                // server is already closing
            }
        }
    }

    private boolean graceful() {
        return plugin.getConfig().getBoolean("restart.graceful-stop", true);
    }

    /** Console / rcon "stop" becomes a graceful stop. */
    @EventHandler
    public void onConsoleStop(ServerCommandEvent e) {
        if (!graceful() || restarting) return;
        String c = e.getCommand().trim().toLowerCase();
        if (c.equals("stop") || c.equals("minecraft:stop")) {
            e.setCancelled(true);
            graceful(false);
        }
    }

    /** Same for an op typing /stop. */
    @EventHandler
    public void onPlayerStop(PlayerCommandPreprocessEvent e) {
        if (!graceful() || restarting || !e.getPlayer().hasPermission("minecraft.command.stop")) return;
        String c = e.getMessage().trim().toLowerCase();
        if (c.equals("/stop") || c.equals("/minecraft:stop")) {
            e.setCancelled(true);
            graceful(false);
        }
    }

    private void restartNow() {
        plugin.getLogger().info("Restarting the server (scheduled restart).");
        if ("spigot".equalsIgnoreCase(plugin.getConfig().getString("restart.method", "spigot"))) {
            try {
                Bukkit.spigot().restart();
                return;
            } catch (Throwable t) {
                plugin.getLogger().warning("Spigot restart failed, stopping instead: " + t);
            }
        }
        Bukkit.shutdown();
    }

    /** The custom kick screen (restart.screen in config.yml). */
    public Component screen() {
        List<Component> lines = new ArrayList<>();
        for (String l : plugin.getConfig().getStringList("restart.screen")) lines.add(Theme.MM.deserialize(l));
        return Component.join(JoinConfiguration.newlines(), lines);
    }

    // ---------------------------------------------------------------- events

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        if (bar != null) e.getPlayer().showBossBar(bar);
    }

    /** While the server shuts down nobody gets in. */
    @EventHandler
    public void onPreLogin(AsyncPlayerPreLoginEvent e) {
        if (restarting) e.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, screen());
    }
}
