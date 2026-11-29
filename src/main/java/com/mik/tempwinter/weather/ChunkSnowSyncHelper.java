package com.mik.tempwinter.weather;

import com.mik.tempwinter.WinterConfig;
import com.mik.tempwinter.client.ShaderAndModCompat;
import com.mik.tempwinter.compat.SableCompat;
import com.mik.tempwinter.compat.SeasonCompat;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Seamless chunk snow and ice synchronization:
 * - Newly loaded Overworld chunks are queued in ChunkEvent.Load (never mutating blocks synchronously
 *   inside chunk load, avoiding neighbor-chunk deadlocks with mods like Sable).
 * - Queued chunks are processed on server ticks once all 8 neighbors are loaded, sorted closest to players.
 */
public final class ChunkSnowSyncHelper {
    private static final Set<Long> LOADED_OVERWORLD_CHUNKS = ConcurrentHashMap.newKeySet();
    private static final LinkedHashSet<Long> CATCHUP_QUEUE = new LinkedHashSet<>();

    private ChunkSnowSyncHelper() {
    }

    public static void reset() {
        LOADED_OVERWORLD_CHUNKS.clear();
        synchronized (CATCHUP_QUEUE) {
            CATCHUP_QUEUE.clear();
        }
    }

    public static void onChunkLoad(ServerLevel level, LevelChunk chunk) {
        if (!level.dimension().equals(net.minecraft.world.level.Level.OVERWORLD)) {
            return;
        }
        ChunkPos cpos = chunk.getPos();
        if (SableCompat.isSablePlotChunk(level, cpos)) {
            return;
        }
        long key = cpos.toLong();
        LOADED_OVERWORLD_CHUNKS.add(key);

        if (!WinterConfig.isEnabled() || !WinterConfig.PLACE_SNOW_BLOCKS.get() || RealWeatherService.isVanillaWeatherMode()) {
            return;
        }
        synchronized (CATCHUP_QUEUE) {
            CATCHUP_QUEUE.add(key);
        }
    }

    public static void onChunkUnload(ServerLevel level, ChunkPos pos) {
        if (!level.dimension().equals(net.minecraft.world.level.Level.OVERWORLD)) {
            return;
        }
        long key = pos.toLong();
        LOADED_OVERWORLD_CHUNKS.remove(key);
        synchronized (CATCHUP_QUEUE) {
            CATCHUP_QUEUE.remove(key);
        }
    }

    public static void enqueueAllLoadedForCatchup() {
        synchronized (CATCHUP_QUEUE) {
            CATCHUP_QUEUE.addAll(LOADED_OVERWORLD_CHUNKS);
        }
    }

    public static void tickCatchup(MinecraftServer server) {
        if (!WinterConfig.isEnabled()
                || !WinterConfig.PLACE_SNOW_BLOCKS.get()
                || RealWeatherService.isVanillaWeatherMode()
                || !RealWeatherService.hasCompletedFirstSync()) {
            return;
        }
        ServerLevel level = server.overworld();
        int budget = getCatchupBudget();
        for (int i = 0; i < budget; i++) {
            Long nextKey = pollClosestReadyChunkKey(level);
            if (nextKey == null) {
                return;
            }
            int cx = ChunkPos.getX(nextKey);
            int cz = ChunkPos.getZ(nextKey);
            LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
            if (chunk == null || SableCompat.isSablePlotChunk(level, chunk.getPos())) {
                continue;
            }
            syncChunkColumns(level, chunk, true);
        }
    }

    private static int getCatchupBudget() {
        synchronized (CATCHUP_QUEUE) {
            int size = CATCHUP_QUEUE.size();
            if (size <= 0) {
                return 0;
            }
            return size > 24 ? 2 : 1;
        }
    }

    private static boolean areNeighborsLoaded(ServerLevel level, int cx, int cz) {
        var source = level.getChunkSource();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (source.getChunkNow(cx + dx, cz + dz) == null) {
                    return false;
                }
            }
        }
        return true;
    }

    private static Long pollClosestReadyChunkKey(ServerLevel level) {
        synchronized (CATCHUP_QUEUE) {
            if (CATCHUP_QUEUE.isEmpty()) {
                return null;
            }
            if (level.players().isEmpty()) {
                Iterator<Long> it = CATCHUP_QUEUE.iterator();
                while (it.hasNext()) {
                    Long key = it.next();
                    int cx = ChunkPos.getX(key);
                    int cz = ChunkPos.getZ(key);
                    if (level.getChunkSource().getChunkNow(cx, cz) == null) {
                        it.remove();
                        continue;
                    }
                    if (areNeighborsLoaded(level, cx, cz)) {
                        it.remove();
                        return key;
                    }
                }
                return null;
            }
            Long bestKey = null;
            long bestDistSq = Long.MAX_VALUE;
            Iterator<Long> it = CATCHUP_QUEUE.iterator();
            while (it.hasNext()) {
                Long key = it.next();
                int cx = ChunkPos.getX(key);
                int cz = ChunkPos.getZ(key);
                if (level.getChunkSource().getChunkNow(cx, cz) == null) {
                    it.remove();
                    continue;
                }
                if (!areNeighborsLoaded(level, cx, cz)) {
                    continue;
                }
                for (ServerPlayer player : level.players()) {
                    int px = player.blockPosition().getX() >> 4;
                    int pz = player.blockPosition().getZ() >> 4;
                    long dx = cx - px;
                    long dz = cz - pz;
                    long distSq = dx * dx + dz * dz;
                    if (distSq < bestDistSq) {
                        bestDistSq = distSq;
                        bestKey = key;
                    }
                }
            }
            if (bestKey != null) {
                CATCHUP_QUEUE.remove(bestKey);
            }
            return bestKey;
        }
    }

    private static void syncChunkColumns(ServerLevel level, LevelChunk chunk, boolean sendToClient) {
        boolean needSnow = RealWeatherService.getSnowDepthTargetLayers(320) > 0;
        boolean needIce = RealWeatherService.canFreezeWater(320);
        boolean warmMelt = RealWeatherService.canMeltSnow();
        boolean offlineThaw = RealWeatherService.isOfflineThawActive();
        if (!needSnow && !needIce && !warmMelt && !offlineThaw) {
            return;
        }

        int minX = chunk.getPos().getMinBlockX();
        int minZ = chunk.getPos().getMinBlockZ();
        int minY = level.getMinBuildHeight();
        int maxY = level.getMaxBuildHeight() - 1;
        int maxBlocks = WinterConfig.MAX_SNOW_BLOCKS.get();
        int heatRadius = WinterConfig.HEAT_SOURCE_RADIUS.get();
        boolean heatMelts = WinterConfig.HEAT_MELTS_SNOW.get();
        boolean underTreeEnabled = WinterConfig.UNDER_TREE_SNOW.get();
        boolean winterActive = SeasonCompat.isServerWinterActive();
        long gameTime = level.getGameTime();

        for (int lx = 0; lx < 16; lx++) {
            int wx = minX + lx;
            for (int lz = 0; lz < 16; lz++) {
                int wz = minZ + lz;
                if (RealWeatherService.isColumnTrampled(wx, wz, gameTime)) {
                    continue;
                }
                int topY = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, lx, lz) + 1;
                if (topY <= minY + 1 || topY > maxY) {
                    continue;
                }
                BlockPos top = new BlockPos(wx, topY, wz);
                if (sendToClient && !level.canSeeSky(top)) {
                    continue;
                }
                if (chunk.isLightCorrect() && level.getBrightness(LightLayer.BLOCK, top) >= 10) {
                    continue;
                }

                BlockPos below = top.below();
                BlockState belowState = chunk.getBlockState(below);
                if (belowState.is(Blocks.WATER) && belowState.getFluidState().isSource()) {
                    if (needIce && RealWeatherService.canFreezeWater(topY)
                            && (!heatMelts || !hasHeatNearbySafe(level, chunk, top, heatRadius))) {
                        setBlockFast(level, chunk, below, Blocks.ICE.defaultBlockState(), sendToClient);
                    }
                    continue;
                }
                if (belowState.is(Blocks.ICE)) {
                    boolean thawIce = RealWeatherService.canMeltSnow(topY)
                            || (RealWeatherService.hasOfflineThawAt(topY) && RealWeatherService.getSnowDepthTargetLayers(topY) == 0);
                    if (thawIce || (heatMelts && hasHeatNearbySafe(level, chunk, top, heatRadius))) {
                        setBlockFast(level, chunk, below, Blocks.WATER.defaultBlockState(), sendToClient);
                    }
                    continue;
                }

                BlockState topState = chunk.getBlockState(top);
                if (topState.isAir() || topState.is(Blocks.SNOW)) {
                    syncLandSnowColumn(level, chunk, top, topState, below, maxBlocks, winterActive, heatMelts, heatRadius, sendToClient);
                }

                if (underTreeEnabled && needSnow) {
                    int underY = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, lx, lz) + 1;
                    if (underY > minY + 1 && underY < topY) {
                        BlockPos underTop = new BlockPos(wx, underY, wz);
                        int underTarget = RealWeatherService.getSnowDepthTargetLayers(underY);
                        if (underTarget > 0
                                && (winterActive || RealWeatherService.getEffectiveTempC(RealWeatherService.getCurrentTempC(), underY) <= WinterConfig.MELT_TEMPERATURE_C.get())
                                && (!chunk.isLightCorrect() || level.getBrightness(LightLayer.BLOCK, underTop) < 10)
                                && onlyLeavesAboveChunk(chunk, underTop, top)
                                && (!heatMelts || !hasHeatNearbySafe(level, chunk, underTop, heatRadius))
                                && hash01(wx * 19 + 5, wz * 23 - 11) < 0.55) {
                            BlockState atUnder = chunk.getBlockState(underTop);
                            if (atUnder.isAir() && Blocks.SNOW.defaultBlockState().canSurvive(level, underTop)) {
                                int layers = (underTarget >= 2 && hash01(wx * 7, wz * 13) < 0.45) ? 2 : 1;
                                setBlockFast(level, chunk, underTop, Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, layers), sendToClient);
                            }
                        }
                    }
                }
            }
        }
    }

    private static void syncLandSnowColumn(
            ServerLevel level,
            LevelChunk chunk,
            BlockPos top,
            BlockState topState,
            BlockPos below,
            int maxBlocks,
            boolean winterActive,
            boolean heatMelts,
            int heatRadius,
            boolean sendToClient
    ) {
        BlockPos cursor = topState.is(Blocks.SNOW) ? top : below;
        int snowBelow = 0;
        int existingLayers = 0;
        while (snowBelow <= maxBlocks && cursor.getY() > level.getMinBuildHeight()) {
            BlockState st = chunk.getBlockState(cursor);
            if (!st.is(Blocks.SNOW)) {
                break;
            }
            existingLayers += st.getValue(SnowLayerBlock.LAYERS);
            snowBelow++;
            cursor = cursor.below();
        }
        BlockPos groundPos = cursor;
        BlockState ground = chunk.getBlockState(groundPos);
        BlockPos baseSnowPos = groundPos.above();

        int capLayers = computeColumnCapLayersSafe(level, chunk, baseSnowPos, ground, maxBlocks, heatMelts, heatRadius);
        int worldY = baseSnowPos.getY();
        boolean canPlaceHere = RealWeatherService.getSnowDepthTargetLayers(worldY) > 0
                && (winterActive || RealWeatherService.getEffectiveTempC(RealWeatherService.getCurrentTempC(), worldY) <= WinterConfig.MELT_TEMPERATURE_C.get());

        if (canPlaceHere && capLayers > existingLayers) {
            setColumnSnowTotalLayers(level, chunk, groundPos, ground, capLayers, maxBlocks, sendToClient);
        } else if (existingLayers > 0) {
            boolean shouldTrim = RealWeatherService.canMeltSnow(worldY)
                    || RealWeatherService.hasOfflineThawAt(worldY)
                    || (heatMelts && hasHeatNearbySafe(level, chunk, top, heatRadius));
            if (shouldTrim) {
                int target = (heatMelts && hasHeatNearbySafe(level, chunk, top, heatRadius)) ? 0 : Math.min(capLayers, existingLayers);
                if (RealWeatherService.canMeltSnow(worldY) && RealWeatherService.getEffectiveTempC(RealWeatherService.getCurrentTempC(), worldY) > WinterConfig.MELT_TEMPERATURE_C.get() + 1.0) {
                    target = 0;
                }
                if (target < existingLayers) {
                    setColumnSnowTotalLayers(level, chunk, groundPos, ground, target, maxBlocks, sendToClient);
                }
            }
        }
    }

    private static void setColumnSnowTotalLayers(
            ServerLevel level,
            LevelChunk chunk,
            BlockPos groundPos,
            BlockState groundState,
            int targetLayers,
            int maxBlocks,
            boolean sendToClient
    ) {
        int placedBottomLayers = 0;
        for (int idx = 0; idx < maxBlocks; idx++) {
            BlockPos layerPos = groundPos.above(1 + idx);
            int desired = Math.max(0, Math.min(8, targetLayers - idx * 8));
            BlockState existing = chunk.getBlockState(layerPos);
            if (desired <= 0) {
                if (existing.is(Blocks.SNOW)) {
                    setBlockFast(level, chunk, layerPos, Blocks.AIR.defaultBlockState(), sendToClient);
                } else {
                    break;
                }
            } else {
                if (!existing.isAir() && !existing.is(Blocks.SNOW)) {
                    break;
                }
                BlockState desiredState = Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, desired);
                if (idx == 0 && existing.isAir() && !desiredState.canSurvive(level, layerPos)) {
                    break;
                }
                if (!existing.equals(desiredState)) {
                    setBlockFast(level, chunk, layerPos, desiredState, sendToClient);
                }
                if (idx == 0) {
                    placedBottomLayers = desired;
                }
            }
        }
        if (groundState.hasProperty(BlockStateProperties.SNOWY)) {
            boolean wantSnowy = placedBottomLayers > 0;
            if (groundState.getValue(BlockStateProperties.SNOWY) != wantSnowy) {
                setBlockFast(level, chunk, groundPos, groundState.setValue(BlockStateProperties.SNOWY, wantSnowy), sendToClient);
            }
        }
    }

    private static void setBlockFast(ServerLevel level, LevelChunk chunk, BlockPos pos, BlockState state, boolean sendToClient) {
        if (sendToClient) {
            level.setBlock(pos, state, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        } else {
            chunk.setBlockState(pos, state, false);
        }
    }

    public static int computeColumnCapLayers(ServerLevel self, BlockPos top, BlockState ground, int maxBlocks) {
        return computeColumnCapLayersInternal(self, null, top, ground, maxBlocks, WinterConfig.HEAT_MELTS_SNOW.get(), WinterConfig.HEAT_SOURCE_RADIUS.get(), true);
    }

    private static int computeColumnCapLayersSafe(
            ServerLevel self,
            LevelChunk chunk,
            BlockPos top,
            BlockState ground,
            int maxBlocks,
            boolean heatMelts,
            int heatRadius
    ) {
        return computeColumnCapLayersInternal(self, chunk, top, ground, maxBlocks, heatMelts, heatRadius, false);
    }

    private static int computeColumnCapLayersInternal(
            ServerLevel self,
            LevelChunk currentChunk,
            BlockPos top,
            BlockState ground,
            int maxBlocks,
            boolean heatMelts,
            int heatRadius,
            boolean allowUnloadNeighbors
    ) {
        var groundId = BuiltInRegistries.BLOCK.getKey(ground.getBlock());
        String fullGroundId = groundId.toString();
        String groundPath = groundId.getPath();
        if (ground.is(BlockTags.RAILS) || groundPath.contains("track")
                || (ShaderAndModCompat.hasImmersiveWeathering() && groundPath.contains("icicle"))) {
            return 0;
        }
        if (WinterConfig.PROTECT_CREATE_MACHINERY.get()) {
            for (String kw : WinterConfig.CUSTOM_PROTECTED_KEYWORDS.get()) {
                if (fullGroundId.equals(kw) || groundPath.contains(kw)) {
                    return 0;
                }
            }
        }
        if (heatMelts) {
            boolean hasHeat = allowUnloadNeighbors
                    ? HeatSourceHelper.hasHeatNearby(self, top, heatRadius)
                    : hasHeatNearbySafe(self, currentChunk, top, heatRadius);
            if (hasHeat) {
                return 0;
            }
        }
        double noise01 = localDriftNoise01(top.getX(), top.getZ());
        int fallbackDrift = WinterConfig.UNEVEN_DRIFTS.get()
                ? localDriftCapLayers(noise01, maxBlocks)
                : maxBlocks * 8;
        int wallBonus = 0;
        if (WinterConfig.WALL_DRIFT_BONUS.get()) {
            for (Direction dir : Direction.Plane.HORIZONTAL) {
                BlockPos adjPos = top.relative(dir);
                BlockState adj = allowUnloadNeighbors
                        ? self.getBlockState(adjPos)
                        : getBlockStateSafe(self, currentChunk, adjPos);
                if (adj != null && adj.isSolid() && !adj.is(Blocks.SNOW) && !adj.is(Blocks.SNOW_BLOCK) && !adj.is(BlockTags.DOORS)) {
                    wallBonus = 4;
                    break;
                }
            }
        }
        int worldY = allowUnloadNeighbors ? SableCompat.getEffectiveWorldY(self, top) : top.getY();
        int capLayers = RealWeatherService.getColumnSnowCapLayers(worldY, noise01, wallBonus, fallbackDrift);
        if (capLayers <= 0) {
            return 0;
        }
        if (WinterConfig.REDUCE_PATH_SNOW.get() && (ground.is(Blocks.DIRT_PATH)
                || ground.is(Blocks.GRAVEL)
                || ground.is(Blocks.COBBLESTONE)
                || ground.is(Blocks.STONE_BRICKS)
                || ground.is(Blocks.MOSSY_COBBLESTONE)
                || ground.is(Blocks.SMOOTH_STONE))) {
            return Math.min(capLayers, 3);
        }
        return capLayers;
    }

    private static BlockState getBlockStateSafe(ServerLevel level, LevelChunk currentChunk, BlockPos pos) {
        if (currentChunk != null && (pos.getX() >> 4) == currentChunk.getPos().x && (pos.getZ() >> 4) == currentChunk.getPos().z) {
            return currentChunk.getBlockState(pos);
        }
        return level.hasChunk(pos.getX() >> 4, pos.getZ() >> 4) ? level.getBlockState(pos) : null;
    }

    private static boolean hasHeatNearbySafe(ServerLevel level, LevelChunk currentChunk, BlockPos center, int radius) {
        int minCx = (center.getX() - radius) >> 4;
        int maxCx = (center.getX() + radius) >> 4;
        int minCz = (center.getZ() - radius) >> 4;
        int maxCz = (center.getZ() + radius) >> 4;
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                if ((currentChunk == null || cx != currentChunk.getPos().x || cz != currentChunk.getPos().z) && !level.hasChunk(cx, cz)) {
                    BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
                    for (int dx = -radius; dx <= radius; dx++) {
                        for (int dz = -radius; dz <= radius; dz++) {
                            for (int dy = -1; dy <= 2; dy++) {
                                cursor.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
                                BlockState st = getBlockStateSafe(level, currentChunk, cursor);
                                if (st != null && HeatSourceHelper.isHeatSource(level, cursor, st)) {
                                    return true;
                                }
                            }
                        }
                    }
                    return false;
                }
            }
        }
        return HeatSourceHelper.hasHeatNearby(level, center, radius);
    }

    public static boolean onlyLeavesAboveChunk(LevelChunk chunk, BlockPos underTop, BlockPos skyTop) {
        boolean foundLeaves = false;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        int maxY = Math.min(skyTop.getY(), underTop.getY() + 18);
        for (int y = underTop.getY(); y <= maxY; y++) {
            cursor.set(underTop.getX(), y, underTop.getZ());
            BlockState st = chunk.getBlockState(cursor);
            if (st.isAir() || st.is(Blocks.SNOW)) {
                continue;
            }
            if (st.is(BlockTags.LEAVES)) {
                foundLeaves = true;
                continue;
            }
            return false;
        }
        return foundLeaves;
    }

    public static double localDriftNoise01(int x, int z) {
        double broad = smoothNoise(x / 8.0, z / 8.0);
        double medium = smoothNoise(x / 3.5 + 31.7, z / 3.5 - 19.3);
        double fine = hash01(x, z);
        return Math.max(0.0, Math.min(1.0, broad * 0.70 + medium * 0.22 + fine * 0.08));
    }

    private static int localDriftCapLayers(double t, int maxBlocks) {
        int maxLayers = maxBlocks * 8;
        int minLayers = Math.min(maxLayers, Math.max(3, maxLayers / 6));
        return minLayers + (int) Math.round(t * (maxLayers - minLayers));
    }

    private static double smoothNoise(double x, double z) {
        int xi = (int) Math.floor(x);
        int zi = (int) Math.floor(z);
        double fx = x - xi;
        double fz = z - zi;
        fx = fx * fx * (3.0 - 2.0 * fx);
        fz = fz * fz * (3.0 - 2.0 * fz);
        double a = hash01(xi, zi);
        double b = hash01(xi + 1, zi);
        double c = hash01(xi, zi + 1);
        double d = hash01(xi + 1, zi + 1);
        double ab = a + (b - a) * fx;
        double cd = c + (d - c) * fx;
        return ab + (cd - ab) * fz;
    }

    public static double hash01(int x, int z) {
        long h = x * 341873128712L + z * 132897987541L;
        h = (h ^ (h >>> 33)) * 0xff51afd7ed558ccdL;
        h = (h ^ (h >>> 33)) * 0xc4ceb9fe1a85ec53L;
        h = h ^ (h >>> 33);
        return ((h >>> 11) & 0x1FFFFFL) / (double) 0x200000L;
    }
}
