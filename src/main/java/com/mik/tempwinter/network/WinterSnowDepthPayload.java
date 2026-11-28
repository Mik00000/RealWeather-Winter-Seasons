package com.mik.tempwinter.network;

import com.mik.tempwinter.TempWinterMod;
import com.mik.tempwinter.weather.ClientWeatherState;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.network.handling.IPayloadContext;

/**
 * Optional clientbound payload syncing ground snow depth (meters) for Distant Horizons LOD rendering.
 */
public record WinterSnowDepthPayload(double snowDepthM) implements CustomPacketPayload {
    public static final Type<WinterSnowDepthPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(TempWinterMod.MODID, "snow_depth_sync"));

    public static final StreamCodec<ByteBuf, WinterSnowDepthPayload> STREAM_CODEC = StreamCodec.composite(
            ByteBufCodecs.DOUBLE, WinterSnowDepthPayload::snowDepthM,
            WinterSnowDepthPayload::new
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void handleClient(WinterSnowDepthPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> ClientWeatherState.updateSnowDepth(payload.snowDepthM()));
    }
}
