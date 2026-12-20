package me.smpcore;

import java.util.List;

import me.smpcore.command.ChatCommands;
import me.smpcore.command.SmpCommand;
import me.smpcore.command.PunishCommand;
import me.smpcore.command.TempBanCommand;
import me.smpcore.gui.GuiListener;
import me.smpcore.gui.Feature;
import me.smpcore.gui.FeatureListMenu;
import me.smpcore.gui.Features;
import me.smpcore.module.ChatModule;
import me.smpcore.module.CooldownModule;
import me.smpcore.module.DamageLimiterModule;
import me.smpcore.module.DeathBanModule;
import me.smpcore.module.DimensionModule;
import me.smpcore.module.DragonModule;
import me.smpcore.module.PunishManager;
import me.smpcore.module.MoreTweaksModule;
import me.smpcore.module.TweaksModule;
import me.smpcore.module.XaeroModule;
import me.smpcore.module.EnchantModule;
import me.smpcore.module.GraceModule;
import me.smpcore.module.InstaRestockModule;
import me.smpcore.module.ItemBanModule;
import me.smpcore.module.NetheriteBanModule;
import me.smpcore.module.PotionModule;
import me.smpcore.module.PromptManager;
import me.smpcore.module.TempBanManager;
import me.smpcore.util.Msg;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

public final class SMPCore extends JavaPlugin {
    public PromptManager prompts;
    public TempBanManager tempBans;
    public me.smpcore.module.BanAnimation banAnimation;
    public PunishManager punish;
    private DragonModule dragon;
    public ItemBanModule itemBan;
    public NetheriteBanModule netherite;
    public GraceModule grace;
    public me.smpcore.module.SpawnModule spawn;
    public me.smpcore.module.ItemLimitModule itemLimit;
    public me.smpcore.module.AntiHealthHook antiHealth;
    public me.smpcore.module.StaffModule staff;
    public me.smpcore.module.RandomTpModule randomTp;
    public me.smpcore.module.GlideModule glide;
    private PotionModule potions;
    private EnchantModule enchants;
    public XaeroModule xaero;
    public me.smpcore.module.CombatModule combat;
    public me.smpcore.module.AnnounceModule announce;
    public me.smpcore.module.AntiWaterFightModule antiWater;
    public me.smpcore.module.DeathEffectsModule deathEffects;
    public me.smpcore.module.StringModule stringTools;
    public me.smpcore.module.ModBlockerModule modBlocker;
    public me.smpcore.module.KeybindProbeModule keybindProbes;
    public me.smpcore.module.RestartModule restart;
    public me.smpcore.module.CustomItemsModule customItems;
    public me.smpcore.module.EnderChestModule enderChest;
    public me.smpcore.module.GhastSummonModule ghastSummon;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        // a typo in config.yml would otherwise be "repaired" by saving defaults over it
        java.io.File configFile = new java.io.File(getDataFolder(), "config.yml");
        if (!me.smpcore.util.DataFile.readable(configFile, getLogger())) me.smpcore.util.DataFile.backup(configFile, getLogger());
        addMissingDefaults();
        me.smpcore.util.Heads.init(this);
        migrateLookAndFeel();
        migrateColours();
        migrateBanScreen();
        migrateCombatMessages();
        migrateNetheriteBan();
        migrateChatFormat();
        migrateJoinColours();
        migrateTeamTag();
        migrateNameGradient();
        migrateJoinWhite();
        migrateBlockedMods();
        migrateBrightColours();
        Msg.init(this);

        prompts = new PromptManager(this);
        tempBans = new TempBanManager(this);
        banAnimation = new me.smpcore.module.BanAnimation(this);
        punish = new PunishManager(this);
        dragon = new DragonModule(this);
        TweaksModule tweaks = new TweaksModule(this);
        itemBan = new ItemBanModule(this);
        itemLimit = new me.smpcore.module.ItemLimitModule(this);
        // Anti Health Indicator needs ProtocolLib; without it SMPCore simply runs without that feature
        if (org.bukkit.Bukkit.getPluginManager().getPlugin("ProtocolLib") != null) {
            try {
                antiHealth = new me.smpcore.module.AntiHealthHook(this);
            } catch (Throwable t) {
                getLogger().warning("Anti Health Indicator couldn't start (ProtocolLib problem): " + t);
            }
        }
        netherite = new NetheriteBanModule(this);
        potions = new PotionModule(this);
        enchants = new EnchantModule(this);
        ChatModule chat = new ChatModule(this);
        xaero = new XaeroModule(this);

        PluginManager pm = getServer().getPluginManager();
        pm.registerEvents(new GuiListener(), this);
        pm.registerEvents(prompts, this);
        pm.registerEvents(tempBans, this);
        pm.registerEvents(punish, this);
        pm.registerEvents(dragon, this);
        pm.registerEvents(tweaks, this);
        pm.registerEvents(new MoreTweaksModule(this), this);
        pm.registerEvents(itemBan, this);
        pm.registerEvents(itemLimit, this);
        pm.registerEvents(netherite, this);
        pm.registerEvents(new me.smpcore.module.MaceBanModule(this), this);
        pm.registerEvents(new InstaRestockModule(this), this);
        staff = new me.smpcore.module.StaffModule(this);
        pm.registerEvents(staff, this);
        spawn = new me.smpcore.module.SpawnModule(this);
        pm.registerEvents(spawn, this);
        glide = new me.smpcore.module.GlideModule(this);
        pm.registerEvents(glide, this);
        randomTp = new me.smpcore.module.RandomTpModule(this, glide);
        pm.registerEvents(randomTp, this);
        grace = new GraceModule(this);
        pm.registerEvents(grace, this);
        pm.registerEvents(potions, this);
        pm.registerEvents(enchants, this);
        pm.registerEvents(chat, this);
        pm.registerEvents(xaero, this);
        combat = new me.smpcore.module.CombatModule(this);
        pm.registerEvents(combat, this);
        antiWater = new me.smpcore.module.AntiWaterFightModule(this);
        pm.registerEvents(antiWater, this);
        deathEffects = new me.smpcore.module.DeathEffectsModule(this);
        pm.registerEvents(deathEffects, this);
        stringTools = new me.smpcore.module.StringModule(this);
        pm.registerEvents(stringTools, this);
        bind("string", stringTools);
        pm.registerEvents(new DamageLimiterModule(this), this);
        pm.registerEvents(new CooldownModule(this), this);
        pm.registerEvents(new DimensionModule(this), this);
        pm.registerEvents(new DeathBanModule(this), this);

        bind("smp", new SmpCommand(this));
        bind("settings", new SmpCommand(this));
        TempBanCommand tb = new TempBanCommand(this);
        bind("tempban", tb);
        // these replace the vanilla /ban and /pardon
        me.smpcore.command.BanCommand bc = new me.smpcore.command.BanCommand(this, tb);
        bind("ban", bc);
        bind("unban", bc);
        bind("pardon", bc);
        bind("punish", new PunishCommand(this));
        me.smpcore.command.StaffCommand stc = new me.smpcore.command.StaffCommand(this);
        for (String n : new String[] {"vanish", "freeze", "invsee", "endersee"}) bind(n, stc);
        me.smpcore.command.SpawnCommand sc = new me.smpcore.command.SpawnCommand(this);
        for (String n : new String[] {"spawn", "setspawn", "warp", "warps", "setwarp", "delwarp"}) bind(n, sc);
        PluginCommand pvp = getCommand("pvp");
        if (pvp != null) pvp.setExecutor(tweaks);
        ChatCommands cc = new ChatCommands(this, chat);
        bind("msg", cc);
        bind("reply", cc);
        announce = new me.smpcore.module.AnnounceModule(this);
        me.smpcore.command.AnnounceCommand ac = new me.smpcore.command.AnnounceCommand(this);
        bind("announce", ac);
        bind("broadcast", ac);

        modBlocker = new me.smpcore.module.ModBlockerModule(this);
        pm.registerEvents(modBlocker, this);
        keybindProbes = new me.smpcore.module.KeybindProbeModule(this, modBlocker);
        pm.registerEvents(keybindProbes, this);
        restart = new me.smpcore.module.RestartModule(this);
        pm.registerEvents(restart, this);
        customItems = new me.smpcore.module.CustomItemsModule(this);
        pm.registerEvents(customItems, this);
        enderChest = new me.smpcore.module.EnderChestModule(this);
        pm.registerEvents(enderChest, this);
        ghastSummon = new me.smpcore.module.GhastSummonModule(this, customItems);
        pm.registerEvents(ghastSummon, this);
        bind("restart", new me.smpcore.command.RestartCommand(this));
        bind("enchant", new me.smpcore.command.EnchantCommand(this));
        // Spigot / vanilla already own these labels: make sure ours win (same idea as /ban)
        for (String n : new String[] {"restart", "enchant"}) {
            PluginCommand pc = getCommand(n);
            if (pc == null) continue;
            try {
                getServer().getCommandMap().getKnownCommands().put(n, pc);
            } catch (Throwable t) {
                getLogger().warning("Could not take over /" + n + ": " + t);
            }
        }
    }

    @Override
    public void onDisable() {
        if (deathEffects != null) deathEffects.shutdown();
        // without our listeners an open menu would let its items be taken
        for (org.bukkit.entity.Player p : getServer().getOnlinePlayers()) {
            if (p.getOpenInventory().getTopInventory().getHolder() instanceof me.smpcore.gui.Gui) p.closeInventory();
        }
        if (randomTp != null) randomTp.shutdown();   // ends glides, releases chunk tickets
        if (keybindProbes != null) keybindProbes.shutdown();
        if (restart != null) restart.onShutdown();
        if (ghastSummon != null) ghastSummon.shutdown();
        if (customItems != null) customItems.shutdown();
        if (enderChest != null) enderChest.shutdown();
    }

    /** Servers upgrading from 1.1.x still have the old gray prefix saved: switch it to the new [ꜱᴍᴘ] one. */
    private void migrateLookAndFeel() {
        String old = getConfig().getString("prefix", "");
        if (old.contains("gradient:#EEEEEE") || old.isBlank()) {
            getConfig().set("prefix", getConfig().getDefaults() != null
                    ? getConfig().getDefaults().getString("prefix") : old);
            saveConfig();
        }
    }

    /** 1.3.0 ban screen: add the time left / appeal lines to a saved screen that doesn't have them. */
    /** 1.4.1: new "out of combat" messages and titles replace the old saved text once. */
    private void migrateCombatMessages() {
        var c = getConfig();
        if (c.getInt("combat.messages-version", 1) >= 3 || getConfig().getDefaults() == null) return;
        for (String k : new String[] {"ended", "ended-title", "ended-subtitle", "tagged-title", "tagged-subtitle", "safe-enter", "safe-leave",
                "rejoin-quit", "rejoin-expired", "rejoin-ok", "rejoin-ok-title", "rejoin-ok-subtitle", "rejoin-late", "rejoin-late-title", "rejoin-late-subtitle"}) {
            String def = getConfig().getDefaults().getString("combat.messages." + k);
            if (def != null) c.set("combat.messages." + k, def);
        }
        c.set("combat.messages-version", 3);
        saveConfig();
    }

    /** 1.6.0: the chat format becomes "[head] name : message" (gray name, white message). Replaces the old default once. */
    private void migrateJoinColours() {
        var c = getConfig();
        if (c.getInt("chat.join-leave-version", 1) >= 2 || c.getDefaults() == null) return;
        String[][] old = {
            {"join-bracket", "<#55FF7F>[+] <phead><gray><player>"},
            {"leave-bracket", "<#FF5555>[-] <phead><gray><player>"},
            {"join", "<#55FF7F>→ <phead><#cdd5e3><player> <#9babc7>joined"},
            {"leave", "<#FF5555>← <phead><#cdd5e3><player> <#9babc7>left"}};
        for (String[] o : old) {
            String path = "chat.messages." + o[0];
            String cur = c.getString(path);
            if (cur != null && (cur.equals(o[1]) || cur.equals(o[1].replace("<phead>", "")))) {
                c.set(path, c.getDefaults().getString(path));
            }
        }
        c.set("chat.join-leave-version", 2);
        saveConfig();
    }

    /**
     * Keeps updates painless: replace only the jar. Every setting this version adds that is missing from the saved
     * config.yml is added with its default; nothing you already have is changed or removed.
     */
    private static boolean userMap(org.bukkit.configuration.file.FileConfiguration cfg, String key, String section) {
        return key.startsWith(section + ".") && cfg.contains(section, true);
    }

    private void addMissingDefaults() {
        var cfg = getConfig();
        var def = cfg.getDefaults();
        if (def == null) return;
        boolean changed = false;
        for (String key : def.getKeys(true)) {
            if (def.isConfigurationSection(key)) continue;
            // presets are yours to edit: a preset you deleted or renamed must not come back
            if (key.startsWith("death-effects.presets.") && cfg.isConfigurationSection("death-effects.presets")) continue;
            // same for the other lists you manage yourself
            if (userMap(cfg, key, "punish.escalation") || userMap(cfg, key, "tempban.presets")
                    || userMap(cfg, key, "announce.presets")) continue;
            if (!cfg.contains(key, true)) {
                cfg.set(key, def.get(key));
                changed = true;
            }
        }
        if (changed) saveConfig();
    }

    /**
     * 1.8.0: Advanced XRay and Baritone (UI) join the blocklist. Entries are only ADDED, once: nothing you have is changed, and
     * an entry you remove later in /smp -> Mod Blocker stays removed.
     */
    private void migrateBlockedMods() {
        var c = getConfig();
        if (c.getInt("mod-blocker.list-version", 1) >= 2) return;
        List<String> blocked = new java.util.ArrayList<>(c.getStringList("mod-blocker.blocked"));
        for (String name : new String[] {"xray", "baritone", "baritoneui"}) {
            if (blocked.stream().noneMatch(b -> b.equalsIgnoreCase(name))) blocked.add(name);
        }
        c.set("mod-blocker.blocked", blocked);

        List<java.util.Map<?, ?>> probes = new java.util.ArrayList<>(c.getMapList("mod-blocker.probes.list"));
        java.util.Set<String> have = new java.util.HashSet<>();
        for (java.util.Map<?, ?> m : probes) if (m.get("key") != null) have.add(String.valueOf(m.get("key")));
        String[][] add = {
                {"xray.config.toggle", "Advanced XRay"}, {"xray.config.open", "Advanced XRay"}, {"xray.mod_name", "Advanced XRay"},
                {"key.baritoneui.open", "Baritone UI"}, {"key.category.baritoneui.baritoneui", "Baritone UI"}};
        for (String[] e : add) {
            if (!have.add(e[0])) continue;
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("key", e[0]);
            m.put("mod", e[1]);
            m.put("enabled", true);
            probes.add(m);
        }
        c.set("mod-blocker.probes.list", probes);
        c.set("mod-blocker.list-version", 2);
        saveConfig();
    }

    /**
     * 1.8.0 brighter colours. config.yml is never overwritten, so a text is only updated when it is still EXACTLY the 1.7.0
     * default (kept in legacy/config-1.7.0.yml). Anything you edited, even by one character, is left alone.
     */
    private void migrateBrightColours() {
        var c = getConfig();
        if (c.getInt("colour-version", 1) >= 2) return;
        var def = c.getDefaults();
        if (def == null) return;
        java.io.InputStream in = getResource("legacy/config-1.7.0.yml");
        if (in == null) return;
        org.bukkit.configuration.file.YamlConfiguration old;
        try (java.io.Reader r = new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8)) {
            old = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(r);
        } catch (java.io.IOException | RuntimeException ex) {
            getLogger().warning("Could not read the old defaults, colours left as they are: " + ex.getMessage());
            return;
        }
        int updated = 0;
        for (String key : old.getKeys(true)) {
            Object was = old.get(key);
            boolean text = was instanceof String || (was instanceof List<?> l && !l.isEmpty() && l.stream().allMatch(String.class::isInstance));
            if (!text) continue;
            Object now = def.get(key);
            if (now == null || now.equals(was) || !was.equals(c.get(key))) continue;
            c.set(key, now);
            updated++;
        }
        c.set("colour-version", 2);
        saveConfig();
        if (updated > 0) getLogger().info("Brighter colours applied to " + updated + " untouched default texts (your edited texts were not changed).");
    }

    /** Join / leave texts: the head and the name stay white, only the [+] / [-] and the word are green / red. */
    private void migrateJoinWhite() {
        var c = getConfig();
        if (c.getInt("chat.join-leave-version", 1) >= 3 || c.getDefaults() == null) return;
        String[][] old = {
            {"join-bracket", "<#55FF7F>[+] <phead><player> joined"},
            {"leave-bracket", "<#FF5555>[-] <phead><player> left"},
            {"join", "<#55FF7F>→ <phead><player> joined"},
            {"leave", "<#FF5555>← <phead><player> left"}};
        for (String[] o : old) {
            String path = "chat.messages." + o[0];
            if (o[1].equals(c.getString(path))) c.set(path, c.getDefaults().getString(path));
        }
        c.set("chat.join-leave-version", 3);
        saveConfig();
    }

    /** Adds <teamtag> and <chatsuffix> to a chat format that is still one of the earlier defaults. */
    private void migrateTeamTag() {
        var c = getConfig();
        if (c.getInt("chat.format-version", 1) >= 4) return;
        String cur = c.getString("chat.format.text", "");
        if ("<phead><gray><player> : <white><message>".equals(cur) || "<phead><teamtag><gray><player> : <white><message>".equals(cur)) {
            c.set("chat.format.text", "<phead><teamtag><gray><player><chatsuffix> : <white><message>");
        }
        c.set("chat.format-version", 4);
        saveConfig();
    }

    /** Names get the grey gradient: only a format that is still the earlier default is changed. */
    private void migrateNameGradient() {
        var c = getConfig();
        if (c.getInt("chat.format-version", 1) >= 5 || c.getDefaults() == null) return;
        if ("<phead><teamtag><gray><player><chatsuffix> : <white><message>".equals(c.getString("chat.format.text", ""))) {
            c.set("chat.format.text", c.getDefaults().getString("chat.format.text"));
        }
        c.set("chat.format-version", 5);
        saveConfig();
    }

    private void migrateChatFormat() {
        var c = getConfig();
        if (c.getInt("chat.format-version", 1) >= 2 || getConfig().getDefaults() == null) return;
        String old = c.getString("chat.format.text", "");
        if (old.equals("<#9babc7><player> <#cdd5e3>› <#cdd5e3><message>") || old.isBlank()) {
            c.set("chat.format.text", getConfig().getDefaults().getString("chat.format.text"));
        }
        c.set("chat.format-version", 2);
        saveConfig();
    }

    private void migrateBanScreen() {
        var c = getConfig();
        if (c.getInt("tempban.screen-version", 1) >= 2 || getConfig().getDefaults() == null) return;
        c.set("tempban.screen", getConfig().getDefaults().getStringList("tempban.screen"));
        c.set("tempban.screen-version", 2);
        saveConfig();
    }

    /** 1.3.0 blue theme: recolour messages already saved in config.yml and set the new prefix. */
    private void migrateColours() {
        var c = getConfig();
        if (c.getInt("theme-version", 1) >= 2) return;
        String[][] map = {{"#3a5a73", "#052e74"}, {"#6d93ab", "#6981ab"}, {"#abc4d1", "#9babc7"}, {"#e3dccf", "#cdd5e3"},
                {"#f2ede4", "#cdd5e3"}, {"#E8847C", "#FF5555"}, {"#EBB071", "#FFAA33"}, {"#F2DC84", "#FFE45C"},
                {"#97D69A", "#55FF7F"}, {"#8FC3E0", "#55B8FF"}};
        for (String key : c.getKeys(true)) {
            Object v = c.get(key);
            if (!(v instanceof String str) || key.equals("prefix")) continue;
            String n = str;
            for (String[] m : map) n = n.replaceAll("(?i)" + java.util.regex.Pattern.quote(m[0]), m[1]);
            n = n.replace("<#FFAA33>[MSG]", "<#850120>[MSG]");
            if (!n.equals(str)) c.set(key, n);
        }
        if (getConfig().getDefaults() != null) c.set("prefix", getConfig().getDefaults().getString("prefix"));
        if ("Grace".equals(c.getString("grace.scoreboard.title"))) c.set("grace.scoreboard.title", "ɢʀᴀᴄᴇ");
        c.set("theme-version", 2);
        saveConfig();
    }

    /**
     * Before 1.3.0 the Netherite menu used the item-ban list (which also blocked holding, using and picking up).
     * Move armour and tools to the new smithing-only list and clear every netherite entry from the item-ban list.
     */
    private void migrateNetheriteBan() {
        var c = getConfig();
        if (c.getBoolean("netherite-ban.migrated", false)) return;
        List<String> old = c.getStringList("item-ban.banned");
        List<String> keep = new java.util.ArrayList<>();
        java.util.Set<String> moved = new java.util.TreeSet<>(c.getStringList("netherite-ban.items"));
        for (String s : old) {
            String n = s.toUpperCase();
            if (n.startsWith("NETHERITE_") || n.equals("ANCIENT_DEBRIS")) {
                if (!n.endsWith("_INGOT") && !n.endsWith("_SCRAP") && !n.endsWith("_BLOCK") && !n.contains("TEMPLATE")
                        && !n.equals("ANCIENT_DEBRIS")) moved.add(n);
            } else {
                keep.add(s);
            }
        }
        c.set("item-ban.banned", keep);
        c.set("netherite-ban.items", new java.util.ArrayList<>(moved));
        c.set("netherite-ban.migrated", true);
        saveConfig();
    }

    private void bind(String name, TabExecutor ex) {
        PluginCommand c = getCommand(name);
        if (c != null) {
            c.setExecutor(ex);
            c.setTabCompleter(ex);
        }
    }

    public void openMain(Player p) {
        List<Feature> features = Features.all(this, potions, enchants);
        new FeatureListMenu(this, p, "Settings", () -> features, null).open();
    }

    /** @return false when config.yml has a YAML error; the settings in memory are then kept. */
    public boolean reload() {
        if (!me.smpcore.util.DataFile.readable(new java.io.File(getDataFolder(), "config.yml"), getLogger())) return false;
        reloadConfig();
        Msg.init(this);
        tempBans.load();
        itemBan.load();
        itemLimit.load();
        spawn.load();
        combat.load();
        netherite.load();
        punish.load();
        modBlocker.load();
        dragon.applyAll();
        xaero.applyAll();
        randomTp.settingsChanged();
        return true;
    }
}
