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
    public static final List<String> IDS = List.of(GOLDEN_HEAD, FLASH_SADDLE, FLASH_HARNESS);

    private static final String ROOT = "custom-items.";

    private final SMPCore plugin;
    private final NamespacedKey idKey;
    private final NamespacedKey speedKey;
    private final NamespacedKey healthKey;
    /** Mobs that currently carry our speed modifier. */
    private final Set<UUID> boosted = new HashSet<>();
    private final BukkitTask task;

    public CustomItemsModule(SMPCore plugin) {
        this.plugin = plugin;
        this.idKey = new NamespacedKey(plugin, "custom_item");
        this.speedKey = new NamespacedKey(plugin, "flash_speed");
        this.healthKey = new NamespacedKey(plugin, "flash_health");
        // every 5 ticks: look at what the riders sit on (cheap, one lookup per online player)
        this.task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 5L);
    }

    public void shutdown() {
        task.cancel();
        for (UUID id : boosted) {
            if (Bukkit.getEntity(id) instanceof LivingEntity mob) {
                apply(mob, 1.0);
                applyHealth(mob, false, false);
            }
        }
        boosted.clear();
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
        double m = plugin.getConfig().getDouble(ROOT + id + ".speed-multiplier", 2.0);
        return Math.max(0.1, Math.min(20.0, m));
    }

    /** Extra max health for a ghast wearing the Flash Harness, in percent. */
    private double healthBonus() {
        return Math.max(0, Math.min(500, plugin.getConfig().getDouble(ROOT + FLASH_HARNESS + ".health-bonus-percent", 50)));
    }

    /** Damage a ghast wearing the Flash Harness does not take, in percent. */
    private double damageReduction() {
        return Math.max(0, Math.min(90, plugin.getConfig().getDouble(ROOT + FLASH_HARNESS + ".damage-reduction-percent", 25)));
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
            case FLASH_HARNESS -> flashHarness();
            default -> null;
        };
    }

    private String fmt(double d) {
        return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d);
    }

    private ItemStack goldenHead(int amount) {
        var c = plugin.getConfig();
        int hearts = Math.max(0, Math.min(40, c.getInt(ROOT + GOLDEN_HEAD + ".absorption-hearts", 4)));
        int seconds = Math.max(1, c.getInt(ROOT + GOLDEN_HEAD + ".absorption-seconds", 120));
        double cooldown = Math.max(0, c.getDouble(ROOT + GOLDEN_HEAD + ".cooldown-seconds", 20));
        double eat = Math.max(0, c.getDouble(ROOT + GOLDEN_HEAD + ".eat-seconds", 0));

        ItemStack item = new ItemStack(Material.PLAYER_HEAD, Math.max(1, amount));

        // eaten like food; 0 seconds = instant. The effects are part of the item, like a vanilla golden apple.
        List<ConsumeEffect> effects = new ArrayList<>();
        if (hearts > 0) {
            // Absorption gives 2 hearts per level: 4 hearts = amplifier 1 (Absorption II)
            int amp = Math.max(0, hearts / 2 - 1);
            List<PotionEffect> potion = new ArrayList<>();
            potion.add(new PotionEffect(PotionEffectType.ABSORPTION, seconds * 20, amp));
            effects.add(ConsumeEffect.applyStatusEffects(potion, 1.0f));
        }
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
        meta.displayName(Theme.parse("<#FFD700>Golden Head"));
        List<net.kyori.adventure.text.Component> lore = new ArrayList<>();
        lore.add(Theme.parse("<#9babc7>" + (eat <= 0 ? "Eaten instantly." : "Eaten in " + fmt(eat) + "s.")));
        if (hearts > 0) lore.add(Theme.parse("<#FFE45C>+" + hearts + " absorption hearts <#9babc7>for " + seconds + "s"));
        if (cooldown > 0) lore.add(Theme.parse("<#9babc7>Cooldown: " + fmt(cooldown) + "s"));
        meta.lore(lore);
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
        meta.getPersistentDataContainer().set(idKey, PersistentDataType.STRING, GOLDEN_HEAD);
        item.setItemMeta(meta);
        return item;
    }

    private ItemStack flashSaddle() {
        ItemStack item = new ItemStack(Material.SADDLE);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Theme.parse("<gradient:#FFE45C:#FF9A2E>Flash Saddle</gradient>"));
        meta.lore(List.of(
                Theme.parse("<#9babc7>Saddle a mob with this and it runs faster."),
                Theme.parse("<#9babc7>Normal saddles do nothing special.")));
        meta.setEnchantmentGlintOverride(true);
        meta.getPersistentDataContainer().set(idKey, PersistentDataType.STRING, FLASH_SADDLE);
        item.setItemMeta(meta);
        return item;
    }

    private ItemStack flashHarness() {
        String name = plugin.getConfig().getString(ROOT + FLASH_HARNESS + ".material", "WHITE_HARNESS");
        Material m = Material.matchMaterial(name == null ? "" : name);
        if (m == null) m = Material.matchMaterial("WHITE_HARNESS");
        if (m == null) m = Material.SADDLE;   // server without happy ghasts
        ItemStack item = new ItemStack(m);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Theme.parse("<gradient:#55B8FF:#B28CFF>Flash Harness</gradient>"));
        double speed = speedMultiplier(FLASH_HARNESS);
        double hp = healthBonus();
        double prot = damageReduction();
        List<net.kyori.adventure.text.Component> lore = new ArrayList<>();
        lore.add(Theme.parse("<#9babc7>Worn by a happy ghast:"));
        lore.add(Theme.parse("<#55B8FF> ✦ <#cdd5e3>Flies <#FFE45C>x" + fmt(speed) + " <#cdd5e3>faster while ridden"));
        if (hp > 0) lore.add(Theme.parse("<#FF5555> ❤ <#cdd5e3>+<#FFE45C>" + fmt(hp) + "% <#cdd5e3>max health"));
        if (prot > 0) lore.add(Theme.parse("<#55FF7F> 🛡 <#cdd5e3><#FFE45C>" + fmt(prot) + "% <#cdd5e3>less damage taken"));
        lore.add(Theme.parse("<#B28CFF> ✧ <#cdd5e3>Enchanted glow"));
        meta.lore(lore);
        meta.setEnchantmentGlintOverride(true);
        meta.getPersistentDataContainer().set(idKey, PersistentDataType.STRING, FLASH_HARNESS);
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
        return GOLDEN_HEAD.equals(id) || FLASH_HARNESS.equals(id);
    }

    /**
     * Golden Head and Flash Harness values (hearts, time, cooldown, lore numbers) are stored on the item. After changing
     * them in the menu, this rebuilds every such item in online players' inventories with the new values.
     *
     * @return how many stacks were updated
     */
    public int refreshItems() {
        int n = 0;
        for (Player p : Bukkit.getOnlinePlayers()) {
            PlayerInventory inv = p.getInventory();
            ItemStack[] slots = inv.getStorageContents();
            boolean changed = false;
            for (int i = 0; i < slots.length; i++) {
                String id = idOf(slots[i]);
                if (stored(id)) {
                    slots[i] = create(id, slots[i].getAmount());
                    changed = true;
                    n++;
                }
            }
            if (changed) inv.setStorageContents(slots);
            String off = idOf(inv.getItemInOffHand());
            if (stored(off)) {
                inv.setItemInOffHand(create(off, inv.getItemInOffHand().getAmount()));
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

    private void tick() {
        if (boosted.isEmpty() && !enabled(FLASH_SADDLE) && !enabled(FLASH_HARNESS)) return;
        Set<UUID> ridden = new HashSet<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            Entity v = p.getVehicle();
            if (v instanceof LivingEntity mob && !(v instanceof Player)) {
                ridden.add(mob.getUniqueId());
                refresh(mob);
            }
        }
        // mobs that nobody rides any more lose the boost
        for (Iterator<UUID> it = boosted.iterator(); it.hasNext();) {
            UUID id = it.next();
            if (ridden.contains(id)) continue;
            if (Bukkit.getEntity(id) instanceof LivingEntity mob) apply(mob, 1.0);
            it.remove();
        }
    }

    private void refresh(LivingEntity mob) {
        double m = wanted(mob);
        apply(mob, m);
        applyHealth(mob, wearsHarness(mob), false);
        if (m != 1.0) boosted.add(mob.getUniqueId());
        else boosted.remove(mob.getUniqueId());
    }

    /** Speed multiplier this mob should have right now: 1.0 unless a Flash Saddle / Flash Harness is on it. */
    private double wanted(LivingEntity mob) {
        try {
            EntityEquipment eq = mob.getEquipment();
            if (eq == null) return 1.0;
            if (enabled(FLASH_SADDLE) && FLASH_SADDLE.equals(idOf(eq.getItem(EquipmentSlot.SADDLE)))) {
                return speedMultiplier(FLASH_SADDLE);
            }
            // happy ghast harnesses sit in the body slot
            if (enabled(FLASH_HARNESS) && FLASH_HARNESS.equals(idOf(eq.getItem(EquipmentSlot.BODY)))) {
                return speedMultiplier(FLASH_HARNESS);
            }
        } catch (IllegalArgumentException ignored) {
            // this kind of mob has no such slot
        }
        return 1.0;
    }

    /**
     * Sets (or removes, with 1.0) our speed modifier. Ground mobs use movement speed, the happy ghast flies with flying
     * speed, so whichever of the two the mob has is changed. The modifier is transient: it is never saved with the mob.
     */
    private void apply(LivingEntity mob, double multiplier) {
        for (Attribute attr : new Attribute[] {Attribute.MOVEMENT_SPEED, Attribute.FLYING_SPEED}) {
            AttributeInstance ai = mob.getAttribute(attr);
            if (ai == null) continue;
            AttributeModifier old = null;
            for (AttributeModifier m : ai.getModifiers()) {
                if (speedKey.equals(m.getKey())) {
                    old = m;
                    break;
                }
            }
            double amount = multiplier - 1.0;
            if (old != null && multiplier != 1.0 && Math.abs(old.getAmount() - amount) < 1e-6) continue;   // already right
            if (old != null) ai.removeModifier(old);
            if (multiplier != 1.0) {
                ai.addTransientModifier(new AttributeModifier(speedKey, amount, AttributeModifier.Operation.MULTIPLY_SCALAR_1));
            }
        }
    }

    // ------------------------------------------------------------------ Flash Harness: health and protection

    private static boolean isGhast(LivingEntity mob) {
        return mob.getType().name().equals("HAPPY_GHAST");
    }

    private boolean wearsHarness(LivingEntity mob) {
        if (!enabled(FLASH_HARNESS)) return false;
        try {
            EntityEquipment eq = mob.getEquipment();
            return eq != null && FLASH_HARNESS.equals(idOf(eq.getItem(EquipmentSlot.BODY)));
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    /** Adds (wear = true) or removes the extra max health. With heal, the new hearts start filled. Transient: never saved. */
    private void applyHealth(LivingEntity mob, boolean wear, boolean heal) {
        AttributeInstance ai = mob.getAttribute(Attribute.MAX_HEALTH);
        if (ai == null) return;
        AttributeModifier old = null;
        for (AttributeModifier m : ai.getModifiers()) {
            if (healthKey.equals(m.getKey())) {
                old = m;
                break;
            }
        }
        double bonus = healthBonus() / 100.0;
        if (!wear || bonus <= 0) {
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

    /** Putting a harness on or taking it off: look again a moment later, when the slot has changed. */
    @EventHandler
    public void onEquipClick(PlayerInteractEntityEvent e) {
        if (!(e.getRightClicked() instanceof LivingEntity mob) || !isGhast(mob)) return;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (mob.isValid()) applyHealth(mob, wearsHarness(mob), true);
        }, 2L);
    }

    /** The boost is not saved with the ghast, so it is put back when the ghast loads. */
    @EventHandler
    public void onLoad(EntitiesLoadEvent e) {
        for (Entity en : e.getEntities()) {
            if (en instanceof LivingEntity mob && isGhast(mob) && wearsHarness(mob)) applyHealth(mob, true, false);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof LivingEntity mob) || !isGhast(mob)) return;
        EntityDamageEvent.DamageCause cause = e.getCause();
        if (cause == EntityDamageEvent.DamageCause.VOID || cause == EntityDamageEvent.DamageCause.KILL
                || cause == EntityDamageEvent.DamageCause.SUICIDE) return;
        double cut = damageReduction();
        if (cut > 0 && wearsHarness(mob)) e.setDamage(e.getDamage() * (1.0 - cut / 100.0));
    }
}
