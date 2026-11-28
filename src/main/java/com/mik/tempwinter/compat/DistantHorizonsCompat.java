package com.mik.tempwinter.compat;

import com.mik.tempwinter.WinterConfig;
import com.mik.tempwinter.compat.dh.DistantHorizonsBridge;
import net.minecraft.client.Minecraft;
import net.neoforged.fml.ModList;

/**
 * Optional compatibility facade for Distant Horizons (isolated so DH classes only load when DH is installed).
 */
public final class DistantHorizonsCompat {
    private static final boolean DH_LOADED = ModList.get().isLoaded("distanthorizons");

    private DistantHorizonsCompat() {
    }

    public static boolean isAvailable() {
        return DH_LOADED;
    }

    public static void registerClient() {
        if (DH_LOADED) {
            DistantHorizonsBridge.registerClient();
        }
    }

    public static void tickClient(Minecraft mc) {
        if (DH_LOADED && WinterConfig.isLoaded()) {
            DistantHorizonsBridge.tickClient(mc);
        }
    }

    public static void resetClientState() {
        if (DH_LOADED) {
            DistantHorizonsBridge.resetClientState();
        }
    }

    public static void requestImmediateRefresh() {
        if (DH_LOADED) {
            DistantHorizonsBridge.requestImmediateRefresh();
        }
    }
}
