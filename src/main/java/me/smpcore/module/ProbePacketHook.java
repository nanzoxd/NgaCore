package me.smpcore.module;

import com.comphenix.protocol.PacketType;
import com.comphenix.protocol.ProtocolLibrary;
import com.comphenix.protocol.events.ListenerPriority;
import com.comphenix.protocol.events.PacketAdapter;
import com.comphenix.protocol.events.PacketEvent;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiPredicate;
import me.smpcore.SMPCore;
import org.bukkit.entity.Player;

/**
 * Reads the sign text a client sends back straight from the packet. That makes the probe invisible: the sign can be taken
 * away one tick after it opened, the client closes the screen by itself and still answers, and the answer is read here even
 * though the sign no longer exists on the server. Only loaded when ProtocolLib is installed (see KeybindProbeModule).
 */
final class ProbePacketHook {
    private final SMPCore plugin;
    private final PacketAdapter adapter;

    /** @param consumer gets the player and the sign lines; returns true when it was a probe answer (the packet is then dropped) */
    ProbePacketHook(SMPCore plugin, BiPredicate<Player, List<String>> consumer) {
        this.plugin = plugin;
        this.adapter = new PacketAdapter(plugin, ListenerPriority.LOWEST, PacketType.Play.Client.UPDATE_SIGN) {
            @Override
            public void onPacketReceiving(PacketEvent e) {
                Player p = e.getPlayer();
                if (p == null) return;
                String[] lines;
                try {
                    lines = e.getPacket().getStringArrays().read(0);
                } catch (Throwable t) {
                    return;
                }
                if (lines != null && consumer.test(p, Arrays.asList(lines.clone()))) e.setCancelled(true);
            }
        };
    }

    void register() {
        ProtocolLibrary.getProtocolManager().addPacketListener(adapter);
    }

    void unregister() {
        try {
            ProtocolLibrary.getProtocolManager().removePacketListener(adapter);
        } catch (Throwable ignored) {
            // shutting down
        }
    }
}
