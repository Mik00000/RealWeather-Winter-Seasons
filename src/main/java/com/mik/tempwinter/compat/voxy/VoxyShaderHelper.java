package com.mik.tempwinter.compat.voxy;

import com.mik.tempwinter.WinterConfig;
import com.mik.tempwinter.weather.ClientWeatherState;
import com.mik.tempwinter.weather.RealWeatherService;
import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;

/**
 * Loader-neutral GLSL shader patcher and SceneUniform writer for Voxy 0.2.x (Fabric & NeoForge ports).
 * Uses unused padding bytes (offsets 96..127) in Voxy's 1024-byte SceneUniform UBO to dynamically render
 * ice on open water and snow on sky-exposed terrain in real time without mutating Voxy's disk cache.
 */
public final class VoxyShaderHelper {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String VERT_PATH = "voxy:lod/gl46/quads3.vert";
    private static final String FRAG_PATH = "voxy:lod/gl46/quads.frag";

    private static boolean loggedVertPatch = false;
    private static boolean loggedFragPatch = false;

    private VoxyShaderHelper() {
    }

    public static String patchShaderSource(String shaderPath, String source) {
        if (source == null || shaderPath == null) {
            return source;
        }
        if (shaderPath.equals(VERT_PATH)) {
            return patchVertexShader(source);
        }
        if (shaderPath.equals(FRAG_PATH)) {
            return patchFragmentShader(source);
        }
        return source;
    }

    public static void writeSceneUniforms(long baseAddr) {
        if (baseAddr == 0L || !WinterConfig.isLoaded()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            clearWeatherUniforms(baseAddr);
            return;
        }

        boolean realWeatherEnabled = WinterConfig.REAL_WEATHER_ENABLED.get();
        boolean vanillaMode = realWeatherEnabled && ClientWeatherState.isExplicitlyDisabled();
        boolean enabled = WinterConfig.isEnabled()
                && WinterConfig.VOXY_INTEGRATION.get()
                && ClientWeatherState.isInOverworld()
                && !vanillaMode;

        if (!enabled) {
            clearWeatherUniforms(baseAddr);
            return;
        }

        boolean hasSpServer = mc.hasSingleplayerServer();
        double baseTempC = ClientWeatherState.hasReceivedSync()
                ? ClientWeatherState.getTempC()
                : (hasSpServer ? RealWeatherService.getCurrentTempC() : -1.0);
        boolean activelySnowing = ClientWeatherState.hasReceivedSync()
                ? (!ClientWeatherState.isRain() && ClientWeatherState.isActive() && ClientWeatherState.getIntensity() > 0.15F)
                : (hasSpServer && RealWeatherService.getIntensity() > 0.15F && !RealWeatherService.shouldUseRain());
        boolean winterSeason = !ClientWeatherState.hasReceivedSync() || ClientWeatherState.isWinterSeasonActive();
        boolean hasSnowSync = ClientWeatherState.hasSnowDepthSync() || hasSpServer;
        double snowDepthM = ClientWeatherState.hasSnowDepthSync()
                ? ClientWeatherState.getSnowDepthMeters()
                : (hasSpServer ? RealWeatherService.getSnowDepthMeters() : 0.0);
        double freezeTempC = WinterConfig.FREEZE_TEMPERATURE_C.get();
        double meltTempC = WinterConfig.MELT_TEMPERATURE_C.get();

        if (!hasSnowSync && winterSeason && baseTempC <= freezeTempC) {
            snowDepthM = Math.max(snowDepthM, 0.08);
        }

        // Byte offset 96 (aligned to 16B after std140 vec3 cameraSubPos at 80..91): rwWeatherParams
        MemoryUtil.memPutFloat(baseAddr + 96L, 1.0F);
        MemoryUtil.memPutFloat(baseAddr + 100L, WinterConfig.PLACE_SNOW_BLOCKS.get() ? 1.0F : 0.0F);
        MemoryUtil.memPutFloat(baseAddr + 104L, (float) snowDepthM);
        MemoryUtil.memPutFloat(baseAddr + 108L, activelySnowing ? 1.0F : 0.0F);

        // Byte offset 112: rwExtraParams
        MemoryUtil.memPutFloat(baseAddr + 112L, (float) baseTempC);
        MemoryUtil.memPutFloat(baseAddr + 116L, (float) freezeTempC);
        MemoryUtil.memPutFloat(baseAddr + 120L, (float) meltTempC);
        MemoryUtil.memPutFloat(baseAddr + 124L, WinterConfig.ALTITUDE_COLD_ENABLED.get() ? 1.0F : 0.0F);
    }

    private static void clearWeatherUniforms(long baseAddr) {
        MemoryUtil.memPutFloat(baseAddr + 96L, 0.0F);
        MemoryUtil.memPutFloat(baseAddr + 100L, 0.0F);
        MemoryUtil.memPutFloat(baseAddr + 104L, 0.0F);
        MemoryUtil.memPutFloat(baseAddr + 108L, 0.0F);
        MemoryUtil.memPutFloat(baseAddr + 112L, 0.0F);
        MemoryUtil.memPutFloat(baseAddr + 116L, 0.0F);
        MemoryUtil.memPutFloat(baseAddr + 120L, 0.0F);
        MemoryUtil.memPutFloat(baseAddr + 124L, 0.0F);
    }

    private static String patchSceneUniform(String src) {
        String anchor = "vec3 cameraSubPos;";
        int idx = src.indexOf(anchor);
        if (idx < 0) {
            return null;
        }
        return src.substring(0, idx + anchor.length())
                + "\n    vec4 rwWeatherParams;\n    vec4 rwExtraParams;"
                + src.substring(idx + anchor.length());
    }

    private static String patchVertexShader(String source) {
        String s = patchSceneUniform(source);
        if (s == null) {
            LOGGER.warn("[RealWeather] Could not locate SceneUniform anchor in Voxy vertex shader; skipping patch.");
            return source;
        }

        String outAnchor = "layout(location = 0) out flat uvec4 interData;";
        int outIdx = s.indexOf(outAnchor);
        if (outIdx < 0) {
            LOGGER.warn("[RealWeather] Could not locate interData output in Voxy vertex shader; skipping patch.");
            return source;
        }
        s = s.substring(0, outIdx + outAnchor.length())
                + "\nlayout(location = 2) out vec3 rwWorldPos;\nlayout(location = 3) out flat uint rwLightByte;"
                + s.substring(outIdx + outAnchor.length());

        String assignAnchor = "interData = quad.attributeData;";
        int assignIdx = s.indexOf(assignAnchor);
        if (assignIdx < 0) {
            LOGGER.warn("[RealWeather] Could not locate interData assignment in Voxy vertex shader; skipping patch.");
            return source;
        }
        s = s.substring(0, assignIdx + assignAnchor.length())
                + "\n    vec2 rwCornerMask = vec2((cornerId >> 1u) & 1u, cornerId & 1u) * quad.lodScale;"
                + "\n    rwWorldPos = quad.basePoint + swizzelDataAxis(quad.axis, vec3(quad.quadSizeAddin * rwCornerMask, 0.0)) + vec3(baseSectionPos << 5);"
                + "\n    rwLightByte = extractLightId(quadData[uint(gl_VertexID) >> 2]);"
                + s.substring(assignIdx + assignAnchor.length());

        if (!loggedVertPatch) {
            loggedVertPatch = true;
            LOGGER.info("[RealWeather] Patched Voxy vertex shader (quads3.vert) for live winter LODs.");
        }
        return s;
    }

    private static String patchFragmentShader(String source) {
        String s = patchSceneUniform(source);
        if (s == null) {
            LOGGER.warn("[RealWeather] Could not locate SceneUniform anchor in Voxy fragment shader; skipping patch.");
            return source;
        }

        String inAnchor = "layout(location = 0) in flat uvec4 interData;";
        int inIdx = s.indexOf(inAnchor);
        if (inIdx < 0) {
            LOGGER.warn("[RealWeather] Could not locate interData input in Voxy fragment shader; skipping patch.");
            return source;
        }
        s = s.substring(0, inIdx + inAnchor.length())
                + "\nlayout(location = 2) in vec3 rwWorldPos;\nlayout(location = 3) in flat uint rwLightByte;"
                + s.substring(inIdx + inAnchor.length());

        String mainAnchor = "void main() {";
        int mainIdx = s.indexOf(mainAnchor);
        if (mainIdx < 0) {
            LOGGER.warn("[RealWeather] Could not locate main() in Voxy fragment shader; skipping patch.");
            return source;
        }
        String helpers = """
                float rwHash01(vec2 p) {
                    vec2 c = floor(p);
                    return fract(sin(dot(c, vec2(127.1, 311.7))) * 43758.5453123);
                }

                float rwLayersToSnowCover(float layers) {
                    if (layers < 0.15) return 0.0;
                    if (layers >= 2.0) return 0.94;
                    return 0.35 + 0.59 * ((layers - 0.15) / 1.85);
                }

                float rwComputeSnowCover(float worldY, float effTemp) {
                    if (effTemp > rwExtraParams.z + 1.0) return 0.0;
                    float depthM = rwWeatherParams.z;
                    float layers = depthM * 26.0;
                    if (rwExtraParams.w > 0.5 && worldY > 120.0 && depthM >= 0.005) {
                        layers += ((worldY - 120.0) / 32.0) * 0.5;
                    }
                    if (rwWeatherParams.w > 0.5 && effTemp <= rwExtraParams.y && layers < 2.0) {
                        layers = 2.0;
                    }
                    return rwLayersToSnowCover(layers);
                }

                """;
        s = s.substring(0, mainIdx) + helpers + s.substring(mainIdx);

        String normalOutAnchor = "outColour = colour;";
        int normalOutIdx = s.indexOf(normalOutAnchor);
        if (normalOutIdx < 0) {
            LOGGER.warn("[RealWeather] Could not locate normal outColour in Voxy fragment shader; skipping patch.");
            return source;
        }
        String normalPatch = """
                if (rwWeatherParams.x > 0.5) {
                    uint rwFace = getFace();
                    if (rwFace == 1u) {
                        uint rwSky = rwLightByte & 0x0Fu;
                        uint rwBlk = (rwLightByte >> 4u) & 0x0Fu;
                        if (rwSky >= 11u && rwBlk <= 8u) {
                            float rwY = rwWorldPos.y;
                            float rwEffTemp = rwExtraParams.x;
                            if (rwExtraParams.w > 0.5 && rwY > 120.0) {
                                rwEffTemp -= (rwY - 120.0) / 16.0;
                            }
                            vec3 rwLit = uint2vec4RGBA(interData.y).rgb;
                            #ifdef TRANSLUCENT
                            if (tintingState() != 0u && rwY >= 48.0 && rwWeatherParams.y > 0.5 && rwEffTemp <= rwExtraParams.y) {
                                float h = rwHash01(rwWorldPos.xz);
                                vec3 iceCol = mix(vec3(0.56, 0.72, 0.90), vec3(0.66, 0.81, 0.96), h);
                                colour = vec4(iceCol * rwLit, 0.96);
                            }
                            #else
                            if (rwWeatherParams.y > 0.5 && (rwY >= 54.0 || useDiscard())) {
                                float snowCover = rwComputeSnowCover(rwY, rwEffTemp);
                                if (snowCover > 0.01) {
                                    float v = rwHash01(useDiscard() ? (rwWorldPos.xz * 0.5) : rwWorldPos.xz);
                                    float blend = useDiscard()
                                            ? (snowCover * (0.58 + 0.34 * v))
                                            : min(1.0, snowCover * (0.86 + 0.14 * v));
                                    float shade = (rwHash01(rwWorldPos.xz + vec2(19.0, 37.0)) - 0.5) * 0.03;
                                    vec3 snowAlbedo = clamp(vec3(0.935, 0.955, 0.975) + shade, 0.0, 1.0);
                                    colour.rgb = mix(colour.rgb, snowAlbedo * rwLit, blend);
                                }
                            }
                            #endif
                        }
                    }
                }
                """;
        s = s.substring(0, normalOutIdx) + normalPatch + s.substring(normalOutIdx);

        String irisAnchor = "voxy_emitFragment(VoxyFragmentParameters(";
        int irisIdx = s.indexOf(irisAnchor);
        if (irisIdx >= 0) {
            String irisPatch = """
                    if (rwWeatherParams.x > 0.5 && getFace() == 1u) {
                        uint rwSky = rwLightByte & 0x0Fu;
                        uint rwBlk = (rwLightByte >> 4u) & 0x0Fu;
                        if (rwSky >= 11u && rwBlk <= 8u) {
                            float rwY = rwWorldPos.y;
                            float rwEffTemp = rwExtraParams.x;
                            if (rwExtraParams.w > 0.5 && rwY > 120.0) {
                                rwEffTemp -= (rwY - 120.0) / 16.0;
                            }
                            #ifdef TRANSLUCENT
                            if (tintingFunction != 0u && rwY >= 48.0 && rwWeatherParams.y > 0.5 && rwEffTemp <= rwExtraParams.y) {
                                float h = rwHash01(rwWorldPos.xz);
                                vec3 iceCol = mix(vec3(0.56, 0.72, 0.90), vec3(0.66, 0.81, 0.96), h);
                                colour = vec4(iceCol, 0.96);
                                tint = vec4(1.0);
                            }
                            #else
                            if (rwWeatherParams.y > 0.5 && (rwY >= 54.0 || useDiscard())) {
                                float snowCover = rwComputeSnowCover(rwY, rwEffTemp);
                                if (snowCover > 0.01) {
                                    float v = rwHash01(useDiscard() ? (rwWorldPos.xz * 0.5) : rwWorldPos.xz);
                                    float blend = useDiscard()
                                            ? (snowCover * (0.58 + 0.34 * v))
                                            : min(1.0, snowCover * (0.86 + 0.14 * v));
                                    float shade = (rwHash01(rwWorldPos.xz + vec2(19.0, 37.0)) - 0.5) * 0.03;
                                    vec3 snowAlbedo = clamp(vec3(0.935, 0.955, 0.975) + shade, 0.0, 1.0);
                                    colour.rgb = mix(colour.rgb * tint.rgb, snowAlbedo, blend);
                                    tint = vec4(1.0);
                                }
                            }
                            #endif
                        }
                    }
                    """;
            s = s.substring(0, irisIdx) + irisPatch + s.substring(irisIdx);
        }

        if (!loggedFragPatch) {
            loggedFragPatch = true;
            LOGGER.info("[RealWeather] Patched Voxy fragment shader (quads.frag) for live winter LODs.");
        }
        return s;
    }
}
