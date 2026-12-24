package com.silentaura.client;

import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.Comparator;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

public class RotationManager {
    public static boolean enabled = false;
    public static boolean moveFix = true;
    public static boolean strictMovementQuantization = true;

    // Базовая дистанция удара (адаптируется через PingTracker в пределах 2.82 - 2.94 блока)
    public static float baseAttackReach = 2.94f;
    // Дистанция предварительного захвата и плавного ведения прицела
    public static float trackRange = 3.25f;
    // Полный обзор 360 градусов
    public static float acquireFov = 360.0f;
    public static float lockFov = 360.0f;

    // Калибровка под чувствительность 65% (0.65 -> 1 отсчёт мыши = 0.2464548°) и 800-1000 DPI
    public static final double CALIBRATED_SENSITIVITY = 0.65;

    // Спокойное ведение на цели (3..65 отсчётов мыши за тик при 65% sens)
    public static float calmTrackFactor = 0.26f;
    public static int calmMaxMouseCounts = 65; // ~16.0° за тик при 65% sens

    // Баллистический флик (резкий кистевой разворот при 800-1000 DPI и 65% sens)
    public static float flickFactor = 0.68f;
    public static int flickMaxMouseCounts = 180; // lower total step cap to keep head/body turns from snapping

    private static Player currentTarget = null;
    private static float serverYRot;
    private static float serverXRot;
    private static boolean hasRotation = false;

    // Ротация, фактически ушедшая на сервер в последнем пакете позиции (его же знает сервер в момент атаки)
    private static float sentYRot;
    private static float sentXRot;
    private static boolean sentValid = false;

    // Реальная ротация камеры на время подмены (нужна KeyboardInput для коррекции движения)
    private static boolean spoofActive = false;
    private static float cameraYRotDuringSpoof;

    // Пауза при смене цели (против Vulcan KillAura Switch-чеков)
    private static int switchCooldownTicks = 0;

    // Состояние баллистического флика
    private static int flickBurstTicks = 0;
    private static int flickTotalTicks = 0;
    private static float flickOvershootYaw = 0.0f;
    private static int critSnapCooldown = 0;

    // Органический дрейф точки прицеливания по корпусу (против Vulcan Aim эвристик)
    private static double noisePhase = 0.0;
    private static double offsetX = 0.0;
    private static double offsetY = 0.0;
    private static double offsetZ = 0.0;

    public static void updateTarget(Minecraft client) {
        if (client.player == null || client.level == null) {
            hardReset(client);
            return;
        }

        if (isSuspended(client.player)) {
            hardReset(client);
            return;
        }

        if (switchCooldownTicks > 0) {
            switchCooldownTicks--;
        }
        if (critSnapCooldown > 0) {
            critSnapCooldown--;
        }

        if (!enabled) {
            if (currentTarget != null) {
                currentTarget = null;
            }
            flickBurstTicks = 0;
            smoothReturnToCamera(client);
            return;
        }

        Vec3 eyePos = client.player.getEyePosition();

        // Проверяем валидность текущей цели
        if (currentTarget != null && !isValidTarget(client, currentTarget, eyePos, lockFov)) {
            currentTarget = null;
            flickBurstTicks = 0;
            switchCooldownTicks = ThreadLocalRandom.current().nextInt(2, 4);
        }

        // Поиск новой цели в радиусе 360°
        if (currentTarget == null && switchCooldownTicks == 0) {
            float effectiveAcquireFov = Mth.clamp(acquireFov, 10.0f, 360.0f);
            currentTarget = client.level.players().stream()
                    .filter(p -> isValidTarget(client, p, eyePos, effectiveAcquireFov))
                    .min(Comparator.comparingDouble(p -> {
                        Vec3 visible = getVisibleAimPoint(client, eyePos, p, false);
                        if (visible == null) {
                            return Double.MAX_VALUE;
                        }
                        double dist = eyePos.distanceTo(visible);
                        double angle = getAngleDifference(client.player, visible);
                        return dist * 12.0 + angle * 0.25;
                    }))
                    .orElse(null);

            if (currentTarget != null) {
                resetAimNoise();
                Vec3 firstAim = getVisibleAimPoint(client, eyePos, currentTarget, false);
                float startY = hasRotation ? serverYRot : client.player.getYRot();
                float startX = hasRotation ? serverXRot : client.player.getXRot();
                float entryAngle = firstAim != null ? getAngleFrom(startY, startX, eyePos, firstAim) : 0.0f;

                if (entryAngle > 18.0f) {
                    startFlickBurst(entryAngle > 75.0f ? 3 : 2, entryAngle);
                }
            }
        }

        if (currentTarget != null) {
            updateAimNoise();
            Vec3 aimPoint = getVisibleAimPoint(client, eyePos, currentTarget, true);
            if (aimPoint == null) {
                currentTarget = null;
                flickBurstTicks = 0;
                switchCooldownTicks = 2;
                smoothReturnToCamera(client);
                return;
            }

            if (!hasRotation) {
                serverYRot = client.player.getYRot();
                serverXRot = client.player.getXRot();
                hasRotation = true;
            }

            float[] targetAngles = calculateAngles(eyePos, aimPoint);
            float angularGap = getAngleFrom(serverYRot, serverXRot, eyePos, aimPoint);

            // Резкий флик при быстром стрейфе цели за спину (> 38°)
            if (flickBurstTicks == 0 && angularGap > 38.0f) {
                startFlickBurst(angularGap > 85.0f ? 3 : 2, angularGap);
            }

            // Срочная доводка в окне крита при падении
            boolean inCritWindow = !client.player.onGround()
                    && client.player.fallDistance > 0.02
                    && client.player.getAttackStrengthScale(0.5f) >= 0.88f;
            if (flickBurstTicks == 0 && critSnapCooldown == 0 && inCritWindow && angularGap > 9.0f) {
                startFlickBurst(2, angularGap);
                critSnapCooldown = 6;
            }

            float effectiveTargetYaw = targetAngles[0];
            if (flickBurstTicks > 1 && Math.abs(flickOvershootYaw) > 0.01f) {
                effectiveTargetYaw = Mth.wrapDegrees(effectiveTargetYaw + flickOvershootYaw);
            }

            float[] nextAngles = computeDynamicRotation(
                    client,
                    serverYRot,
                    serverXRot,
                    effectiveTargetYaw,
                    targetAngles[1],
                    true,
                    true
            );

            serverYRot = nextAngles[0];
            serverXRot = nextAngles[1];

            if (flickBurstTicks > 0) {
                flickBurstTicks--;
                if (flickBurstTicks <= 1) {
                    flickOvershootYaw = 0.0f;
                }
            }
        } else {
            flickBurstTicks = 0;
            smoothReturnToCamera(client);
        }
    }

    private static void startFlickBurst(int ticks, float angleDegrees) {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        flickBurstTicks = ticks;
        flickTotalTicks = ticks;

        if (angleDegrees > 65.0f && rng.nextInt(100) < 55) {
            float sign = rng.nextBoolean() ? 1.0f : -1.0f;
            flickOvershootYaw = sign * (2.0f + rng.nextFloat() * 2.5f);
        } else {
            flickOvershootYaw = 0.0f;
        }
    }

    public static void clearTargetAndReturn(Minecraft client) {
        if (currentTarget != null) {
            currentTarget = null;
            switchCooldownTicks = 2;
        }
        flickBurstTicks = 0;
        smoothReturnToCamera(client);
    }

    private static void resetAimNoise() {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        noisePhase = rng.nextDouble(0.0, Math.PI * 2.0);
        offsetX = rng.nextDouble(-0.04, 0.04);
        offsetY = rng.nextDouble(-0.07, 0.07);
        offsetZ = rng.nextDouble(-0.04, 0.04);
    }

    private static void updateAimNoise() {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        noisePhase += 0.21 + rng.nextDouble(0.0, 0.14);

        double targetX = Math.sin(noisePhase) * 0.055 + rng.nextDouble(-0.015, 0.015);
        double targetY = Math.cos(noisePhase * 0.71) * 0.085 + rng.nextDouble(-0.02, 0.02);
        double targetZ = Math.cos(noisePhase * 1.13) * 0.055 + rng.nextDouble(-0.015, 0.015);

        offsetX = Mth.lerp(0.24, offsetX, Mth.clamp(targetX, -0.075, 0.075));
        offsetY = Mth.lerp(0.24, offsetY, Mth.clamp(targetY, -0.105, 0.105));
        offsetZ = Mth.lerp(0.24, offsetZ, Mth.clamp(targetZ, -0.075, 0.075));
    }

    private static boolean isValidTarget(Minecraft client, Player target, Vec3 eyePos, float allowedFov) {
        if (target == null || target == client.player) {
            return false;
        }
        if (!target.isAlive() || target.isSpectator()) {
            return false;
        }
        if (FriendManager.isFriend(target.getName().getString())) {
            return false;
        }

        Vec3 closest = getClosestPoint(eyePos, target.getBoundingBox());
        if (eyePos.distanceTo(closest) > trackRange) {
            return false;
        }

        Vec3 visiblePoint = getVisibleAimPoint(client, eyePos, target, false);
        if (visiblePoint == null) {
            return false;
        }

        if (allowedFov >= 360.0f) {
            return true;
        }

        return getAngleDifference(client.player, visiblePoint) <= allowedFov / 2.0f;
    }

    /**
     * Выбирает видимую точку внутри реального хитбокса цели с лёгким упреждением по скорости
     * противника (компенсация одностороннего пинга без выхода за границы хитбокса).
     */
    private static Vec3 getVisibleAimPoint(Minecraft client, Vec3 eyePos, Player target, boolean applyNoiseAndLead) {
        AABB box = target.getBoundingBox();
        Vec3 center = box.getCenter();
        double minY = box.minY + box.getYsize() * 0.25;
        double chestY = box.minY + box.getYsize() * 0.56;
        double headY = box.minY + box.getYsize() * 0.84;

        double nx = applyNoiseAndLead ? offsetX : 0.0;
        double ny = applyNoiseAndLead ? offsetY : 0.0;
        double nz = applyNoiseAndLead ? offsetZ : 0.0;

        // Упреждение по горизонтальной скорости цели под текущий пинг (строго внутри реального AABB)
        double leadX = 0.0;
        double leadZ = 0.0;
        if (applyNoiseAndLead) {
            double leadTicks = Mth.clamp(PingTracker.getOneWayTicks() * 0.42, 0.0, 0.85);
            // Скорость чужого игрока берём из смещения позиции за тик: deltaMovement у удалённых игроков почти всегда нулевой
            double velX = target.getX() - target.xo;
            double velZ = target.getZ() - target.zo;
            leadX = Mth.clamp(velX * leadTicks, -0.12, 0.12);
            leadZ = Mth.clamp(velZ * leadTicks, -0.12, 0.12);
        }

        double safeX = Mth.clamp(center.x + nx + leadX, box.minX + 0.12, box.maxX - 0.12);
        double safeZ = Mth.clamp(center.z + nz + leadZ, box.minZ + 0.12, box.maxZ - 0.12);
        double primaryY = Mth.clamp(Mth.clamp(eyePos.y, chestY, headY) + ny, chestY - 0.10, headY);

        Vec3[] candidates = new Vec3[]{
                new Vec3(safeX, primaryY, safeZ),
                new Vec3(center.x, headY, center.z),
                new Vec3(center.x, chestY, center.z),
                new Vec3(center.x, minY, center.z)
        };

        for (Vec3 point : candidates) {
            if (eyePos.distanceTo(point) <= trackRange + 0.25 && hasLineOfSight(client, eyePos, point)) {
                return point;
            }
        }
        return null;
    }

    private static boolean hasLineOfSight(Minecraft client, Vec3 start, Vec3 end) {
        if (client.level == null || client.player == null) {
            return false;
        }
        BlockHitResult hit = client.level.clip(new ClipContext(
                start,
                end,
                ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE,
                client.player
        ));
        return hit.getType() == HitResult.Type.MISS;
    }

    /**
     * Проверяет попадание луча в пределах динамического пинг-безопасного рича (2.82 - 2.94 блока).
     * Атака уходит в начале тика, до пакета позиции этого тика, поэтому сервер в этот момент знает
     * только ротацию из предыдущего пакета. Удар разрешается, только если цель попадает под луч
     * и с ротацией, которая уже на сервере, и с новой, которая уйдёт в конце этого тика.
     */
    public static boolean canHitTarget(Minecraft client) {
        if (currentTarget == null || !hasRotation || client.player == null || client.level == null) {
            return false;
        }

        float effectiveReach = PingTracker.getEffectiveAttackReach(baseAttackReach);
        Vec3 eyePos = client.player.getEyePosition();

        if (!rayHitsTarget(client, eyePos, serverXRot, serverYRot, effectiveReach)) {
            return false;
        }
        return !sentValid || rayHitsTarget(client, eyePos, sentXRot, sentYRot, effectiveReach);
    }

    private static boolean rayHitsTarget(Minecraft client, Vec3 eyePos, float xRot, float yRot, float effectiveReach) {
        Vec3 lookVec = calculateViewVector(xRot, yRot);
        Vec3 endPos = eyePos.add(lookVec.scale(effectiveReach));

        BlockHitResult blockHit = client.level.clip(new ClipContext(
                eyePos,
                endPos,
                ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE,
                client.player
        ));

        double maxAllowedDist = effectiveReach;
        if (blockHit.getType() != HitResult.Type.MISS) {
            maxAllowedDist = eyePos.distanceTo(blockHit.getLocation());
        }

        AABB exactBox = currentTarget.getBoundingBox();
        Optional<Vec3> entityHit = exactBox.clip(eyePos, endPos);

        // При пинге > 55 мс дополнительно учитываем смещение движущейся цели за половину RTT
        if (entityHit.isEmpty() && PingTracker.getOneWayTicks() > 0.55f) {
            double shiftTicks = Mth.clamp(PingTracker.getOneWayTicks() * 0.35, 0.0, 0.65);
            double dx = Mth.clamp((currentTarget.getX() - currentTarget.xo) * shiftTicks, -0.14, 0.14);
            double dz = Mth.clamp((currentTarget.getZ() - currentTarget.zo) * shiftTicks, -0.14, 0.14);
            if (Math.abs(dx) > 0.01 || Math.abs(dz) > 0.01) {
                entityHit = exactBox.move(dx, 0.0, dz).clip(eyePos, endPos);
            }
        }

        if (entityHit.isEmpty()) {
            return false;
        }

        double entityDist = eyePos.distanceTo(entityHit.get());
        return entityDist <= maxAllowedDist && entityDist <= effectiveReach;
    }

    private static void smoothReturnToCamera(Minecraft client) {
        if (!hasRotation || client.player == null) {
            return;
        }

        float clientYRot = client.player.getYRot();
        float clientXRot = client.player.getXRot();

        // Compare orientations modulo 360°, but keep serverYRot continuous while returning.
        // This prevents a -200° long-way return when the camera crosses the +/-180° boundary.
        float yawDelta = Mth.wrapDegrees(clientYRot - serverYRot);
        float diffYaw = Math.abs(yawDelta);
        float diffPitch = Math.abs(clientXRot - serverXRot);

        if (diffYaw < 1.5f && diffPitch < 1.5f) {
            hasRotation = false;
            serverYRot = clientYRot;
            serverXRot = clientXRot;
            return;
        }

        float nearestEquivalentYaw = serverYRot + yawDelta;
        float[] returned = computeDynamicRotation(
                client,
                serverYRot,
                serverXRot,
                nearestEquivalentYaw,
                clientXRot,
                false,
                false
        );
        serverYRot = returned[0];
        serverXRot = returned[1];
    }

    public static void hardReset(Minecraft client) {
        currentTarget = null;
        hasRotation = false;
        switchCooldownTicks = 0;
        flickBurstTicks = 0;
        critSnapCooldown = 0;
        sentValid = false;
        spoofActive = false;
        if (client.player != null) {
            serverYRot = client.player.getYRot();
            serverXRot = client.player.getXRot();
        }
    }

    public static Player getTarget() {
        return currentTarget;
    }

    public static boolean hasRotation() {
        return hasRotation;
    }

    /**
     * Состояния, в которых физика зависит от направления взгляда (полёт на элитрах, транспорт)
     * или клиент шлёт ротацию не через sendPosition: подмену ротации в них не ведём.
     */
    public static boolean isSuspended(Player player) {
        return player.isPassenger() || player.isFallFlying() || player.isSleeping() || !player.isAlive();
    }

    public static void beginSpoof(float cameraYRot) {
        cameraYRotDuringSpoof = cameraYRot;
        spoofActive = true;
    }

    public static void endSpoof() {
        spoofActive = false;
    }

    /**
     * Реальный yaw камеры независимо от того, идёт ли сейчас подмена ротации игрока.
     */
    public static float getCameraYRot(Player player) {
        return spoofActive ? cameraYRotDuringSpoof : player.getYRot();
    }

    public static void recordSentRotation(float yRot, float xRot) {
        sentYRot = yRot;
        sentXRot = xRot;
        sentValid = true;
    }

    public static float getServerYRot() {
        return serverYRot;
    }

    public static float getServerXRot() {
        return serverXRot;
    }

    /**
     * Квантует угловой поворот строго в целых отсчётах (counts) сенсора мыши
     * под фактическую чувствительность клиента через ванильную формулу getMouseGcd().
     */
    private static float[] computeDynamicRotation(Minecraft client,
                                                  float currentYaw,
                                                  float currentPitch,
                                                  float targetYaw,
                                                  float targetPitch,
                                                  boolean trackingTarget,
                                                  boolean shortestYawPath) {
        float rawDeltaYaw = shortestYawPath
                ? Mth.wrapDegrees(targetYaw - currentYaw)
                : targetYaw - currentYaw;
        float rawDeltaPitch = targetPitch - currentPitch;

        float totalDistance = (float) Math.hypot(rawDeltaYaw, rawDeltaPitch);
        if (totalDistance < 0.05f) {
            return new float[]{currentYaw, currentPitch};
        }

        float gcd = getMouseGcd(client);
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        float dynamicFactor;
        int maxCounts;
        boolean isSharpFlick = trackingTarget && flickBurstTicks > 0;

        if (isSharpFlick) {
            float phaseProgress = flickTotalTicks > 1
                    ? (float) (flickTotalTicks - flickBurstTicks) / (flickTotalTicks - 1)
                    : 0.5f;
            float ballisticProfile = (flickBurstTicks == 1)
                    ? 0.62f
                    : (0.95f + 0.15f * (float) Math.sin(phaseProgress * Math.PI));
            float jitter = 0.93f + rng.nextFloat() * 0.14f;

            dynamicFactor = Mth.clamp(flickFactor * ballisticProfile * jitter, 0.36f, 0.80f);
            maxCounts = (flickBurstTicks == 1) ? 110 : flickMaxMouseCounts; // shorter braking step and a bounded burst step
        } else if (trackingTarget) {
            float normalizedDist = Mth.clamp(totalDistance / 32.0f, 0.0f, 1.0f);
            float curveMultiplier = 0.72f + 0.45f * (float) Math.sin(normalizedDist * Math.PI * 0.5);
            float jitter = 0.88f + rng.nextFloat() * 0.24f;

            dynamicFactor = Mth.clamp(calmTrackFactor * curveMultiplier * jitter, 0.15f, 0.42f);
            maxCounts = calmMaxMouseCounts;
        } else {
            dynamicFactor = 0.36f + rng.nextFloat() * 0.08f;
            maxCounts = 130;
        }

        float stepYaw = rawDeltaYaw * dynamicFactor;
        float stepPitch = rawDeltaPitch * dynamicFactor;

        long yawCounts = Math.round(stepYaw / gcd);
        long pitchCounts = Math.round(stepPitch / gcd);

        // Ограничиваем скорость в отсчётах сенсора мыши; угол одного count зависит от настроек клиента.
        double totalCounts = Math.hypot(yawCounts, pitchCounts);
        if (totalCounts > maxCounts) {
            double scale = maxCounts / totalCounts;
            yawCounts = Math.round(yawCounts * scale);
            pitchCounts = Math.round(pitchCounts * scale);
        }

        // Естественная вертикальная дуга при резком горизонтальном флике и защита от нулевого Pitch
        if (trackingTarget && Math.abs(yawCounts) >= 2 && pitchCounts == 0) {
            long arcCounts = isSharpFlick ? rng.nextLong(1, 3) : 1L;
            pitchCounts = rng.nextBoolean() ? arcCounts : -arcCounts;
        }

        float nextYaw = currentYaw + yawCounts * gcd;
        float nextPitch = Mth.clamp(currentPitch + pitchCounts * gcd, -90.0f, 90.0f);
        return new float[]{nextYaw, nextPitch};
    }

    public static float getMouseGcd(Minecraft client) {
        double sensitivity = client.options != null
                ? client.options.sensitivity().get()
                : CALIBRATED_SENSITIVITY;

        double f = sensitivity * 0.6 + 0.2;
        return (float) (f * f * f * 8.0 * 0.15);
    }

    private static Vec3 calculateViewVector(float xRot, float yRot) {
        float f = xRot * ((float) Math.PI / 180.0f);
        float g = -yRot * ((float) Math.PI / 180.0f);
        float h = Mth.cos(g);
        float i = Mth.sin(g);
        float j = Mth.cos(f);
        float k = Mth.sin(f);
        return new Vec3(i * j, -k, h * j);
    }

    private static Vec3 getClosestPoint(Vec3 eye, AABB box) {
        double x = Mth.clamp(eye.x, box.minX, box.maxX);
        double y = Mth.clamp(eye.y, box.minY, box.maxY);
        double z = Mth.clamp(eye.z, box.minZ, box.maxZ);
        return new Vec3(x, y, z);
    }

    private static float[] calculateAngles(Vec3 from, Vec3 to) {
        double diffX = to.x - from.x;
        double diffY = to.y - from.y;
        double diffZ = to.z - from.z;
        double distXZ = Math.hypot(diffX, diffZ);

        float yaw = (float) (Math.toDegrees(Math.atan2(diffZ, diffX)) - 90.0);
        float pitch = (float) (-Math.toDegrees(Math.atan2(diffY, distXZ)));

        return new float[]{Mth.wrapDegrees(yaw), Mth.clamp(pitch, -90.0f, 90.0f)};
    }

    private static float getAngleDifference(Player player, Vec3 targetPos) {
        return getAngleFrom(player.getYRot(), player.getXRot(), player.getEyePosition(), targetPos);
    }

    private static float getAngleFrom(float fromYaw, float fromPitch, Vec3 eyePos, Vec3 targetPos) {
        float[] angles = calculateAngles(eyePos, targetPos);
        float yawDiff = Math.abs(Mth.wrapDegrees(angles[0] - fromYaw));
        float pitchDiff = Math.abs(angles[1] - fromPitch);
        return (float) Math.hypot(yawDiff, pitchDiff);
    }
}
