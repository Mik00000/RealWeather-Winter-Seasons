package com.mik.tempwinter.compat;

import com.mik.tempwinter.WinterConfig;
import com.mik.tempwinter.weather.ClientWeatherState;
import com.mik.tempwinter.weather.RealWeatherService;
import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.fml.ModList;
import org.slf4j.Logger;

import java.lang.reflect.Method;
import java.util.ArrayDeque;

/**
 * Optional compatibility facade for Voxy (Fabric & unofficial NeoForge Connector ports).
 * Uses safe reflection for VoxelIngestService.tryAutoIngestChunk so it works across Intermediary and Mojmap at runtime.
 */
public final class VoxyCompat {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final boolean VOXY_LOADED = ModList.get().isLoaded("voxy");

    private static volatile boolean reflectChecked = false;
    private static Method tryAutoIngestMethod = null;

    private static int lastBucketKey = Integer.MIN_VALUE;
    private static final ArrayDeque<Long> INGEST_QUEUE = new ArrayDeque<>();

    private VoxyCompat() {
    }

    public static boolean isAvailable() {
        return VOXY_LOADED;
    }

    public static void resetClientState() {
        lastBucketKey = Integer.MIN_VALUE;
        INGEST_QUEUE.clear();
    }

    public static void tickClient(Minecraft mc) {
        if (!VOXY_LOADED || !WinterConfig.isLoaded() || mc.level == null || mc.player == null) {
            return;
        }
        if (!WinterConfig.isEnabled() || !WinterConfig.VOXY_INTEGRATION.get() || !ClientWeatherState.isInOverworld()) {
            INGEST_QUEUE.clear();
            return;
        }
        ensureReflect();
        if (tryAutoIngestMethod == null) {
            return;
        }

        int key = computeBucketKey(mc);
        if (key != lastBucketKey) {
            lastBucketKey = key;
            enqueueNearbyLoadedChunks(mc);
        }

        if (!INGEST_QUEUE.isEmpty() && mc.level.getGameTime() % 2L == 0L) {
            Long packed = INGEST_QUEUE.pollFirst();
            if (packed != null) {
                int cx = ChunkPos.getX(packed);
                int cz = ChunkPos.getZ(packed);
                ClientChunkCache source = mc.level.getChunkSource();
                LevelChunk chunk = source.getChunk(cx, cz, false);
                if (chunk != null && !chunk.isEmpty()) {
                    try {
                        tryAutoIngestMethod.invoke(null, chunk);
                    } catch (Throwable t) {
                        LOGGER.debug("[RealWeather] Voxy chunk ingest failed: {}", t.getMessage());
                    }
                }
            }
        }
    }

    private static int computeBucketKey(Minecraft mc) {
        boolean hasSp = mc.hasSingleplayerServer();
        double tempC = ClientWeatherState.hasReceivedSync()
                ? ClientWeatherState.getTempC()
                : (hasSp ? RealWeatherService.getCurrentTempC() : -1.0);
        double depthM = ClientWeatherState.hasSnowDepthSync()
                ? ClientWeatherState.getSnowDepthMeters()
                : (hasSp ? RealWeatherService.getSnowDepthMeters() : 0.0);
        boolean frozen = tempC <= WinterConfig.FREEZE_TEMPERATURE_C.get();
        int snowStep = depthM >= 0.04 ? 2 : (depthM >= 0.005 ? 1 : 0);
        return (frozen ? 10 : 0) + snowStep;
    }

    private static void enqueueNearbyLoadedChunks(Minecraft mc) {
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) {
            return;
        }
        int pcx = mc.player.chunkPosition().x;
        int pcz = mc.player.chunkPosition().z;
        int r = Math.min(8, mc.options.getEffectiveRenderDistance());
        INGEST_QUEUE.clear();
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                INGEST_QUEUE.addLast(ChunkPos.asLong(pcx + dx, pcz + dz));
            }
        }
    }

    private static void ensureReflect() {
        if (reflectChecked) {
            return;
        }
        reflectChecked = true;
        try {
            Class<?> cls = Class.forName("me.cortex.voxy.common.world.service.VoxelIngestService");
            tryAutoIngestMethod = cls.getMethod("tryAutoIngestChunk", LevelChunk.class);
        } catch (Throwable t) {
            LOGGER.debug("[RealWeather] VoxelIngestService.tryAutoIngestChunk not found: {}", t.getMessage());
        }
    }
}
