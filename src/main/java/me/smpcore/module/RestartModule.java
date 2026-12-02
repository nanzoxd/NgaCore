package me.smpcore.module;

import java.util.ArrayList;
import java.util.List;
import me.smpcore.SMPCore;
import me.smpcore.util.Msg;
import me.smpcore.util.Theme;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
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
 * /restart 5m: BossBar countdown, chat warnings every minute (and at 30s, 15s, 10s), pling sounds only for the last
 * five seconds, then everyone sees the custom kick screen and the server restarts.
 */
public final class RestartModule implements Listener {
    private final SMPCore plugin;
    private BukkitTask task;
    private BossBar bar;
    private int total;
    private int left;
    private volatile boolean restarting;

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
        if (plugin.getConfig().getBoolean("restart.bossbar", true)) {
            bar = BossBar.bossBar(title(left), 1f, BossBar.Color.YELLOW, BossBar.Overlay.PROGRESS);
            Bukkit.getServer().showBossBar(bar);
        }
        warn(left);
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L);
    }

    public boolean cancel() {
        if (task == null) return false;
        stopTask();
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

    /** Bold small caps in the kick screen's colours: red heading, yellow time. */
    private Component title(int seconds) {
        return Theme.MM.deserialize("<bold><#FFAA55>" + Theme.smallCaps("Server Restarting in") + "</#FFAA55> <#FFD59A>"
                + Theme.smallCaps(format(seconds)) + "</#FFD59A></bold>");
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
        if (left <= 5) {
            // the last five seconds only: 5, 4, 3, 2, 1
            String path = "restart.sound";
            double pitch = left == 1 ? plugin.getConfig().getDouble(path + ".last-pitch", 2.0)
                    : plugin.getConfig().getDouble(path + ".pitch", 1.0);
            for (Player p : Bukkit.getOnlinePlayers()) {
                Msg.sound(p, plugin.getConfig().getString(path + ".sound", "block.note_block.pling"),
                        (float) plugin.getConfig().getDouble(path + ".volume", 1.0), (float) pitch);
            }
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
