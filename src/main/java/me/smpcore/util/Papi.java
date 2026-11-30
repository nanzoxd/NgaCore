package me.smpcore.util;

import java.lang.reflect.Method;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

/** Optional PlaceholderAPI support through reflection, so no PlaceholderAPI jar is needed to build or run. */
public final class Papi {
    private Papi() {}

    private static final Pattern TOKEN = Pattern.compile("%[A-Za-z0-9_]+(?:[:@][^%\\s]*)?%");
    private static Method set;
    private static boolean tried;

    private static Method method() {
        if (!tried) {
            tried = true;
            try {
                set = Class.forName("me.clip.placeholderapi.PlaceholderAPI")
                        .getMethod("setPlaceholders", org.bukkit.OfflinePlayer.class, String.class);
            } catch (Throwable t) {
                set = null;
            }
        }
        return set;
    }

    /** One placeholder's plain value, or "" when PlaceholderAPI is missing or the placeholder has no value. */
    public static String raw(Player p, String placeholder) {
        if (!Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) return "";
        Method m = method();
        if (m == null) return "";
        try {
            Object r = m.invoke(null, p, placeholder);
            if (r instanceof String s && !s.equals(placeholder)) return s;
        } catch (Throwable ignored) {
            // placeholder failed
        }
        return "";
    }

    /**
     * Replaces every %placeholder% in a MiniMessage format with its value. Legacy colour codes in the value (&a, section
     * sign) are converted to MiniMessage so they survive. Returns the text unchanged when PlaceholderAPI is missing.
     */
    public static String apply(Player p, String format) {
        if (format == null || format.indexOf('%') < 0 || !Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) return format;
        Method m = method();
        if (m == null) return format;
        Matcher mt = TOKEN.matcher(format);
        StringBuilder out = new StringBuilder();
        while (mt.find()) {
            String token = mt.group();
            String value = token;
            try {
                Object r = m.invoke(null, p, token);
                if (r instanceof String s) value = s;
            } catch (Throwable ignored) {
                // leave the token as it is
            }
            if (!value.equals(token)) {
                value = MiniMessage.miniMessage().serialize(
                        LegacyComponentSerializer.legacyAmpersand().deserialize(value.replace('\u00a7', '&')));
            }
            mt.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        mt.appendTail(out);
        return out.toString();
    }
}
