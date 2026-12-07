package com.sonicpuller;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.TypedActionResult;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class SonicPullerMod implements ModInitializer {

    private static final double MAX_RANGE = 35.0;
    private static final int PULL_DURATION_TICKS = 80; // 4 seconds smooth pull
    private static final double PULL_SPEED = 0.32;     // Dramatic slow drag

    private static final Map<UUID, ActivePull> ACTIVE_PULLS = new ConcurrentHashMap<>();

    private static class ActivePull {
        final UUID targetId;
        int ticksLeft;

        ActivePull(UUID targetId, int ticksLeft) {
            this.targetId = targetId;
            this.ticksLeft = ticksLeft;
        }
    }

    @Override
    public void onInitialize() {
        // 1. /sonicwand command to get the item
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            dispatcher.register(CommandManager.literal("sonicwand")
                .requires(source -> source.hasPermissionLevel(2))
                .executes(context -> {
                    ServerPlayerEntity player = context.getSource().getPlayerOrThrow();
                    ItemStack wand = createSonicWand();
                    player.getInventory().insertStack(wand);
                    context.getSource().sendFeedback(
                        () -> Text.literal("Sonic Puller mil gaya! Aim karke Right-Click karo (Shift+Right-Click to stop).")
                            .formatted(Formatting.AQUA),
                        false
                    );
                    return 1;
                })
            );
        });

        // 2. Right-Click handler
        UseItemCallback.EVENT.register((player, world, hand) -> {
            ItemStack stack = player.getStackInHand(hand);
            if (world.isClient() || hand != Hand.MAIN_HAND || !(player instanceof ServerPlayerEntity caster)) {
                return TypedActionResult.pass(stack);
            }

            if (!isSonicWand(stack)) {
                return TypedActionResult.pass(stack);
            }

            // Shift + Right-Click cancels active pull immediately
            if (caster.isSneaking()) {
                if (ACTIVE_PULLS.remove(caster.getUuid()) != null) {
                    caster.sendMessage(Text.literal("Sonic Pull stopped.").formatted(Formatting.GRAY), true);
                }
                return TypedActionResult.success(stack);
            }

            ServerWorld serverWorld = caster.getServerWorld();
            LivingEntity target = findTarget(caster, serverWorld, MAX_RANGE);

            if (target == null) {
                caster.sendMessage(Text.literal("Koi player ya mob aim mein nahi hai!").formatted(Formatting.RED), true);
                return TypedActionResult.pass(stack);
            }

            ACTIVE_PULLS.put(caster.getUuid(), new ActivePull(target.getUuid(), PULL_DURATION_TICKS));

            // Initial cinematic blast & darkness effect (0 damage)
            Vec3d casterEye = caster.getEyePos();
            Vec3d targetCenter = target.getPos().add(0, target.getHeight() * 0.5, 0);

            spawnSonicBeam(serverWorld, casterEye, targetCenter);
            serverWorld.playSound(
                null,
                targetCenter.x, targetCenter.y, targetCenter.z,
                SoundEvents.ENTITY_WARDEN_SONIC_BOOM,
                SoundCategory.HOSTILE,
                1.5f, 0.85f
            );

            target.addStatusEffect(new StatusEffectInstance(StatusEffects.DARKNESS, PULL_DURATION_TICKS + 20, 0, false, false));
            caster.sendMessage(Text.literal("Pulling: " + target.getName().getString()).formatted(Formatting.AQUA), true);

            return TypedActionResult.success(stack);
        });

        // 3. Smooth dragging loop every tick
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (ACTIVE_PULLS.isEmpty()) return;

            Iterator> iterator = ACTIVE_PULLS.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<UUID, ActivePull> entry = iterator.next();
                ActivePull pull = entry.getValue();
                pull.ticksLeft--;

                ServerPlayerEntity caster = server.getPlayerManager().getPlayer(entry.getKey());
                if (pull.ticksLeft <= 0 || caster == null || !caster.isAlive()) {
                    iterator.remove();
                    continue;
                }

                ServerWorld world = caster.getServerWorld();
                Entity entity = world.getEntity(pull.targetId);
                if (!(entity instanceof LivingEntity target) || !target.isAlive()) {
                    iterator.remove();
                    continue;
                }

                Vec3d casterPos = caster.getEyePos();
                Vec3d targetPos = target.getPos().add(0, target.getHeight() * 0.5, 0);
                Vec3d diff = casterPos.subtract(targetPos);
                double distance = diff.length();

                // Stop when target arrives near the caster
                if (distance <= 2.2) {
                    iterator.remove();
                    continue;
                }

                // Apply smooth pull velocity + slight lift so target doesn't snag on 1-block ledges
                Vec3d pullVec = diff.normalize().multiply(PULL_SPEED);
                double yVel = Math.max(pullVec.y, 0.08);

                target.setVelocity(pullVec.x, yVel, pullVec.z);
                target.velocityModified = true;
                target.fallDistance = 0.0f;

                // Continuous Sonic Boom beam every 5 ticks
                if (pull.ticksLeft % 5 == 0) {
                    spawnSonicBeam(world, casterPos, targetPos);
                }

                // Echo boom sound mid-pull for tension
                if (pull.ticksLeft == 40) {
                    world.playSound(
                        null,
                        targetPos.x, targetPos.y, targetPos.z,
                        SoundEvents.ENTITY_WARDEN_SONIC_BOOM,
                        SoundCategory.HOSTILE,
                        0.8f, 0.7f
                    );
                }
            }
        });
    }

    private static ItemStack createSonicWand() {
        ItemStack stack = new ItemStack(Items.ECHO_SHARD);
        NbtCompound tag = new NbtCompound();
        tag.putBoolean("SonicPuller", true);
        stack.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(tag));
        stack.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Sonic Puller").formatted(Formatting.AQUA, Formatting.BOLD));
        stack.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
        return stack;
    }

    private static boolean isSonicWand(ItemStack stack) {
        if (!stack.isOf(Items.ECHO_SHARD)) return false;
        NbtComponent customData = stack.get(DataComponentTypes.CUSTOM_DATA);
        return customData != null && customData.copyNbt().getBoolean("SonicPuller");
    }

    private static LivingEntity findTarget(ServerPlayerEntity player, ServerWorld world, double range) {
        Vec3d start = player.getEyePos();
        Vec3d look = player.getRotationVec(1.0f);
        Vec3d end = start.add(look.multiply(range));
        Box searchBox = player.getBoundingBox().stretch(look.multiply(range)).expand(1.5);

        LivingEntity closest = null;
        double minDistSq = range * range;

        for (Entity entity : world.getOtherEntities(player, searchBox,
                e -> e instanceof LivingEntity && e.isAlive() && !e.isSpectator())) {
            Box hitBox = entity.getBoundingBox().expand(0.8);
            Optional<Vec3d> hit = hitBox.raycast(start, end);
            if (hit.isPresent()) {
                double distSq = start.squaredDistanceTo(hit.get());
                if (distSq < minDistSq) {
                    minDistSq = distSq;
                    closest = (LivingEntity) entity;
                }
            }
        }
        return closest;
    }

    private static void spawnSonicBeam(ServerWorld world, Vec3d from, Vec3d to) {
        Vec3d diff = to.subtract(from);
        double distance = diff.length();
        if (distance < 0.1) return;

        Vec3d step = diff.normalize();
        int count = (int) Math.floor(distance / 1.4);

        for (int i = 1; i <= count; i++) {
            Vec3d point = from.add(step.multiply(i * 1.4));
            world.spawnParticles(ParticleTypes.SONIC_BOOM, point.x, point.y, point.z, 1, 0, 0, 0, 0);
        }
        world.spawnParticles(ParticleTypes.SCULK_SOUL, to.x, to.y, to.z, 8, 0.35, 0.5, 0.35, 0.03);
    }
                                                            }
