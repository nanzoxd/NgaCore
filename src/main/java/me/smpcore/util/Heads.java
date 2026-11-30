package me.smpcore.util;

import java.util.UUID;
import net.kyori.adventure.text.Component;

/** Player head sprite for chat text (needs a 1.21.9+ server and client). Empty when unsupported. */
public final class Heads {
    private Heads() {}

    private static final boolean SUPPORTED = detect();

    private static boolean detect() {
        try {
            Class.forName("net.kyori.adventure.text.object.ObjectContents");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** The head followed by a space, or an empty component if heads aren't supported here. */
    public static Component of(UUID id) {
        if (!SUPPORTED) return Component.empty();
        try {
            return Impl.build(id);
        } catch (Throwable t) {
            return Component.empty();
        }
    }

    /** Separate class so the new Adventure types are only loaded when they exist. */
    private static final class Impl {
        static Component build(UUID id) {
            return Component.text()
                    .append(Component.object(net.kyori.adventure.text.object.ObjectContents.playerHead(id)))
                    .append(Component.space())
                    .build();
        }
    }
}
