package me.smpcore.module;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.Consumable;
import io.papermc.paper.datacomponent.item.ItemAttributeModifiers;
import io.papermc.paper.datacomponent.item.UseCooldown;
import io.papermc.paper.datacomponent.item.consumable.ConsumeEffect;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import me.smpcore.SMPCore;
import me.smpcore.util.Msg;
import me.smpcore.util.Theme;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import org.bukkit.entity.AbstractHorse;
import org.bukkit.entity.Steerable;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;

/**
 * Custom items (config section {@code custom-items}):
 * <ul>
 *   <li><b>Golden Head</b>: a player head that is eaten instantly, gives absorption hearts and has its own cooldown.</li>
 *   <li><b>Flash Saddle</b>: a saddle that makes the mob wearing it faster while someone rides it.</li>
 *   <li><b>Flash Harness</b>: a happy ghast harness that makes the ghast faster while someone rides it.</li>
 * </ul>
 * Items are recognised by a tag in their data, never by name, so renaming them in an anvil changes nothing.
 */
public final class CustomItemsModule implements Listener {
    public static final String GOLDEN_HEAD = "golden-head";
    public static final String FLASH_SADDLE = "flash-saddle";
    public static final String FLASH_HARNESS = "flash-harness";
    /** Same as the Flash Harness, and it can also summon ghasts. */
    public static final String SUMMON_HARNESS = "summon-harness";
    public static final List<String> IDS = List.of(GOLDEN_HEAD, FLASH_SADDLE, FLASH_HARNESS, SUMMON_HARNESS);

    public static boolean isHarness(String id) {
        return FLASH_HARNESS.equals(id) || SUMMON_HARNESS.equals(id);
    }

    private static final String ROOT = "custom-items.";

    private final SMPCore plugin;
    private final NamespacedKey idKey;
    private final NamespacedKey speedKey;
    private final NamespacedKey healthKey;
    private final NamespacedKey jumpKey;
    private final NamespacedKey usesKey;
    private final NamespacedKey maxUsesKey;
    /** Mobs wearing a Flash item right now (they carry the health bonus and take less damage). */
    private final Set<UUID> worn = new HashSet<>();
    /** Mobs that currently carry our speed modifier. */
    private final Set<UUID> boosted = new HashSet<>();
    /** Mounts wearing a Flash Saddle that are ridden right now (kept from sinking in water). */
    private final Set<UUID> floaters = new HashSet<>();
    private final BukkitTask task;
    private final BukkitTask floatTask;

    public CustomItemsModule(SMPCore plugin) {
        this.plugin = plugin;
        this.idKey = new NamespacedKey(plugin, "custom_item");
        this.speedKey = new NamespacedKey(plugin, "flash_speed");
        this.healthKey = new NamespacedKey(plugin, "flash_health");
        this.jumpKey = new NamespacedKey(plugin, "flash_jump");
        this.usesKey = new NamespacedKey(plugin, "summons_left");
        this.maxUsesKey = new NamespacedKey(plugin, "summons_max");
        // every 5 ticks: look at what the riders sit on (cheap, one lookup per online player)
        this.task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 5L);
        // every tick, but only for ridden Flash Saddle mounts: a submerged mount is nudged up, never boosted sideways
        this.floatTask = Bukkit.getScheduler().runTaskTimer(plugin, this::keepAfloat, 20L, 1L);
    }

    public void shutdown() {
        task.cancel();
        floatTask.cancel();
        floaters.clear();
        Set<UUID> all = new HashSet<>(boosted);
        all.addAll(worn);
        for (UUID id : all) {
            if (Bukkit.getEntity(id) instanceof LivingEntity mob) {
                apply(mob, 1.0, 1.0);
                applyHealth(mob, null, false);
            }
        }
        boosted.clear();
        worn.clear();
    }

    // ------------------------------------------------------------------ config helpers

    public boolean enabled(String id) {
        return plugin.getConfig().getBoolean(ROOT + id + ".enabled", true);
    }

    public static String label(String id) {
        return switch (id) {
            case GOLDEN_HEAD -> "Golden Head";
            case FLASH_SADDLE -> "Flash Saddle";
            case FLASH_HARNESS -> "Flash Harness";
            case SUMMON_HARNESS -> "Summon Harness";
            default -> id;
        };
    }

    /** "golden_head" / "Golden-Head" -> "golden-head"; null when it is not one of ours. */
    public static String normalize(String in) {
        if (in == null) return null;
        String s = in.toLowerCase().replace('_', '-');
        return IDS.contains(s) ? s : null;
    }

    private double speedMultiplier(String id) {
        double m = plugin.getConfig().getDouble(ROOT + statsOf(id) + ".speed-multiplier", 2.0);
        return Math.max(0.1, Math.min(20.0, m));
    }

    /** Both harnesses share one set of speed, health and protection settings (the Flash Harness ones). */
    private static String statsOf(String id) {
        return isHarness(id) ? FLASH_HARNESS : id;
    }

    /** Extra max health for a mob wearing this item, in percent. */
    private double healthBonus(String id) {
        return Math.max(0, Math.min(500, plugin.getConfig().getDouble(ROOT + statsOf(id) + ".health-bonus-percent", 50)));
    }

    /** Damage a mob wearing this item does not take, in percent. */
    private double damageReduction(String id) {
        return Math.max(0, Math.min(90, plugin.getConfig().getDouble(ROOT + statsOf(id) + ".damage-reduction-percent", 25)));
    }

    /** Flash Saddle: the mount stays on the water surface instead of sinking while ridden. */
    private boolean noSink() {
        return plugin.getConfig().getBoolean(ROOT + FLASH_SADDLE + ".no-sink", true);
    }

    /** Jump strength multiplier of a mob wearing the Flash Saddle (horses, donkeys, mules ...). */
    private double jumpMultiplier() {
        return Math.max(0.1, Math.min(10.0, plugin.getConfig().getDouble(ROOT + FLASH_SADDLE + ".jump-multiplier", 1.5)));
    }

    // ------------------------------------------------------------------ items

    /** The custom item id stored in the stack, or null for any other item. */
    public String idOf(ItemStack item) {
        if (item == null || item.getType().isAir() || !item.hasItemMeta()) return null;
        return item.getItemMeta().getPersistentDataContainer().get(idKey, PersistentDataType.STRING);
    }

    public ItemStack create(String id, int amount) {
        return switch (id) {
            case GOLDEN_HEAD -> goldenHead(amount);
            case FLASH_SADDLE -> flashSaddle();
            case FLASH_HARNESS -> buildHarness(FLASH_HARNESS, 0, 0);
            case SUMMON_HARNESS -> harnessWith(summonUses(), summonUses());
            default -> null;
        };
    }

    private String fmt(double d) {
        return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d);
    }

    // ---- lore style: grey label, coloured symbol, yellow value, one header and a footer ----
    private static final String SC_FROM = "abcdefghijklmnopqrstuvwxyz";
    private static final String SC_TO = "ᴀʙᴄᴅᴇꜰɢʜɪᴊᴋʟᴍɴᴏᴘǫʀꜱᴛᴜᴠᴡxʏᴢ";

    /** 95 -> "1:35", 3700 -> "1:01:40". */
    public static String clock(long seconds) {
        long h = seconds / 3600, m = (seconds % 3600) / 60, s = seconds % 60;
        return h > 0 ? String.format("%d:%02d:%02d", h, m, s) : String.format("%d:%02d", m, s);
    }

    /** Small caps: "Golden Head" -> "ɢᴏʟᴅᴇɴ ʜᴇᴀᴅ". Digits and symbols stay as they are. */
    public static String sc(String in) {
        StringBuilder b = new StringBuilder(in.length());
        for (char c : in.toCharArray()) {
            int i = SC_FROM.indexOf(Character.toLowerCase(c));
            b.append(i >= 0 ? SC_TO.charAt(i) : c);
        }
        return b.toString();
    }

    private static final String DOT = "●";
    private static final String AMBER = "#FFB347", ROSE = "#FF6B81", CYAN = "#4DD0E1", SKY = "#4DA6FF",
            MINT = "#5EEAA0", SUN = "#FFC857";

    private static net.kyori.adventure.text.Component stat(String color, String symbol, String label, String value) {
        return Theme.parse("<" + color + ">" + symbol + " <#9FD3FF>" + sc(label) + " <#F2F4F8>" + sc(value));
    }

    private static net.kyori.adventure.text.Component text(String s) {
        return Theme.parse("<#FFA6C9>" + sc(s));
    }

    private static net.kyori.adventure.text.Component header(String s) {
        return Theme.parse("<#FF6B81><bold>" + sc(s) + "</bold>");
    }

    private ItemStack goldenHead(int amount) {
        var c = plugin.getConfig();
        int hearts = Math.max(0, Math.min(40, c.getInt(ROOT + GOLDEN_HEAD + ".absorption-hearts", 4)));
        int seconds = Math.max(1, c.getInt(ROOT + GOLDEN_HEAD + ".absorption-seconds", 120));
        int regenLevel = Math.max(0, Math.min(10, c.getInt(ROOT + GOLDEN_HEAD + ".regeneration-level", 2)));
        int regenSeconds = Math.max(1, c.getInt(ROOT + GOLDEN_HEAD + ".regeneration-seconds", 10));
        double cooldown = Math.max(0, c.getDouble(ROOT + GOLDEN_HEAD + ".cooldown-seconds", 20));
        double eat = Math.max(0, c.getDouble(ROOT + GOLDEN_HEAD + ".eat-seconds", 0));

        ItemStack item = new ItemStack(Material.PLAYER_HEAD, Math.max(1, amount));

        // eaten like food; 0 seconds = instant. The effects are part of the item, like a vanilla golden apple.
        List<ConsumeEffect> effects = new ArrayList<>();
        List<PotionEffect> potion = new ArrayList<>();
        if (hearts > 0) {
            // Absorption gives 2 hearts per level: 4 hearts = amplifier 1 (Absorption II)
            int amp = Math.max(0, hearts / 2 - 1);
            potion.add(new PotionEffect(PotionEffectType.ABSORPTION, seconds * 20, amp));
        }
        if (regenLevel > 0) {
            potion.add(new PotionEffect(PotionEffectType.REGENERATION, regenSeconds * 20, regenLevel - 1));
        }
        if (!potion.isEmpty()) effects.add(ConsumeEffect.applyStatusEffects(potion, 1.0f));
        item.setData(DataComponentTypes.CONSUMABLE, Consumable.consumable()
                .consumeSeconds((float) eat)
                .addEffects(effects)
                .hasConsumeParticles(false)
                .build());

        // own cooldown group, so other player heads are not put on cooldown too
        if (cooldown > 0) {
            item.setData(DataComponentTypes.USE_COOLDOWN, UseCooldown.useCooldown((float) cooldown)
                    .cooldownGroup(new NamespacedKey(plugin, "golden_head"))
                    .build());
        }

        // block reach 0 while held, so the head can never be placed (same trick as the GoldenHeads plugin)
        item.setData(DataComponentTypes.ATTRIBUTE_MODIFIERS, ItemAttributeModifiers.itemAttributes()
                .addModifier(Attribute.BLOCK_INTERACTION_RANGE,
                        new AttributeModifier(new NamespacedKey(plugin, "golden_head"), -1.0, AttributeModifier.Operation.MULTIPLY_SCALAR_1))
                .build());

        ItemMeta meta = item.getItemMeta();
        if (meta instanceof SkullMeta skull) {
            String owner = c.getString(ROOT + GOLDEN_HEAD + ".skull-owner", "golden_steve");
            if (owner != null && !owner.isBlank()) skull.setOwnerProfile(Bukkit.createPlayerProfile(owner));
        }
        meta.displayName(Theme.parse("<#FFD700>" + sc("Golden Head")));
        List<net.kyori.adventure.text.Component> lore = new ArrayList<>();
        lore.add(text("A golden head you can eat."));
        lore.add(net.kyori.adventure.text.Component.empty());
        lore.add(header("Abilities"));
        lore.add(stat(AMBER, DOT, "Eating", eat <= 0 ? "Instant" : fmt(eat) + "s"));
        if (hearts > 0) lore.add(stat(ROSE, DOT, "Absorption", "+" + hearts + " hearts for " + seconds + "s"));
        if (regenLevel > 0) lore.add(stat(ROSE, DOT, "Regeneration", "level " + regenLevel + " for " + regenSeconds + "s"));
        if (cooldown > 0) lore.add(stat(CYAN, DOT, "Cooldown", fmt(cooldown) + "s"));
        meta.lore(lore);
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
        meta.getPersistentDataContainer().set(idKey, PersistentDataType.STRING, GOLDEN_HEAD);
        item.setItemMeta(meta);
        return item;
    }

    private ItemStack flashSaddle() {
        ItemStack item = new ItemStack(Material.SADDLE);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Theme.parse("<gradient:#FFE45C:#FF9A2E>" + sc("Flash Saddle") + "</gradient>"));
        double hp = healthBonus(FLASH_SADDLE);
        double prot = damageReduction(FLASH_SADDLE);
        List<net.kyori.adventure.text.Component> lore = new ArrayList<>();
        lore.add(text("For any mount that wears a saddle."));
        lore.add(net.kyori.adventure.text.Component.empty());
        lore.add(header("Abilities"));
        lore.add(stat(SKY, DOT, "Speed", "x" + fmt(speedMultiplier(FLASH_SADDLE)) + " while ridden"));
        lore.add(stat(MINT, DOT, "Jump", "x" + fmt(jumpMultiplier())));
        if (hp > 0) lore.add(stat(ROSE, DOT, "Health", "+" + fmt(hp) + "%"));
        if (prot > 0) lore.add(stat(SUN, DOT, "Protection", fmt(prot) + "% less damage"));
        meta.lore(lore);
        meta.setEnchantmentGlintOverride(true);
        meta.getPersistentDataContainer().set(idKey, PersistentDataType.STRING, FLASH_SADDLE);
        item.setItemMeta(meta);
        return item;
    }

    /** How many ghasts a new Summon Harness can summon. */
    public int summonUses() {
        return Math.max(1, Math.min(100, plugin.getConfig().getInt(ROOT + SUMMON_HARNESS + ".summon-uses", 3)));
    }

    /** Summons a harness still has. Harnesses made before this existed count as full. */
    public int summonsLeft(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return 0;
        Integer v = item.getItemMeta().getPersistentDataContainer().get(usesKey, PersistentDataType.INTEGER);
        return v == null ? summonUses() : v;
    }

    public int summonsMax(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return summonUses();
        Integer v = item.getItemMeta().getPersistentDataContainer().get(maxUsesKey, PersistentDataType.INTEGER);
        return v == null ? summonUses() : v;
    }

    /** A Summon Harness with the given number of summons left. */
    public ItemStack harnessWith(int left, int max) {
        return buildHarness(SUMMON_HARNESS, left, max);
    }

    /** Flash Harness (no summoning, no summon lines) or Summon Harness (same stats plus summoning). */
    private ItemStack buildHarness(String id, int left, int max) {
        boolean summon = SUMMON_HARNESS.equals(id);
        String def = summon ? "PINK_HARNESS" : "WHITE_HARNESS";
        String name = plugin.getConfig().getString(ROOT + id + ".material", def);
        Material m = Material.matchMaterial(name == null ? "" : name);
        if (m == null) m = Material.matchMaterial(def);
        if (m == null) m = Material.matchMaterial("WHITE_HARNESS");
        if (m == null) m = Material.SADDLE;   // server without happy ghasts
        ItemStack item = new ItemStack(m);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Theme.parse(summon
                ? "<gradient:#FF9EC4:#FF6B81>" + sc("Summon Harness") + "</gradient>"
                : "<gradient:#55B8FF:#B28CFF>" + sc("Flash Harness") + "</gradient>"));
        double speed = speedMultiplier(id);
        double hp = healthBonus(id);
        double prot = damageReduction(id);
        List<net.kyori.adventure.text.Component> lore = new ArrayList<>();
        lore.add(text("For happy ghasts."));
        lore.add(net.kyori.adventure.text.Component.empty());
        lore.add(header("Abilities"));
        lore.add(stat(SKY, DOT, "Speed", "x" + fmt(speed) + " while ridden"));
        if (hp > 0) lore.add(stat(ROSE, DOT, "Health", "+" + fmt(hp) + "%"));
        if (prot > 0) lore.add(stat(SUN, DOT, "Protection", fmt(prot) + "% less damage"));
        if (summon) {
            lore.add(stat(AMBER, DOT, "Summon", "right click a block"));
            lore.add(stat(CYAN, DOT, "Summons left", left + "/" + max));
        }
        meta.lore(lore);
        meta.setEnchantmentGlintOverride(true);
        meta.getPersistentDataContainer().set(idKey, PersistentDataType.STRING, id);
        if (summon) {
            meta.getPersistentDataContainer().set(usesKey, PersistentDataType.INTEGER, Math.max(0, left));
            meta.getPersistentDataContainer().set(maxUsesKey, PersistentDataType.INTEGER, Math.max(1, max));
        }
        item.setItemMeta(meta);
        return item;
    }

    /** Gives the item to the player; whatever does not fit is dropped at their feet. */
    public void give(Player p, String id, int amount) {
        int left = Math.max(1, amount);
        if (GOLDEN_HEAD.equals(id)) {
            while (left > 0) {
                int n = Math.min(left, 64);
                hand(p, create(id, n));
                left -= n;
            }
        } else {
            for (int i = 0; i < left; i++) hand(p, create(id, 1));
        }
    }

    private void hand(Player p, ItemStack it) {
        if (it == null) return;
        for (ItemStack rest : p.getInventory().addItem(it).values()) p.getWorld().dropItemNaturally(p.getLocation(), rest);
    }

    private boolean stored(String id) {
        return id != null;
    }

    /**
     * Custom item values (hearts, time, cooldown, lore numbers) are stored on the item. After changing
     * them in the menu, this rebuilds every such item in online players' inventories with the new values.
     *
     * @return how many stacks were updated
     */
    /** A fresh copy of the item with the current settings. A harness keeps the summons it has left. */
    private ItemStack rebuilt(String id, ItemStack old) {
        if (SUMMON_HARNESS.equals(id)) {
            int max = summonUses();
            return harnessWith(Math.min(summonsLeft(old), max), max);
        }
        return create(id, old.getAmount());
    }

    public int refreshItems() {
        int n = 0;
        for (Player p : Bukkit.getOnlinePlayers()) {
            PlayerInventory inv = p.getInventory();
            ItemStack[] slots = inv.getStorageContents();
            boolean changed = false;
            for (int i = 0; i < slots.length; i++) {
                String id = idOf(slots[i]);
                if (stored(id)) {
                    slots[i] = rebuilt(id, slots[i]);
                    changed = true;
                    n++;
                }
            }
            if (changed) inv.setStorageContents(slots);
            String off = idOf(inv.getItemInOffHand());
            if (stored(off)) {
                inv.setItemInOffHand(rebuilt(off, inv.getItemInOffHand()));
                n++;
            }
        }
        return n;
    }

    // ------------------------------------------------------------------ Golden Head rules

    /** Switched off in the menu: the head does nothing. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onUse(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        if (!GOLDEN_HEAD.equals(idOf(e.getItem())) || enabled(GOLDEN_HEAD)) return;
        e.setUseItemInHand(Event.Result.DENY);
        e.setUseInteractedBlock(Event.Result.DENY);
        Msg.bar(e.getPlayer(), Theme.red("Golden Heads are disabled."));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onConsume(PlayerItemConsumeEvent e) {
        if (GOLDEN_HEAD.equals(idOf(e.getItem())) && !enabled(GOLDEN_HEAD)) e.setCancelled(true);
    }

    /** A head item can be placed as a block: never allow that for the Golden Head. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        if (GOLDEN_HEAD.equals(idOf(e.getItemInHand()))) e.setCancelled(true);
    }

    // ------------------------------------------------------------------ Flash Saddle / Flash Harness

    private static boolean isGhast(LivingEntity mob) {
        return mob.getType().name().equals("HAPPY_GHAST");
    }

    /** Only mobs that can wear a saddle or harness are ever looked at. */
    private static boolean canWear(Entity e) {
        return e instanceof LivingEntity && !(e instanceof Player) && (e instanceof AbstractHorse || e instanceof Steerable || isGhast((LivingEntity) e));
    }

    /** Which Flash item the mob wears right now (FLASH_SADDLE, FLASH_HARNESS, SUMMON_HARNESS) or null. */
    private String wornId(LivingEntity mob) {
        try {
            EntityEquipment eq = mob.getEquipment();
            if (eq == null) return null;
            if (enabled(FLASH_SADDLE) && FLASH_SADDLE.equals(idOf(eq.getItem(EquipmentSlot.SADDLE)))) return FLASH_SADDLE;
            // happy ghast harnesses sit in the body slot
            String body = idOf(eq.getItem(EquipmentSlot.BODY));
            if (isHarness(body) && enabled(body)) return body;
        } catch (IllegalArgumentException ignored) {
            // this kind of mob has no such slot
        }
        return null;
    }

    private void tick() {
        if (boosted.isEmpty() && !enabled(FLASH_SADDLE) && !enabled(FLASH_HARNESS) && !enabled(SUMMON_HARNESS)) return;
        Set<UUID> ridden = new HashSet<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            Entity v = p.getVehicle();
            if (v instanceof LivingEntity mob && !(v instanceof Player)) {
                ridden.add(mob.getUniqueId());
                refresh(mob, false);
            }
        }
        // mobs that nobody rides any more lose the speed and jump boost (health and protection stay while worn)
        for (Iterator<UUID> it = boosted.iterator(); it.hasNext();) {
            UUID id = it.next();
            if (ridden.contains(id)) continue;
            if (Bukkit.getEntity(id) instanceof LivingEntity mob) {
                apply(mob, 1.0, 1.0);
            }
            it.remove();
        }
    }

    /** A ridden Flash Saddle mount whose head is under water gets a small upward push, so it stays on the surface. */
    private void keepAfloat() {
        if (floaters.isEmpty()) return;
        for (Iterator<UUID> it = floaters.iterator(); it.hasNext();) {
            if (!(Bukkit.getEntity(it.next()) instanceof LivingEntity mob) || !mob.isValid()
                    || mob.getPassengers().stream().noneMatch(e -> e instanceof Player)) {
                it.remove();
                continue;
            }
            if (!mob.isInWater() || !mob.getEyeLocation().getBlock().isLiquid()) continue;
            org.bukkit.util.Vector v = mob.getVelocity();
            if (v.getY() < 0.05) mob.setVelocity(v.setY(0.05));
        }
    }

    /** Looks at what the mob wears and sets speed / jump (only while ridden) and health / protection (whenever worn). */
    private void refresh(LivingEntity mob, boolean heal) {
        String id = wornId(mob);
        applyHealth(mob, id, heal);
        boolean ridden = mob.getPassengers().stream().anyMatch(e -> e instanceof Player);
        double speed = id != null && ridden ? speedMultiplier(id) : 1.0;
        double jump = FLASH_SADDLE.equals(id) && ridden ? jumpMultiplier() : 1.0;
        apply(mob, speed, jump);
        if (FLASH_SADDLE.equals(id) && ridden && noSink()) floaters.add(mob.getUniqueId());
        else floaters.remove(mob.getUniqueId());
        if (speed != 1.0 || jump != 1.0) boosted.add(mob.getUniqueId());
        else boosted.remove(mob.getUniqueId());
    }

    private static AttributeModifier find(AttributeInstance ai, NamespacedKey key) {
        for (AttributeModifier m : ai.getModifiers()) {
            if (key.equals(m.getKey())) return m;
        }
        return null;
    }

    /** Sets a transient modifier of (multiplier - 1) on the attribute, or removes it at 1.0. Does nothing if already right. */
    private void setMultiplier(LivingEntity mob, Attribute attr, NamespacedKey key, double multiplier) {
        AttributeInstance ai = mob.getAttribute(attr);
        if (ai == null) return;
        AttributeModifier old = find(ai, key);
        double amount = multiplier - 1.0;
        if (old != null && multiplier != 1.0 && Math.abs(old.getAmount() - amount) < 1e-6) return;
        if (old != null) ai.removeModifier(old);
        if (multiplier != 1.0) ai.addTransientModifier(new AttributeModifier(key, amount, AttributeModifier.Operation.MULTIPLY_SCALAR_1));
    }

    /**
     * Ground mobs use movement speed, the happy ghast flies with flying speed, so whichever of the two the mob has is
     * changed. Jump strength only exists on horses and the like. All modifiers are transient: never saved with the mob.
     */
    private void apply(LivingEntity mob, double speed, double jump) {
        setMultiplier(mob, Attribute.MOVEMENT_SPEED, speedKey, speed);
        setMultiplier(mob, Attribute.FLYING_SPEED, speedKey, speed);
        setMultiplier(mob, Attribute.JUMP_STRENGTH, jumpKey, jump);
    }

    /** id == null removes the health bonus. With heal, the new hearts start filled. */
    private void applyHealth(LivingEntity mob, String id, boolean heal) {
        AttributeInstance ai = mob.getAttribute(Attribute.MAX_HEALTH);
        if (ai == null) return;
        AttributeModifier old = find(ai, healthKey);
        double bonus = id == null ? 0 : healthBonus(id) / 100.0;
        if (id != null && damageReduction(id) > 0 || bonus > 0) worn.add(mob.getUniqueId());
        else worn.remove(mob.getUniqueId());
        if (bonus <= 0) {
            if (old != null) ai.removeModifier(old);   // the game trims health above the new maximum
            return;
        }
        if (old != null && Math.abs(old.getAmount() - bonus) < 1e-6) return;
        double before = ai.getValue();
        if (old != null) ai.removeModifier(old);
        ai.addTransientModifier(new AttributeModifier(healthKey, bonus, AttributeModifier.Operation.MULTIPLY_SCALAR_1));
        double gained = ai.getValue() - before;
        if (heal && gained > 0) mob.setHealth(Math.min(ai.getValue(), mob.getHealth() + gained));
    }

    private void recheckLater(LivingEntity mob, long ticks) {
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (mob.isValid()) refresh(mob, true);
        }, ticks);
    }

    /** Putting a saddle or harness on (right click) or taking it off: look again a moment later. */
    @EventHandler
    public void onEquipClick(PlayerInteractEntityEvent e) {
        if (canWear(e.getRightClicked())) recheckLater((LivingEntity) e.getRightClicked(), 2L);
    }

    /** Horses, donkeys and mules take their saddle in the horse inventory screen. */
    @EventHandler
    public void onHorseInventory(InventoryClickEvent e) {
        if (e.getInventory().getHolder() instanceof LivingEntity mob && canWear(mob)) recheckLater(mob, 1L);
    }

    /** Modifiers are not saved with the mob, so they are put back when it loads. */
    @EventHandler
    public void onLoad(EntitiesLoadEvent e) {
        for (Entity en : e.getEntities()) {
            if (canWear(en) && wornId((LivingEntity) en) != null) refresh((LivingEntity) en, false);
        }
    }

    @EventHandler
    public void onRemove(EntityRemoveFromWorldEvent e) {
        worn.remove(e.getEntity().getUniqueId());
        boosted.remove(e.getEntity().getUniqueId());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        if (worn.isEmpty() || !worn.contains(e.getEntity().getUniqueId())) return;   // cheap exit for every other mob
        EntityDamageEvent.DamageCause cause = e.getCause();
        if (cause == EntityDamageEvent.DamageCause.VOID || cause == EntityDamageEvent.DamageCause.KILL
                || cause == EntityDamageEvent.DamageCause.SUICIDE) return;
        if (!(e.getEntity() instanceof LivingEntity mob)) return;
        String id = wornId(mob);
        double cut = id == null ? 0 : damageReduction(id);
        if (cut > 0) e.setDamage(e.getDamage() * (1.0 - cut / 100.0));
    }
}
