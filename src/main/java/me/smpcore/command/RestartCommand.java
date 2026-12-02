package me.smpcore.command;

import java.util.ArrayList;
import java.util.List;
import me.smpcore.SMPCore;
import me.smpcore.module.RestartModule;
import me.smpcore.util.Msg;
import me.smpcore.util.Theme;
import me.smpcore.util.TimeUtil;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;

/** /restart <time|cancel|status>, e.g. /restart 5m */
public final class RestartCommand implements TabExecutor {
    private final SMPCore plugin;

    public RestartCommand(SMPCore plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        RestartModule r = plugin.restart;
        if (!s.hasPermission("smpcore.restart")) {
            Msg.send(s, Theme.red("You don't have permission to do that."));
            return true;
        }
        if (a.length == 0 && !(s instanceof Player)) {
            r.graceful(true);   // console: "restart" restarts right away
            return true;
        }
        if (a.length == 0) {
            Msg.send(s, "Usage " + Theme.blue("/restart <time|cancel|status>") + " " + Theme.c(Theme.DIM, "e.g. /restart 5m"));
            return true;
        }
        switch (a[0].toLowerCase()) {
            case "now" -> {
                Msg.send(s, "Kicking everyone and restarting.");
                r.graceful(true);
            }
            case "cancel", "stop", "abort" -> {
                if (!r.cancel()) Msg.send(s, Theme.red("No restart is scheduled."));
                else Msg.send(s, Theme.green("Restart cancelled."));
            }
            case "status" -> {
                if (r.active()) Msg.send(s, "Restarting in " + Theme.yellow(RestartModule.format(r.remaining())) + ".");
                else Msg.send(s, "No restart is scheduled.");
            }
            default -> {
                Long ms = TimeUtil.parse(a[0]);
                if (ms == null || ms <= 0) {
                    Msg.send(s, Theme.red("That isn't a time.") + " Try " + Theme.blue("/restart 5m") + ", " + Theme.blue("/restart 90s") + " or " + Theme.blue("/restart 1h30m") + ".");
                    return true;
                }
                long secs = ms / 1000L;
                if (secs < 1 || secs > 86400) {
                    Msg.send(s, Theme.red("Pick a time between 1s and 24h."));
                    return true;
                }
                boolean again = r.active();
                r.schedule((int) secs);
                Msg.send(s, (again ? "Restart rescheduled: " : "Restart scheduled: ") + Theme.yellow(RestartModule.format((int) secs))
                        + ". " + Theme.c(Theme.DIM, "Cancel with ") + Theme.blue("/restart cancel"));
            }
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String label, String[] a) {
        List<String> out = new ArrayList<>();
        if (a.length != 1 || !s.hasPermission("smpcore.restart")) return out;
        for (String o : new String[] {"30s", "1m", "5m", "10m", "15m", "30m", "1h", "now", "cancel", "status"}) {
            if (o.startsWith(a[0].toLowerCase())) out.add(o);
        }
        return out;
    }
}
