package com.mik.tempwinter.compat.dh;

import com.mik.tempwinter.WinterConfig;
import com.mik.tempwinter.weather.ClientWeatherState;
import com.mik.tempwinter.weather.RealWeatherService;
import com.mojang.logging.LogUtils;
import com.seibel.distanthorizons.api.DhApi;
import com.seibel.distanthorizons.api.interfaces.block.IDhApiBlockStateWrapper;
import com.seibel.distanthorizons.api.methods.events.DhApiEventRegister;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiAfterDhInitEvent;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiBlockColorOverrideEvent;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiBlockStateWrapperCreatedEvent;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiEventParam;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;

import java.util.Locale;

/**
 * Distant Horizons 3.x API bridge:
 * - Enables color override capability on surface terrain, foliage, and water wrappers as DH creates them.
 * - Dynamically tints far LOD water (ice) and sky-facing surfaces (snow) from an immutable weather snapshot.
 * - Debounces DH render-cache refreshes so LOD horizons update on thaw/freeze transitions without lag spikes.
 */
public final class DistantHorizonsBridge {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String OVERWORLD_DIM = "minecraft:overworld";

    private record RenderSnapshot(
            boolean enabled,
            boolean placeSnowBlocks,
            boolean winterFoliageTint,
            boolean activelySnowing,
            boolean hasSnowDepthSync,
            boolean winterSeasonActive,
            double tempC,
            double freezeTempC,
            double meltTempC,
            double snowDepthM,
            boolean altitudeCold
    ) {
        int visualBucketKey() {
            if (!enabled) {
                return -1;
            }
            boolean frozenSeaLevel = placeSnowBlocks && tempC <= freezeTempC;
            int snowBucket = computeSnowBucket();
            int h = 17;
            h = 31 * h + (frozenSeaLevel ? 1 : 0);
            h = 31 * h + snowBucket;
            h = 31 * h + (winterFoliageTint && winterSeasonActive ? 1 : 0);
            h = 31 * h + (altitudeCold ? 1 : 0);
            return h;
        }

        private int computeSnowBucket() {
            double layers = computeEffectiveLayers(64);
            if (layers < 0.15) {
                return 0;
            }
            if (layers < 1.0) {
                return 1;
            }
            if (layers < 2.0) {
                return 2;
            }
            if (layers < 6.0) {
                return 3;
            }
            return 4;
        }

        double computeEffectiveLayers(int y) {
            if (!placeSnowBlocks) {
                return 0.0;
            }
            double effectiveTemp = altitudeCold && y > 120 ? tempC - (y - 120) / 16.0 : tempC;
            if (effectiveTemp > meltTempC + 1.0) {
                return 0.0;
            }
            double depthM = snowDepthM;
            if (!hasSnowDepthSync && winterSeasonActive && effectiveTemp <= freezeTempC) {
                depthM = Math.max(depthM, 0.08);
            }
            double layers = depthM * 26.0;
            if (altitudeCold && y > 120 && depthM >= 0.005) {
                layers += ((y - 120) / 32.0) * 0.5;
            }
            if (activelySnowing && effectiveTemp <= freezeTempC && layers < 2.0) {
                layers = 2.0;
            }
            return layers;
        }
    }

    private static volatile boolean registered = false;
    private static volatile boolean dhInitialized = false;
    private static volatile RenderSnapshot snapshot = null;

    private static int lastAppliedBucketKey = Integer.MIN_VALUE;
    private static int pendingBucketKey = Integer.MIN_VALUE;
    private static long ticksSinceWorldJoin = 0L;
    private static long lastRefreshTick = -10000L;
    private static boolean immediateRefreshRequested = false;

    private DistantHorizonsBridge() {
    }

    public static void registerClient() {
        if (registered) {
            return;
        }
        registered = true;
        try {
            DhApiEventRegister.on(DhApiAfterDhInitEvent.class, new DhApiAfterDhInitEvent() {
                @Override
                public void afterDistantHorizonsInit(DhApiEventParam<Void> event) {
                    dhInitialized = true;
                    immediateRefreshRequested = true;
                    LOGGER.info("[RealWeather] Distant Horizons API initialized; winter LOD tinting active.");
                }
            });

            DhApiEventRegister.on(DhApiBlockStateWrapperCreatedEvent.class, new DhApiBlockStateWrapperCreatedEvent() {
                @Override
                public void blockStateWrapperCreated(DhApiEventParam<DhApiBlockStateWrapperCreatedEvent.EventParam> event) {
                    DhApiBlockStateWrapperCreatedEvent.EventParam param = event.value;
                    if (param == null) {
                        return;
                    }
                    IDhApiBlockStateWrapper wrapper = param.getBlockStateWrapper();
                    if (wrapper != null && isOverridableSurface(wrapper)) {
                        param.setAllowApiColorOverride(true);
                    }
                }
            });

            DhApiEventRegister.on(DhApiBlockColorOverrideEvent.class, new DhApiBlockColorOverrideEvent() {
                @Override
                public void onBlockColorOverridden(DhApiEventParam<DhApiBlockColorOverrideEvent.EventParam> event) {
                    applyWeatherColor(event.value);
                }
            });
        } catch (Throwable t) {
            LOGGER.warn("[RealWeather] Failed to register Distant Horizons API listeners: {}", t.getMessage());
        }
    }

    public static void resetClientState() {
        snapshot = null;
        lastAppliedBucketKey = Integer.MIN_VALUE;
        pendingBucketKey = Integer.MIN_VALUE;
        ticksSinceWorldJoin = 0L;
        lastRefreshTick = -10000L;
        immediateRefreshRequested = false;
    }

    public static void requestImmediateRefresh() {
        immediateRefreshRequested = true;
    }

    public static void tickClient(Minecraft mc) {
        if (mc.level == null || mc.player == null) {
            return;
        }
        ticksSinceWorldJoin++;

        RenderSnapshot next = captureSnapshot(mc);
        snapshot = next;

        if (!dhInitialized || DhApi.Delayed.renderProxy == null) {
            return;
        }

        int key = next.visualBucketKey();
        if (lastAppliedBucketKey == Integer.MIN_VALUE) {
            // Wait ~2s after joining a world so initial DH LOD startup finishes before triggering one sync refresh.
            if (ticksSinceWorldJoin >= 40L && key != -1) {
                triggerCacheRefresh(key);
            }
            return;
        }

        if (key == lastAppliedBucketKey && !immediateRefreshRequested) {
            pendingBucketKey = Integer.MIN_VALUE;
            return;
        }

        pendingBucketKey = key;
        long cooldownTicks = Math.max(60L, WinterConfig.DISTANT_HORIZONS_REFRESH_SECONDS.get() * 20L);
        if (immediateRefreshRequested || (ticksSinceWorldJoin - lastRefreshTick) >= cooldownTicks) {
            triggerCacheRefresh(pendingBucketKey);
        }
    }

    private static void triggerCacheRefresh(int newKey) {
        try {
            if (DhApi.Delayed.renderProxy != null) {
                DhApi.Delayed.renderProxy.clearRenderDataCache();
                lastAppliedBucketKey = newKey;
                pendingBucketKey = Integer.MIN_VALUE;
                lastRefreshTick = ticksSinceWorldJoin;
                immediateRefreshRequested = false;
            }
        } catch (Throwable t) {
            LOGGER.debug("[RealWeather] Failed to clear DH render cache: {}", t.getMessage());
        }
    }

    private static RenderSnapshot captureSnapshot(Minecraft mc) {
        boolean realWeatherEnabled = WinterConfig.REAL_WEATHER_ENABLED.get();
        boolean vanillaMode = realWeatherEnabled && ClientWeatherState.isExplicitlyDisabled();
        boolean inOverworld = ClientWeatherState.isInOverworld();
        boolean enabled = WinterConfig.isEnabled()
                && WinterConfig.DISTANT_HORIZONS_INTEGRATION.get()
                && inOverworld
                && !vanillaMode;

        boolean hasSpServer = mc.hasSingleplayerServer();
        double baseTempC = ClientWeatherState.hasReceivedSync()
                ? ClientWeatherState.getTempC()
                : (hasSpServer ? RealWeatherService.getCurrentTempC() : -1.0);
        boolean activelySnowing = ClientWeatherState.hasReceivedSync()
                ? (!ClientWeatherState.isRain() && ClientWeatherState.isActive() && ClientWeatherState.getIntensity() > 0.15F)
                : (hasSpServer && RealWeatherService.getIntensity() > 0.15F && !RealWeatherService.shouldUseRain());
        boolean winterSeason = ClientWeatherState.hasReceivedSync()
                ? ClientWeatherState.isWinterSeasonActive()
                : true;
        boolean hasSnowSync = ClientWeatherState.hasSnowDepthSync() || hasSpServer;
        double snowDepthM = ClientWeatherState.hasSnowDepthSync()
                ? ClientWeatherState.getSnowDepthMeters()
                : (hasSpServer ? RealWeatherService.getSnowDepthMeters() : 0.0);

        return new RenderSnapshot(
                enabled,
                WinterConfig.PLACE_SNOW_BLOCKS.get(),
                WinterConfig.WINTER_FOLIAGE_COLORS.get(),
                activelySnowing,
                hasSnowSync,
                winterSeason,
                baseTempC,
                WinterConfig.FREEZE_TEMPERATURE_C.get(),
                WinterConfig.MELT_TEMPERATURE_C.get(),
                snowDepthM,
                WinterConfig.ALTITUDE_COLD_ENABLED.get()
        );
    }

    private static void applyWeatherColor(DhApiBlockColorOverrideEvent.EventParam param) {
        RenderSnapshot snap = snapshot;
        if (snap == null || !snap.enabled || param == null) {
            return;
        }
        if (!OVERWORLD_DIM.equals(param.getLevelWrapper().getDimensionName())) {
            return;
        }

        IDhApiBlockStateWrapper wrapper = param.getBlockStateWrapper();
        if (wrapper == null || wrapper.isAir()) {
            return;
        }

        String blockId = extractBlockId(wrapper.getSerialString());
        if (blockId.isEmpty()) {
            return;
        }

        int x = param.getBlockPosX();
        int y = param.getBlockPosY();
        int z = param.getBlockPosZ();
        double effectiveTemp = snap.altitudeCold && y > 120
                ? snap.tempC - (y - 120) / 16.0
                : snap.tempC;

        if (isWaterBlock(wrapper, blockId)) {
            if (y >= 48 && snap.placeSnowBlocks && effectiveTemp <= snap.freezeTempC) {
                int v = hash2d(x, z) & 15;
                int r = clampByte(144 + v);
                int g = clampByte(184 + (v * 2) / 3);
                int b = clampByte(228 + (v * 2) / 3);
                param.setColor(255, r, g, b);
            }
            return;
        }

        boolean leavesOrGrass = isFoliageOrGrass(blockId);
        if (!leavesOrGrass && y < 54) {
            return;
        }
        if (y < 40) {
            return;
        }

        double layers = snap.computeEffectiveLayers(y);
        float snowCover = layersToSnowCover(layers);
        if (snowCover <= 0.01F) {
            return;
        }

        float variation = hash01(leavesOrGrass ? (x >> 1) : x, leavesOrGrass ? (z >> 1) : z);
        float blend = leavesOrGrass
                ? snowCover * (0.58F + 0.34F * variation)
                : Math.min(1.0F, snowCover * (0.86F + 0.14F * variation));

        int shade = (hash2d(x, z) & 7) - 3;
        int targetR = clampByte(238 + shade);
        int targetG = clampByte(243 + shade);
        int targetB = clampByte(248 + shade);

        int r = lerpByte(param.getRed(), targetR, blend);
        int g = lerpByte(param.getGreen(), targetG, blend);
        int b = lerpByte(param.getBlue(), targetB, blend);
        param.setColor(param.getAlpha(), r, g, b);
    }

    private static float layersToSnowCover(double layers) {
        if (layers < 0.15) {
            return 0.0F;
        }
        if (layers >= 2.0) {
            return 0.94F;
        }
        return (float) (0.35 + 0.59 * ((layers - 0.15) / 1.85));
    }

    private static boolean isOverridableSurface(IDhApiBlockStateWrapper wrapper) {
        if (wrapper.isAir()) {
            return false;
        }
        String blockId = extractBlockId(wrapper.getSerialString());
        if (blockId.isEmpty()) {
            return false;
        }
        if (isWaterBlock(wrapper, blockId)) {
            return true;
        }
        if (wrapper.isLiquid()) {
            return false;
        }
        if (blockId.contains("snow") || blockId.contains("ice") || isExcludedSurface(blockId)) {
            return false;
        }
        return wrapper.isSolid() || isFoliageOrGrass(blockId);
    }

    private static boolean isWaterBlock(IDhApiBlockStateWrapper wrapper, String blockId) {
        return wrapper.isLiquid() && (blockId.equals("minecraft:water") || blockId.endsWith(":water"));
    }

    private static boolean isFoliageOrGrass(String blockId) {
        return blockId.contains("leaves")
                || blockId.contains("grass")
                || blockId.contains("fern")
                || blockId.contains("moss")
                || blockId.contains("azalea")
                || blockId.endsWith("podzol")
                || blockId.endsWith("mycelium")
                || blockId.endsWith("dirt_path");
    }

    private static boolean isExcludedSurface(String blockId) {
        return blockId.contains("lava")
                || blockId.contains("fire")
                || blockId.contains("torch")
                || blockId.contains("lantern")
                || blockId.contains("glowstone")
                || blockId.contains("shroomlight")
                || blockId.contains("campfire")
                || blockId.contains("magma")
                || blockId.contains("beacon")
                || blockId.contains("redstone_lamp")
                || blockId.contains("rail")
                || blockId.contains("glass")
                || blockId.contains("obsidian")
                || blockId.contains("_ore")
                || blockId.contains("netherrack")
                || blockId.contains("end_stone");
    }

    private static String extractBlockId(String serial) {
        if (serial == null || serial.isEmpty()) {
            return "";
        }
        int bracket = serial.indexOf('[');
        String id = bracket >= 0 ? serial.substring(0, bracket) : serial;
        return id.toLowerCase(Locale.ROOT);
    }

    private static int hash2d(int x, int z) {
        int h = x * 374761393 + z * 668265263;
        h = (h ^ (h >> 13)) * 1274126177;
        return h ^ (h >> 16);
    }

    private static float hash01(int x, int z) {
        return (hash2d(x, z) & 0xFF) / 255.0F;
    }

    private static int lerpByte(int from, int to, float t) {
        return clampByte(Math.round(from + (to - from) * t));
    }

    private static int clampByte(int value) {
        return Math.max(0, Math.min(255, value));
    }
}
