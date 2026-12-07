package me.smpcore.module;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerCommon;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.nbt.NBTByte;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.nbt.NBTCompound;
import com.github.retrooper.packetevents.protocol.nbt.NBTList;
import com.github.retrooper.packetevents.protocol.nbt.NBTString;
import com.github.retrooper.packetevents.protocol.nbt.NBTType;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.world.blockentity.BlockEntityTypes;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientUpdateSign;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockEntityData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerOpenSignEditor;
import java.util.List;
import java.util.UUID;
import me.smpcore.SMPCore;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

/**
 * Everything that touches PacketEvents, kept in one class so SMPCore still starts when PacketEvents is not installed
 * (KeybindProbeModule only loads this class inside a try/catch).
 *
 * Same method as FreecamGuard: the sign is never a real block. A fake sign is sent to the player with packets only
 * (block change + block entity data + open editor), the answer is read straight from the UPDATE_SIGN packet and that
 * packet is dropped, so the server never sees it.
 */
final class ProbePackets {
    /** One thing on a sign line: a translation key (with a short fallback) or a keybinding. */
    record Part(String text, boolean lang) {}

    /** Called on the network thread for every sign answer. */
    interface Handler {
        /** @return true when this player has a probe running */
        boolean pending(UUID id);

        /** @return true when the packet was the answer to a probe (it is then dropped) */
        boolean onAnswer(UUID id, int x, int y, int z, String[] lines);
    }

    private final PacketListenerAbstract listener;
    private PacketListenerCommon registered;
    /** 1.21.5 and newer send sign text as NBT components, older versions as JSON strings. */
    private final boolean nbtText = detectNbtText();

    ProbePackets(SMPCore plugin, Handler handler) {
        this.listener = new PacketListenerAbstract(PacketListenerPriority.HIGHEST) {
            @Override
            public void onPacketReceive(PacketReceiveEvent event) {
                if (event.getPacketType() != PacketType.Play.Client.UPDATE_SIGN) return;
                try {
                    if (event.getUser() == null) return;
                    UUID id = event.getUser().getUUID();
                    if (id == null || !handler.pending(id)) return;
                    WrapperPlayClientUpdateSign w = new WrapperPlayClientUpdateSign(event);
                    Vector3i pos = w.getBlockPosition();
                    if (handler.onAnswer(id, pos.getX(), pos.getY(), pos.getZ(), w.getTextLines())) event.setCancelled(true);
                } catch (Throwable t) {
                    plugin.getLogger().warning("Keybind probe could not read a sign packet: " + t);
                }
            }
        };
    }

    void register() {
        registered = PacketEvents.getAPI().getEventManager().registerListener(listener);
    }

    void unregister() {
        try {
            if (registered != null) PacketEvents.getAPI().getEventManager().unregisterListener(registered);
        } catch (Throwable ignored) {
            // shutting down
        }
    }

    /**
     * True when the player's client is older than 1.19.4, e.g. a 1.16 client joining through ViaVersion. Those clients
     * don't know the translation "fallback" and show the raw key for a missing translation, so the sign check must not
     * judge them by it. Asks PacketEvents first, then ViaVersion. False when the version can't be told.
     */
    boolean legacyClient(Player p) {
        try {
            ClientVersion v = PacketEvents.getAPI().getPlayerManager().getClientVersion(p);
            if (v != null && v != ClientVersion.UNKNOWN) return v.isOlderThan(ClientVersion.V_1_19_4);
        } catch (Throwable ignored) {
            // fall through to ViaVersion
        }
        try {
            Class<?> via = Class.forName("com.viaversion.viaversion.api.Via");
            Object api = via.getMethod("getAPI").invoke(null);
            Class<?> apiType = Class.forName("com.viaversion.viaversion.api.ViaAPI");
            Object protocol = apiType.getMethod("getPlayerVersion", UUID.class).invoke(api, p.getUniqueId());
            // 762 = 1.19.4
            if (protocol instanceof Integer i && i > 0) return i < 762;
        } catch (Throwable ignored) {
            // ViaVersion not installed
        }
        return false;
    }

    /** Shows the fake sign editor to the player. Call on the main thread. */
    void open(Player p, int x, int y, int z, List<List<Part>> lines, String token, String sep) {
        Vector3i pos = new Vector3i(x, y, z);
        var pm = PacketEvents.getAPI().getPlayerManager();
        int signId = WrappedBlockState.getDefaultState(StateTypes.OAK_SIGN).getGlobalId();
        pm.sendPacket(p, new WrapperPlayServerBlockChange(pos, signId));
        pm.sendPacket(p, new WrapperPlayServerBlockEntityData(pos, BlockEntityTypes.SIGN, signNbt(lines, token, sep)));
        pm.sendPacket(p, new WrapperPlayServerOpenSignEditor(pos, true));
    }

    // ---------------------------------------------------------------- sign data

    private NBTCompound signNbt(List<List<Part>> lines, String token, String sep) {
        NBTCompound root = new NBTCompound();
        root.setTag("front_text", side(lines, token, sep));
        root.setTag("back_text", side(List.of(), token, sep));
        root.setTag("is_waxed", new NBTByte((byte) 0));
        return root;
    }

    private NBTCompound side(List<List<Part>> lines, String token, String sep) {
        NBTCompound s = new NBTCompound();
        if (nbtText) {
            NBTList<NBTCompound> msgs = new NBTList<>(NBTType.COMPOUND);
            for (int i = 0; i < 4; i++) msgs.addTag(lineNbt(i < lines.size() ? lines.get(i) : List.of(), token, sep));
            s.setTag("messages", msgs);
        } else {
            NBTList<NBTString> msgs = new NBTList<>(NBTType.STRING);
            for (int i = 0; i < 4; i++) msgs.addTag(new NBTString(lineJson(i < lines.size() ? lines.get(i) : List.of(), token, sep)));
            s.setTag("messages", msgs);
        }
        s.setTag("color", new NBTString("black"));
        s.setTag("has_glowing_text", new NBTByte((byte) 0));
        return s;
    }

    private static NBTCompound lineNbt(List<Part> parts, String token, String sep) {
        NBTCompound c = new NBTCompound();
        c.setTag("text", new NBTString(""));
        if (parts.isEmpty()) return c;
        NBTList<NBTCompound> extra = new NBTList<>(NBTType.COMPOUND);
        for (int j = 0; j < parts.size(); j++) {
            if (j > 0) {
                NBTCompound s = new NBTCompound();
                s.setTag("text", new NBTString(sep));
                extra.addTag(s);
            }
            Part p = parts.get(j);
            NBTCompound t = new NBTCompound();
            if (p.lang()) {
                t.setTag("translate", new NBTString(p.text()));
                t.setTag("fallback", new NBTString(token));
            } else {
                t.setTag("keybind", new NBTString(p.text()));
            }
            extra.addTag(t);
        }
        c.setTag("extra", extra);
        return c;
    }

    private static String lineJson(List<Part> parts, String token, String sep) {
        if (parts.isEmpty()) return "{\"text\":\"\"}";
        StringBuilder sb = new StringBuilder("{\"text\":\"\",\"extra\":[");
        for (int j = 0; j < parts.size(); j++) {
            if (j > 0) sb.append(",{\"text\":\"").append(esc(sep)).append("\"},");
            Part p = parts.get(j);
            if (p.lang()) sb.append("{\"translate\":\"").append(esc(p.text())).append("\",\"fallback\":\"").append(esc(token)).append("\"}");
            else sb.append("{\"keybind\":\"").append(esc(p.text())).append("\"}");
        }
        return sb.append("]}").toString();
    }

    private static String esc(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        return b.toString();
    }

    private static boolean detectNbtText() {
        try {
            String[] v = Bukkit.getMinecraftVersion().split("[.\\-]");
            int a = num(v, 0);
            int b = num(v, 1);
            int c = num(v, 2);
            if (a > 1) return true; // 26.x and later
            return b > 21 || (b == 21 && c >= 5);
        } catch (Throwable t) {
            return true;
        }
    }

    private static int num(String[] v, int i) {
        if (i >= v.length) return 0;
        try {
            return Integer.parseInt(v[i]);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
