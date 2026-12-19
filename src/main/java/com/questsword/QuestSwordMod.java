package com.questsword;

import com.mojang.serialization.Codec;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.AttributeModifierSlot;
import net.minecraft.component.type.AttributeModifiersComponent;
import net.minecraft.component.type.LoreComponent;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.LightningEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.attribute.EntityAttributeModifier;
import net.minecraft.entity.attribute.EntityAttributes;
import net.minecraft.entity.boss.BossBar;
import net.minecraft.entity.boss.ServerBossBar;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.mob.Monster;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.network.packet.s2c.play.EntityVelocityUpdateS2CPacket;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class QuestSwordMod implements ModInitializer {
    public static final String MOD_ID = "questsword";

    private static final String TAG_LEVEL = "questsword_level";
    private static final String TAG_KILLS = "questsword_kills";

    /** Уровень меча игрока (1..6). Хранится в данных игрока и сохраняется после смерти. */
    public static final AttachmentType<Integer> LEVEL = AttachmentRegistry.create(
            Identifier.of(MOD_ID, "level"),
            builder -> builder.persistent(Codec.INT).copyOnDeath());

    /** Сколько целей уже убито в текущем квесте. */
    public static final AttachmentType<Integer> KILLS = AttachmentRegistry.create(
            Identifier.of(MOD_ID, "kills"),
            builder -> builder.persistent(Codec.INT).copyOnDeath());

    /** Описание одного уровня меча. */
    private record Lvl(String name, Formatting color, Item item, double bonusDamage, double attackSpeed,
                       EntityType<?> target, int need, String targetName,
                       String abilityName, String abilityDesc,
                       BossBar.Color barColor, boolean glint) {
    }

    private static final Lvl[] LEVELS = new Lvl[]{
            new Lvl("Ржавый меч новичка", Formatting.GRAY, Items.WOODEN_SWORD, 2, -2.8,
                    EntityType.ZOMBIE, 3, "зомби",
                    "Нет способностей", "Пока это просто ржавая железка.",
                    BossBar.Color.WHITE, false),
            new Lvl("Закалённый клинок", Formatting.GREEN, Items.STONE_SWORD, 4, -2.6,
                    EntityType.SKELETON, 5, "скелетов",
                    "Жажда крови", "Убийство лечит на 1 сердце и даёт Скорость на 3 сек.",
                    BossBar.Color.GREEN, false),
            new Lvl("Клинок охотника", Formatting.YELLOW, Items.IRON_SWORD, 6, -2.4,
                    EntityType.CREEPER, 4, "криперов",
                    "Огненный клинок", "35% шанс поджечь цель при полном замахе.",
                    BossBar.Color.YELLOW, false),
            new Lvl("Рассекатель бурь", Formatting.AQUA, Items.DIAMOND_SWORD, 8, -2.4,
                    EntityType.ENDERMAN, 3, "эндерменов",
                    "Рывок", "ПКМ: рывок вперёд, бьёт монстров на пути (перезарядка 5 сек).",
                    BossBar.Color.BLUE, false),
            new Lvl("Громовой клинок", Formatting.LIGHT_PURPLE, Items.NETHERITE_SWORD, 11, -2.2,
                    EntityType.WITHER_SKELETON, 3, "скелетов-иссушителей",
                    "Удар молнии", "Каждый 5-й полный удар вызывает молнию: бьёт цель и монстров рядом.",
                    BossBar.Color.PURPLE, false),
            new Lvl("Клинок Бездны", Formatting.GOLD, Items.NETHERITE_SWORD, 15, -2.0,
                    null, 0, "",
                    "Бессмертный",
                    "Вампиризм (+½ сердца за удар), аура Сопротивления в руке и Поглощение за каждое убийство.",
                    BossBar.Color.RED, true),
    };

    private static final Map<UUID, ServerBossBar> BARS = new HashMap<>();
    private static final Map<UUID, Integer> CHARGE = new HashMap<>();

    private record Task(int dueTick, Runnable action) {
    }

    private static final List<Task> TASKS = new ArrayList<>();

    @Override
    public void onInitialize() {
        // ---- Тик сервера: выдача/обновление меча, полоска квеста, аура, отложенные задачи
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            int now = server.getTicks();

            List<Task> due = new ArrayList<>();
            TASKS.removeIf(t -> {
                if (t.dueTick() <= now) {
                    due.add(t);
                    return true;
                }
                return false;
            });
            for (Task t : due) {
                t.action().run();
            }

            if (now % 5 != 0) {
                return;
            }
            for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
                if (!p.isAlive() || p.isSpectator()) {
                    continue;
                }
                maintainSword(p);
                updateBar(p);

                int held = swordLevel(p.getMainHandStack());
                if (held >= 6) {
                    p.addStatusEffect(new StatusEffectInstance(StatusEffects.RESISTANCE, 40, 0, true, false));
                }
            }
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerBossBar bar = BARS.remove(handler.player.getUuid());
            if (bar != null) {
                bar.clearPlayers();
            }
            CHARGE.remove(handler.player.getUuid());
        });

        // ---- Меч не выпадает при смерти (после респавна выдаётся заново)
        ServerLivingEntityEvents.ALLOW_DEATH.register((entity, source, amount) -> {
            if (entity instanceof ServerPlayerEntity p) {
                PlayerInventory inv = p.getInventory();
                for (int i = 0; i < inv.size(); i++) {
                    if (swordLevel(inv.getStack(i)) >= 1) {
                        inv.setStack(i, ItemStack.EMPTY);
                    }
                }
            }
            return true;
        });

        // ---- Убийства: квест + способности
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (!(source.getAttacker() instanceof ServerPlayerEntity p)) {
                return;
            }
            if (source.getSource() != p) {
                return;
            }
            int held = swordLevel(p.getMainHandStack());
            if (held < 1) {
                return;
            }
            if (held >= 2) {
                p.heal(2.0f);
                p.addStatusEffect(new StatusEffectInstance(StatusEffects.SPEED, 60, 0));
            }
            if (held >= 6) {
                p.addStatusEffect(new StatusEffectInstance(StatusEffects.ABSORPTION, 200, 1));
            }
            registerKill(p, entity);
        });

        // ---- Удары: огонь, молния, вампиризм
        AttackEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (world.isClient()
                    || !(player instanceof ServerPlayerEntity sp)
                    || !(entity instanceof LivingEntity target)
                    || !(world instanceof ServerWorld sw)) {
                return ActionResult.PASS;
            }
            int lvl = swordLevel(sp.getMainHandStack());
            if (lvl < 1) {
                return ActionResult.PASS;
            }
            if (sp.getAttackCooldownProgress(0.5f) < 0.9f) {
                return ActionResult.PASS;
            }

            if (lvl >= 3 && sp.getRandom().nextFloat() < 0.35f) {
                target.setOnFireFor(5);
                sw.spawnParticles(ParticleTypes.FLAME, target.getX(), target.getBodyY(0.5), target.getZ(),
                        12, 0.3, 0.5, 0.3, 0.03);
            }

            if (lvl >= 5) {
                int c = CHARGE.merge(sp.getUuid(), 1, Integer::sum);
                sw.spawnParticles(ParticleTypes.ELECTRIC_SPARK, target.getX(), target.getBodyY(0.5), target.getZ(),
                        6, 0.3, 0.5, 0.3, 0.1);
                if (c >= 5) {
                    CHARGE.put(sp.getUuid(), 0);
                    scheduleLightning(sw, sp, target);
                }
            }

            if (lvl >= 6) {
                sp.heal(1.0f);
                sw.spawnParticles(ParticleTypes.HEART, sp.getX(), sp.getBodyY(0.8), sp.getZ(),
                        2, 0.3, 0.3, 0.3, 0.0);
            }
            return ActionResult.PASS;
        });

        // ---- ПКМ: рывок (с 4 уровня)
        UseItemCallback.EVENT.register((player, world, hand) -> {
            ItemStack stack = player.getStackInHand(hand);
            int lvl = swordLevel(stack);
            if (lvl < 4
                    || world.isClient()
                    || !(player instanceof ServerPlayerEntity sp)
                    || !(world instanceof ServerWorld sw)) {
                return ActionResult.PASS;
            }
            if (sp.getItemCooldownManager().isCoolingDown(stack)) {
                return ActionResult.PASS;
            }

            Vec3d look = sp.getRotationVector();
            sp.setVelocity(new Vec3d(look.x * 1.8, 0.2 + Math.max(0.0, look.y) * 1.2, look.z * 1.8));
            sp.networkHandler.sendPacket(new EntityVelocityUpdateS2CPacket(sp));
            sp.fallDistance = 0;
            sp.addStatusEffect(new StatusEffectInstance(StatusEffects.SLOW_FALLING, 60, 0, true, false));

            Box box = sp.getBoundingBox().stretch(look.multiply(5.0)).expand(1.5);
            DamageSource src = sw.getDamageSources().playerAttack(sp);
            for (LivingEntity e : sw.getEntitiesByClass(LivingEntity.class, box, x -> x != sp && x instanceof Monster)) {
                e.damage(sw, src, 6.0f);
            }
            sw.spawnParticles(ParticleTypes.CLOUD, sp.getX(), sp.getBodyY(0.5), sp.getZ(),
                    25, 0.4, 0.4, 0.4, 0.1);
            sp.playSound(SoundEvents.ENTITY_PLAYER_ATTACK_SWEEP, 1.0f, 0.7f);

            sp.getItemCooldownManager().set(stack, 100);
            return ActionResult.SUCCESS;
        });

        // ---- Команда /sword: информация о мече
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(CommandManager.literal("sword").executes(ctx -> {
                    ServerPlayerEntity p = ctx.getSource().getPlayer();
                    if (p == null) {
                        return 0;
                    }
                    int level = p.getAttachedOrElse(LEVEL, 1);
                    int kills = p.getAttachedOrElse(KILLS, 0);
                    Lvl l = LEVELS[level - 1];
                    p.sendMessage(Text.literal("=== " + l.name() + " (ур. " + level + "/" + LEVELS.length + ") ===")
                            .formatted(l.color()), false);
                    p.sendMessage(Text.literal("Квест: " + questText(level, kills)).formatted(Formatting.WHITE), false);
                    for (int i = 2; i <= level; i++) {
                        Lvl a = LEVELS[i - 1];
                        p.sendMessage(Text.literal("• " + a.abilityName() + ": " + a.abilityDesc())
                                .formatted(Formatting.GOLD), false);
                    }
                    return 1;
                })));
    }

    // =====================================================================
    // Квест / уровни
    // =====================================================================

    private static String questText(int level, int kills) {
        if (level >= LEVELS.length) {
            return "максимальный уровень!";
        }
        Lvl l = LEVELS[level - 1];
        return "убей " + l.need() + " " + l.targetName() + " — " + kills + "/" + l.need();
    }

    private static void registerKill(ServerPlayerEntity p, LivingEntity dead) {
        int level = p.getAttachedOrElse(LEVEL, 1);
        if (level >= LEVELS.length) {
            return;
        }
        Lvl q = LEVELS[level - 1];
        if (dead.getType() != q.target()) {
            return;
        }
        int kills = p.getAttachedOrElse(KILLS, 0) + 1;
        if (kills >= q.need()) {
            int newLevel = level + 1;
            p.setAttached(LEVEL, newLevel);
            p.setAttached(KILLS, 0);
            Lvl n = LEVELS[newLevel - 1];
            p.sendMessage(Text.literal("★ Меч улучшен до уровня " + newLevel + ": " + n.name() + "!")
                    .formatted(Formatting.GOLD, Formatting.BOLD), false);
            p.sendMessage(Text.literal("Новая способность — " + n.abilityName() + ": " + n.abilityDesc())
                    .formatted(n.color()), false);
            if (newLevel < LEVELS.length) {
                p.sendMessage(Text.literal("Новый квест: " + questText(newLevel, 0)).formatted(Formatting.WHITE), false);
            }
            p.sendMessage(Text.literal("Уровень " + newLevel + ": " + n.name()).formatted(n.color()), true);
            p.playSound(SoundEvents.ENTITY_PLAYER_LEVELUP, 1.0f, 1.0f);
        } else {
            p.setAttached(KILLS, kills);
            p.sendMessage(Text.literal("Квест: " + kills + "/" + q.need() + " " + q.targetName())
                    .formatted(Formatting.YELLOW), true);
        }
    }

    private static void updateBar(ServerPlayerEntity p) {
        int level = p.getAttachedOrElse(LEVEL, 1);
        int kills = p.getAttachedOrElse(KILLS, 0);
        Lvl l = LEVELS[level - 1];

        ServerBossBar bar = BARS.computeIfAbsent(p.getUuid(),
                id -> new ServerBossBar(Text.empty(), BossBar.Color.WHITE, BossBar.Style.PROGRESS));
        if (!bar.getPlayers().contains(p)) {
            bar.clearPlayers();
            bar.addPlayer(p);
        }
        bar.setColor(l.barColor());
        bar.setName(Text.literal(l.name() + "  [ур. " + level + "]  Квест: " + questText(level, kills))
                .formatted(l.color()));
        if (level >= LEVELS.length) {
            bar.setPercent(1.0f);
        } else {
            bar.setPercent(Math.min(1.0f, (float) kills / (float) l.need()));
        }
    }

    // =====================================================================
    // Предмет
    // =====================================================================

    private static Text line(String s, Formatting f) {
        return Text.literal(s).formatted(f).styled(st -> st.withItalic(false));
    }

    private static ItemStack createSword(int level, int kills) {
        Lvl l = LEVELS[level - 1];
        ItemStack s = new ItemStack(l.item());

        s.set(DataComponentTypes.CUSTOM_NAME, line(l.name(), l.color()));

        NbtCompound tag = new NbtCompound();
        tag.putInt(TAG_LEVEL, level);
        tag.putInt(TAG_KILLS, kills);
        s.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(tag));

        AttributeModifiersComponent attrs = AttributeModifiersComponent.builder()
                .add(EntityAttributes.ATTACK_DAMAGE,
                        new EntityAttributeModifier(Identifier.of(MOD_ID, "sword_damage"), l.bonusDamage(),
                                EntityAttributeModifier.Operation.ADD_VALUE),
                        AttributeModifierSlot.MAINHAND)
                .add(EntityAttributes.ATTACK_SPEED,
                        new EntityAttributeModifier(Identifier.of(MOD_ID, "sword_speed"), l.attackSpeed(),
                                EntityAttributeModifier.Operation.ADD_VALUE),
                        AttributeModifierSlot.MAINHAND)
                .build();
        s.set(DataComponentTypes.ATTRIBUTE_MODIFIERS, attrs);

        // Меч не ломается
        s.remove(DataComponentTypes.MAX_DAMAGE);

        if (l.glint()) {
            s.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
        }

        List<Text> lore = new ArrayList<>();
        lore.add(line("Уровень " + level + " / " + LEVELS.length, Formatting.GOLD));
        lore.add(line("Квест: " + questText(level, kills), Formatting.WHITE));
        lore.add(line("", Formatting.GRAY));
        if (level == 1) {
            lore.add(line("Способностей пока нет.", Formatting.DARK_GRAY));
        }
        for (int i = 2; i <= level; i++) {
            Lvl a = LEVELS[i - 1];
            lore.add(line("• " + a.abilityName(), Formatting.GOLD));
            lore.add(line("  " + a.abilityDesc(), Formatting.GRAY));
        }
        s.set(DataComponentTypes.LORE, new LoreComponent(lore));
        return s;
    }

    private static int swordLevel(ItemStack s) {
        if (s == null || s.isEmpty()) {
            return -1;
        }
        NbtComponent c = s.get(DataComponentTypes.CUSTOM_DATA);
        if (c == null) {
            return -1;
        }
        return c.copyNbt().getInt(TAG_LEVEL, -1);
    }

    private static int swordKills(ItemStack s) {
        NbtComponent c = s.get(DataComponentTypes.CUSTOM_DATA);
        if (c == null) {
            return -1;
        }
        return c.copyNbt().getInt(TAG_KILLS, -1);
    }

    /** Выдаёт меч, если его нет, обновляет устаревший и убирает дубликаты. */
    private static void maintainSword(ServerPlayerEntity p) {
        int level = p.getAttachedOrElse(LEVEL, 1);
        int kills = p.getAttachedOrElse(KILLS, 0);
        PlayerInventory inv = p.getInventory();
        boolean found = false;
        for (int i = 0; i < inv.size(); i++) {
            ItemStack st = inv.getStack(i);
            int ql = swordLevel(st);
            if (ql < 0) {
                continue;
            }
            if (found) {
                inv.setStack(i, ItemStack.EMPTY);
                continue;
            }
            found = true;
            if (ql != level || swordKills(st) != kills) {
                inv.setStack(i, createSword(level, kills));
            }
        }
        if (!found) {
            inv.insertStack(createSword(level, kills));
        }
    }

    // =====================================================================
    // Молния
    // =====================================================================

    private static void scheduleLightning(ServerWorld sw, ServerPlayerEntity sp, LivingEntity target) {
        int due = sw.getServer().getTicks() + 12;
        TASKS.add(new Task(due, () -> {
            LightningEntity bolt = new LightningEntity(EntityType.LIGHTNING_BOLT, sw);
            bolt.setPosition(target.getX(), target.getY(), target.getZ());
            bolt.setCosmetic(true);
            sw.spawnEntity(bolt);

            DamageSource src = sw.getDamageSources().playerAttack(sp);
            Box box = target.getBoundingBox().expand(3.0);
            for (LivingEntity e : sw.getEntitiesByClass(LivingEntity.class, box,
                    x -> x.isAlive() && (x == target || (x != sp && x instanceof Monster)))) {
                e.damage(sw, src, 8.0f);
                e.setOnFireFor(3);
            }
        }));
    }
}
