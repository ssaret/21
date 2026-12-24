package com.silentaura.client.mixin;

import com.silentaura.client.PingTracker;
import com.silentaura.client.RotationManager;
import com.silentaura.client.SilentAuraClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LocalPlayer.class)
public abstract class LocalPlayerMixin {

    @Unique
    private float savedYRot;

    @Unique
    private float savedXRot;

    @Unique
    private boolean spoofed;

    @Inject(method = "tick", at = @At("HEAD"))
    private void onTickHead(CallbackInfo ci) {
        Minecraft client = Minecraft.getInstance();
        if (client.player != (Object) this) {
            return;
        }

        PingTracker.update(client);
        SilentAuraClient.tickStateTimers();

        if (client.screen != null) {
            RotationManager.clearTargetAndReturn(client);
            SilentAuraClient.resetTickCounters();
            return;
        }

        RotationManager.updateTarget(client);

        if (RotationManager.enabled && RotationManager.hasRotation()) {
            applyServerRotation();
            try {
                SilentAuraClient.onPreTickCombat(client);
            } finally {
                restoreClientRotation();
            }
        }
    }

    @Inject(method = "aiStep", at = @At("HEAD"))
    private void onAiStepHead(CallbackInfo ci) {
        LocalPlayer player = (LocalPlayer) (Object) this;
        if (SilentAuraClient.isSprintSuppressed() && player.isSprinting()) {
            player.setSprinting(false);
        }

        // Keep the server yaw active through the entire LivingEntity.tick() body-turn phase.
        // moveFix controls WASD vector correction, not whether the model/server rotation is spoofed.
        applyServerRotation();
    }

    @Inject(method = "aiStep", at = @At("RETURN"))
    private void onAiStepReturn(CallbackInfo ci) {
        LocalPlayer player = (LocalPlayer) (Object) this;
        if (SilentAuraClient.isSprintSuppressed() && player.isSprinting()) {
            player.setSprinting(false);
        }
        // Do not restore here: LivingEntity.tick() calculates yBodyRot after aiStep() returns.
    }

    @Inject(method = "tick", at = @At("RETURN"))
    private void onTickReturn(CallbackInfo ci) {
        LocalPlayer player = (LocalPlayer) (Object) this;
        // LocalPlayer.tick() calls super.tick() before sendPosition(). By this point vanilla has
        // completed tickHeadTurn(), so restoring the camera no longer changes the yaw used by the
        // body-turn calculation. sendPosition() may already have restored it; this is idempotent.
        restoreClientRotation();

        // Vanilla derives body yaw from movement/attack animation while head yaw follows player yaw.
        // Keep the local third-person model unified while SilentAura owns a spoofed rotation.
        // This is render-side only: the vanilla movement packet has no body-yaw field, so it cannot
        // force the same pose on other clients without server-side support.
        if (RotationManager.hasRotation() && player.isAlive() && !player.isPassenger()) {
            player.yBodyRot = player.yHeadRot;
            player.yBodyRotO = player.yHeadRotO;
        }
    }

    @Inject(method = "sendPosition", at = @At("HEAD"))
    private void onSendPositionHead(CallbackInfo ci) {
        applyServerRotation();
        LocalPlayer player = (LocalPlayer) (Object) this;
        RotationManager.recordSentRotation(player.getYRot(), player.getXRot());
    }

    @Inject(method = "sendPosition", at = @At("RETURN"))
    private void onSendPositionReturn(CallbackInfo ci) {
        restoreClientRotation();
    }

    @Unique
    private void applyServerRotation() {
        LocalPlayer player = (LocalPlayer) (Object) this;
        // Подмена идёт и на пути возврата к камере (enabled уже false), иначе сервер получит резкий скачок
        if (!this.spoofed && RotationManager.hasRotation() && !RotationManager.isSuspended(player)) {
            this.savedYRot = player.getYRot();
            this.savedXRot = player.getXRot();
            RotationManager.beginSpoof(this.savedYRot);

            player.setYRot(RotationManager.getServerYRot());
            player.setXRot(RotationManager.getServerXRot());
            this.spoofed = true;
        }
    }

    @Unique
    private void restoreClientRotation() {
        if (this.spoofed) {
            LocalPlayer player = (LocalPlayer) (Object) this;
            player.setYRot(this.savedYRot);
            player.setXRot(this.savedXRot);
            this.spoofed = false;
            RotationManager.endSpoof();
        }
    }
}
