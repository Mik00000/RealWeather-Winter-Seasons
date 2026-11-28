package com.mik.tempwinter.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.mik.tempwinter.compat.voxy.VoxyShaderHelper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Optional mixin for Voxy 0.2.x (Fabric & NeoForge Connector ports).
 * Appends real-weather parameters into trailing unused bytes of SceneUniform (1024B UBO).
 */
@Pseudo
@Mixin(targets = "me.cortex.voxy.client.core.rendering.section.backend.mdic.MDICSectionRenderer", remap = false)
public class VoxySectionRendererMixin {
    @ModifyExpressionValue(
            method = "uploadUniformBuffer",
            at = @At(
                    value = "INVOKE",
                    target = "Lme/cortex/voxy/client/core/rendering/util/UploadStream;upload(Lme/cortex/voxy/client/core/gl/GlBuffer;JJ)J"
            ),
            remap = false,
            require = 0
    )
    private long tempwinter$writeWeatherUniforms(long baseAddr) {
        VoxyShaderHelper.writeSceneUniforms(baseAddr);
        return baseAddr;
    }
}
