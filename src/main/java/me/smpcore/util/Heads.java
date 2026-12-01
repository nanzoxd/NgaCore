package me.smpcore.util;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * Player head sprite for chat text (needs a 1.21.9+ server and client). Empty when unsupported.
 * The skin comes from the player's profile and, on cracked (offline mode) servers, from SkinsRestorer,
 * so the head shows the skin they really wear. The head is always white so a green join line doesn't tint it.
 */
public final class Heads {
    private Heads() {}

    private static final boolean SUPPORTED = detect();
    private static final long REFRESH_MS = 60_000;
    private static final Map<UUID, Skin> SR = new ConcurrentHashMap<>();
    private static final Set<UUID> FETCHING = ConcurrentHashMap.newKeySet();
    private static Plugin plugin;

    private record Skin(String value, String signature, long at) {}

    private static boolean detect() {
        try {
            Class.forName("net.kyori.adventure.text.object.ObjectContents");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static void init(Plugin pl) {
        plugin = pl;
    }

    public static void forget(UUID id) {
        SR.remove(id);
    }

    /** Reads the skin SkinsRestorer has for the player. Safe to call from any thread, returns null without SkinsRestorer. */
    private static Skin fetch(UUID id, String name) {
        long now = System.currentTimeMillis();
        try {
            if (!Bukkit.getPluginManager().isPluginEnabled("SkinsRestorer")) return null;
            Object api = Class.forName("net.skinsrestorer.api.SkinsRestorerProvider").getMethod("get").invoke(null);
            Object storage = Class.forName("net.skinsrestorer.api.SkinsRestorer").getMethod("getPlayerStorage").invoke(api);
            Object res = Class.forName("net.skinsrestorer.api.storage.PlayerStorage")
                    .getMethod("getSkinForPlayer", UUID.class, String.class).invoke(storage, id, name);
            if (res instanceof Optional<?> o && o.isPresent()) {
                Object prop = o.get();
                Class<?> pc = Class.forName("net.skinsrestorer.api.property.SkinProperty");
                String value = (String) pc.getMethod("getValue").invoke(prop);
                String sig = (String) pc.getMethod("getSignature").invoke(prop);
                return new Skin(value, sig, now);
            }
        } catch (Throwable ignored) {
            // SkinsRestorer missing, not ready or no skin
        }
        return new Skin(null, null, now);
    }

    /** Makes sure a skin is known right now (used on join, so the join message already has the right head). */
    public static void ensure(Player p) {
        if (!SUPPORTED || SR.containsKey(p.getUniqueId())) return;
        SR.put(p.getUniqueId(), fetch(p.getUniqueId(), p.getName()));
    }

    private static void refresh(Player p) {
        if (plugin == null || !plugin.isEnabled()) return;
        UUID id = p.getUniqueId();
        Skin cur = SR.get(id);
        if (cur != null && System.currentTimeMillis() - cur.at() < REFRESH_MS) return;
        if (!FETCHING.add(id)) return;
        String name = p.getName();
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                SR.put(id, fetch(id, name));
            } finally {
                FETCHING.remove(id);
            }
        });
    }

    /** The head followed by a space, or an empty component if heads aren't supported here. */
    public static Component of(Player p) {
        if (!SUPPORTED || p == null) return Component.empty();
        try {
            refresh(p);
            Skin sk = SR.get(p.getUniqueId());
            String value = sk == null ? null : sk.value();
            String sig = sk == null ? null : sk.signature();
            if (value == null) {
                for (com.destroystokyo.paper.profile.ProfileProperty pp : p.getPlayerProfile().getProperties()) {
                    if ("textures".equals(pp.getName())) {
                        value = pp.getValue();
                        sig = pp.getSignature();
                        break;
                    }
                }
            }
            return Impl.build(p.getUniqueId(), p.getName(), value, sig);
        } catch (Throwable t) {
            return Component.empty();
        }
    }

    /** Separate class so the new Adventure types are only loaded when they exist. */
    private static final class Impl {
        static Component build(UUID id, String name, String value, String sig) {
            var b = net.kyori.adventure.text.object.ObjectContents.playerHead().id(id).name(name);
            if (value != null) {
                b.profileProperty(net.kyori.adventure.text.object.PlayerHeadObjectContents.ProfileProperty
                        .property("textures", value, sig));
            }
            return Component.text().color(NamedTextColor.WHITE)
                    .append(Component.object(b.build()))
                    .append(Component.space())
                    .build();
        }
    }
}
