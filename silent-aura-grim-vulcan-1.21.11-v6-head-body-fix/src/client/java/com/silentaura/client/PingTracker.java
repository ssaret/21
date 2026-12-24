package com.silentaura.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.util.Mth;

public class PingTracker {
    private static float smoothedPingMs = 40.0f;
    private static float jitterMs = 2.0f;
    private static int rawPingMs = 40;
    private static boolean initialized = false;

    public static void update(Minecraft client) {
        if (client.player == null) {
            reset();
            return;
        }

        ClientPacketListener connection = client.getConnection();
        if (connection == null) {
            return;
        }

        PlayerInfo info = connection.getPlayerInfo(client.player.getUUID());
        if (info == null) {
            return;
        }

        int latency = info.getLatency();
        if (latency <= 0 || latency > 2000) {
            return;
        }

        rawPingMs = latency;
        if (!initialized) {
            smoothedPingMs = latency;
            jitterMs = 2.0f;
            initialized = true;
            return;
        }

        float delta = Math.abs(latency - smoothedPingMs);
        jitterMs = Mth.lerp(0.22f, jitterMs, delta);
        smoothedPingMs = Mth.lerp(0.18f, smoothedPingMs, (float) latency);
    }

    public static void reset() {
        smoothedPingMs = 40.0f;
        jitterMs = 2.0f;
        rawPingMs = 40;
        initialized = false;
    }

    public static int getRawPingMs() {
        return rawPingMs;
    }

    public static float getSmoothedPingMs() {
        return smoothedPingMs;
    }

    public static float getJitterMs() {
        return jitterMs;
    }

    /**
     * Односторонняя задержка (клиент -> сервер) в игровых тиках (1 тик = 50 мс).
     */
    public static float getOneWayTicks() {
        return Mth.clamp((smoothedPingMs * 0.5f) / 50.0f, 0.0f, 3.0f);
    }

    /**
     * Динамическая безопасная дистанция удара под текущий пинг и джиттер:
     * - При пинге <= 45 мс: 2.94 блока.
     * - При высоком пинге / скачках соединения: плавно снижается до 2.82 блока,
     *   исключая фальш-флаги GrimAC Reach и Vulcan Reach.
     */
    public static float getEffectiveAttackReach(float baseReach) {
        float pingPenalty = Math.max(0.0f, smoothedPingMs - 45.0f) * 0.00085f;
        float jitterPenalty = Math.max(0.0f, jitterMs - 5.0f) * 0.0018f;
        float totalPenalty = Mth.clamp(pingPenalty + jitterPenalty, 0.0f, 0.12f);
        return Mth.clamp(baseReach - totalPenalty, 2.80f, 2.95f);
    }

    /**
     * Компенсация задержки доставки пакета атаки для шкалы перезарядки:
     * при пинге > 65 мс удар можно инициировать на 0.985f (за ~0.75 мс до 1.0f),
     * так как к моменту прихода пакета на сервер шкала гарантированно равна 100%.
     */
    public static float getRequiredCooldownScale() {
        if (smoothedPingMs <= 65.0f) {
            return 1.0f;
        }
        float reduction = Mth.clamp((smoothedPingMs - 65.0f) * 0.00025f, 0.0f, 0.015f);
        return 1.0f - reduction;
    }

    /**
     * Длительность подавления спринта после крита с учётом задержки сети.
     */
    public static int getSprintSuppressTicks() {
        return (smoothedPingMs >= 80.0f || jitterMs >= 15.0f) ? 3 : 2;
    }

    /**
     * Минимальная дистанция падения для подтверждения крита на сервере с учётом пинга.
     */
    public static double getCritFallThreshold() {
        return smoothedPingMs >= 75.0f ? 0.055 : 0.04;
    }

    public static double getCritVerticalVelocityThreshold() {
        return smoothedPingMs >= 75.0f ? -0.058 : -0.05;
    }
}
