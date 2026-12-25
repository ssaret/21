package com.silentaura.client;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.player.Player;
import org.lwjgl.glfw.GLFW;

import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

public class SilentAuraClient implements ClientModInitializer {
    public static boolean prioritizeCrits = true;
    private static KeyMapping toggleKey;

    private static int groundedReadyTicks = 0;
    private static int humanDelayTicks = -1;
    private static int sprintSuppressTicks = 0;

    @Override
    public void onInitializeClient() {
        FriendManager.init();

        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.silent-aura.toggle",
                InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_R,
                KeyMapping.Category.MISC
        ));

        ClientTickEvents.END_CLIENT_TICK.register(this::onEndTick);
    }

    private void onEndTick(Minecraft client) {
        while (toggleKey.consumeClick()) {
            RotationManager.enabled = !RotationManager.enabled;
            resetTickCounters();
            sprintSuppressTicks = 0;

            if (client.player != null) {
                int ping = Math.round(PingTracker.getSmoothedPingMs());
                float reach = PingTracker.getEffectiveAttackReach(RotationManager.baseAttackReach);
                int sensitivityPercent = client.options != null
                        ? (int) Math.round(client.options.sensitivity().get() * 100.0)
                        : 65;
                String status = RotationManager.enabled
                        ? String.format(Locale.ROOT, "§aON §7(%dms | %.2fm | %d%%)", ping, reach, sensitivityPercent)
                        : "§cOFF";
                client.player.displayClientMessage(
                        Component.literal("SilentAura: " + status),
                        true
                );
            }
        }

        if (client.player == null || client.level == null || client.gameMode == null) {
            RotationManager.hardReset(client);
            PingTracker.reset();
            resetTickCounters();
            sprintSuppressTicks = 0;
        }
    }

    public static void tickStateTimers() {
        if (sprintSuppressTicks > 0) {
            sprintSuppressTicks--;
        }
    }

    public static boolean isSprintSuppressed() {
        return sprintSuppressTicks > 0;
    }

    public static void resetTickCounters() {
        groundedReadyTicks = 0;
        humanDelayTicks = -1;
    }

    public static void onPreTickCombat(Minecraft client) {
        if (client.player == null || client.level == null || client.gameMode == null) {
            return;
        }

        Player target = RotationManager.getTarget();
        if (target != null && RotationManager.canHitTarget(client) && canAttack(client)) {
            performAttack(client, target);
            resetTickCounters();
        }
    }

    private static boolean canAttack(Minecraft client) {
        LocalPlayer player = client.player;
        if (player == null) {
            return false;
        }

        if (player.isUsingItem()) {
            resetTickCounters();
            return false;
        }

        // Пинг-компенсированный порог шкалы перезарядки (0.985 - 1.000)
        float requiredScale = PingTracker.getRequiredCooldownScale();
        if (player.getAttackStrengthScale(0.5f) < requiredScale) {
            // Счётчики не сбрасываем: иначе после перезарядки теряется ещё 2-3 тика на «разогрев»
            return false;
        }

        if (!prioritizeCrits || isCritImpossible(player)) {
            return checkHumanDelay();
        }

        if (!player.onGround()) {
            groundedReadyTicks = 0;
            humanDelayTicks = -1;
            return isCriticalPhase(player);
        }

        boolean hasHeadroom = client.level != null
                && client.level.noCollision(player, player.getBoundingBox().move(0.0, 0.5, 0.0));
        if (client.options.keyJump.isDown() && hasHeadroom) {
            resetTickCounters();
            return false;
        }

        groundedReadyTicks++;
        if (groundedReadyTicks < 1) {
            return false;
        }

        return checkHumanDelay();
    }

    private static boolean checkHumanDelay() {
        if (humanDelayTicks < 0) {
            // При высоком пинге (> 85 мс) не добавляем лишний тик задержки, чтобы не терять темп
            if (PingTracker.getSmoothedPingMs() > 85.0f) {
                humanDelayTicks = 0;
            } else {
                humanDelayTicks = ThreadLocalRandom.current().nextInt(100) < 12 ? 1 : 0;
            }
        }
        if (humanDelayTicks > 0) {
            humanDelayTicks--;
            return false;
        }
        return true;
    }

    private static void performAttack(Minecraft client, Player target) {
        LocalPlayer player = client.player;
        if (player == null || client.gameMode == null) {
            return;
        }

        if (prioritizeCrits && isCriticalPhase(player) && player.isSprinting()) {
            player.setSprinting(false);
            sprintSuppressTicks = PingTracker.getSprintSuppressTicks();
        }

        client.gameMode.attack(player, target);
        player.swing(InteractionHand.MAIN_HAND);
    }

    private static boolean isCriticalPhase(LocalPlayer player) {
        return !player.onGround()
                && player.fallDistance > PingTracker.getCritFallThreshold()
                && player.getDeltaMovement().y < PingTracker.getCritVerticalVelocityThreshold()
                && !isCritImpossible(player);
    }

    private static boolean isCritImpossible(LocalPlayer player) {
        return player.isInWater()
                || player.isInLava()
                || player.onClimbable()
                || player.hasEffect(MobEffects.BLINDNESS)
                || player.isPassenger();
    }
}
