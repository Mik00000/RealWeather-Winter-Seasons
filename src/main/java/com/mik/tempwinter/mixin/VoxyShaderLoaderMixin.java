package com.mik.tempwinter.mixin;

import com.mik.tempwinter.compat.voxy.VoxyShaderHelper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Optional mixin for Voxy 0.2.x (Fabric & NeoForge Connector ports).
 * Injects winter snow and ice GLSL logic into Voxy's LOD vertex and fragment shaders when loaded.
 */
@Pseudo
@Mixin(targets = "me.cortex.voxy.client.core.gl.shader.ShaderLoader", remap = false)
public class VoxyShaderLoaderMixin {
    @Inject(method = "parse", at = @At("RETURN"), cancellable = true, remap = false, require = 0)
    private static void tempwinter$patchVoxyShader(String path, CallbackInfoReturnable<String> cir) {
        String original = cir.getReturnValue();
        String patched = VoxyShaderHelper.patchShaderSource(path, original);
        if (patched != null && !patched.equals(original)) {
            cir.setReturnValue(patched);
        }
    }
}
