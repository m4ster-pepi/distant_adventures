package turniplabs.distantadventures.lod.stylized;

import net.minecraft.client.render.shader.Shader;
import net.minecraft.client.render.shader.ShaderProvider;
import net.minecraft.client.render.uniform.UniformBlock;
import net.minecraft.client.render.uniform.UniformBlockManager;
import org.lwjgl.opengl.GL41;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * OpenGL 4.1 Core Profile shader for Distant Biome Night Auroras (Issue 23).
 *
 * <p>Renders continuous, meandering, GPU-animated aurora curtains suspended in the upper night sky
 * over distant cold biomes across the observable LOD horizon:</p>
 * <ul>
 *   <li>Uses BTA's own {@code /assets/minecraft/textures/environment/aurora.png} on {@code GL_TEXTURE0}
 *       for authentic vertical curtain striations, bright lower hem, soft upper wisps, and automatic
 *       resource-pack compatibility (without mutating texture wrap parameters).</li>
 *   <li>Replicates BTA {@code AuroraProvider}'s signature emerald-green, cyan-teal, and upper
 *       violet-magenta palette smoothly in world space.</li>
 *   <li>Applies continuous world-space horizontal sway &amp; height undulation on the GPU so
 *       Marching-Squares ribbon segments stay 100% crack-free with zero per-tick CPU rebuilds.</li>
 *   <li>Cross-fades smoothly past vanilla {@code RenderGlobal.renderAurora}'s radius when standing in
 *       a cold biome, and brings distant auroras right up to the vanilla horizon when looking at a
 *       distant snowy biome from warmer terrain.</li>
 * </ul>
 */
public class DistantAuroraLodShader extends Shader {
    private static final Logger LOGGER = LoggerFactory.getLogger("DistantAdventures");
    private static DistantAuroraLodShader INSTANCE = null;

    /** Compact 20-byte vertex layout: vec3 aPos (wx, vFrac, wz) + vec2 aMeta (coldWeight, layerPhase). */
    public static final int VERTEX_STRIDE = 20;

    private static final String VSH_SOURCE =
            "#version 410 core\n" +
            "layout (location = 0) in vec3 aPos;\n" +   // x: wx, y: vFrac (0=top .. 1=bottom), z: wz
            "layout (location = 1) in vec2 aMeta;\n" +  // x: smoothed coldWeight [0..1], y: layerPhase
            "\n" +
            "out vec2 vWorldXZ;\n" +
            "out float vTexV;\n" +
            "out float vColdWeight;\n" +
            "out float vPhase;\n" +
            "out float vHorizDist;\n" +
            "\n" +
            "uniform mat4 model;\n" +
            "uniform float uBaseTopY;\n" +
            "uniform float uCurtainHeight;\n" +
            "uniform float uTime;\n" +
            "\n" +
            "layout (std140) uniform Matrices {\n" +
            "    mat4 projection;\n" +
            "    mat4 projectionInv;\n" +
            "    mat4 view;\n" +
            "    mat4 viewInv;\n" +
            "} matrices;\n" +
            "\n" +
            "void main() {\n" +
            "    float phase = aMeta.y;\n" +
            "    // Continuous world-space billowing sway (identical on shared segment endpoints -> ZERO cracks!)\n" +
            "    vec2 sway = vec2(\n" +
            "        sin(aPos.z * 0.0055 + uTime * 0.14 + phase * 3.1) * 26.0 + cos(aPos.x * 0.0110 - uTime * 0.21) * 10.0,\n" +
            "        cos(aPos.x * 0.0055 - uTime * 0.12 + phase * 2.3) * 26.0 + sin(aPos.z * 0.0110 + uTime * 0.18) * 10.0\n" +
            "    );\n" +
            "    float drape = (1.0 - aPos.y) * 1.35 + 0.65;\n" +
            "    vec2 wxz = aPos.xz + sway * drape;\n" +
            "\n" +
            "    vec4 baseEye = model * vec4(wxz.x, uBaseTopY, wxz.y, 1.0);\n" +
            "    float horizDist = length(baseEye.xz);\n" +
            "\n" +
            "    // Undulating curtain altitude matching BTA AuroraProvider (+ gentle far-horizon vertical stretch)\n" +
            "    float yWave = sin(wxz.x * 0.0065 + uTime * 0.11 + phase * 1.9) * 18.0\n" +
            "                + cos(wxz.y * 0.0075 - uTime * 0.09 + phase * 2.7) * 14.0;\n" +
            "    float farStretch = smoothstep(700.0, 3400.0, horizDist) * 115.0;\n" +
            "    float yBottom = uBaseTopY - uCurtainHeight + yWave;\n" +
            "    float yTop    = uBaseTopY + farStretch + yWave;\n" +
            "    float worldY  = mix(yTop, yBottom, aPos.y);\n" +
            "\n" +
            "    vec4 eyePos = model * vec4(wxz.x, worldY, wxz.y, 1.0);\n" +
            "    gl_Position = matrices.projection * matrices.view * eyePos;\n" +
            "\n" +
            "    vWorldXZ = wxz;\n" +
            "    vTexV = aPos.y;\n" +
            "    vColdWeight = aMeta.x;\n" +
            "    vPhase = phase;\n" +
            "    vHorizDist = horizDist;\n" +
            "}\n";

    private static final String FSH_SOURCE =
            "#version 410 core\n" +
            "out vec4 FragColor;\n" +
            "\n" +
            "in vec2 vWorldXZ;\n" +
            "in float vTexV;\n" +
            "in float vColdWeight;\n" +
            "in float vPhase;\n" +
            "in float vHorizDist;\n" +
            "\n" +
            "uniform sampler2D uAuroraTex;\n" +
            "uniform float uTime;\n" +
            "uniform float uAuroraIntensity;\n" +
            "uniform float uInnerFadeStart;\n" +
            "uniform float uInnerFadeEnd;\n" +
            "uniform float uOuterFadeStart;\n" +
            "uniform float uOuterFadeEnd;\n" +
            "\n" +
            "float hash21(vec2 p) {\n" +
            "    vec3 p3 = fract(vec3(p.xyx) * 0.1031);\n" +
            "    p3 += dot(p3, p3.yzx + 33.33);\n" +
            "    return fract((p3.x + p3.y) * p3.z);\n" +
            "}\n" +
            "\n" +
            "float valueNoise2D(vec2 p) {\n" +
            "    vec2 i = floor(p);\n" +
            "    vec2 f = fract(p);\n" +
            "    f = f * f * (3.0 - 2.0 * f);\n" +
            "    float a = hash21(i);\n" +
            "    float b = hash21(i + vec2(1.0, 0.0));\n" +
            "    float c = hash21(i + vec2(0.0, 1.0));\n" +
            "    float d = hash21(i + vec2(1.0, 1.0));\n" +
            "    return mix(mix(a, b, f.x), mix(c, d, f.x), f.y);\n" +
            "}\n" +
            "\n" +
            "void main() {\n" +
            "    float innerFade = smoothstep(uInnerFadeStart, uInnerFadeEnd, vHorizDist);\n" +
            "    float outerFade = 1.0 - smoothstep(uOuterFadeStart, uOuterFadeEnd, vHorizDist);\n" +
            "    float distFade = innerFade * outerFade;\n" +
            "    if (distFade <= 0.003 || vColdWeight <= 0.005) {\n" +
            "        discard;\n" +
            "    }\n" +
            "\n" +
            "    // Continuous world-space curtain ray coordinates (ZERO UV seams across ribbon joints!)\n" +
            "    float warp = valueNoise2D(vWorldXZ * 0.0045 + vec2(uTime * 0.025, -uTime * 0.018)) * 2.4;\n" +
            "    float rayCoord1 = (vWorldXZ.x * 0.78 + vWorldXZ.y * 0.62) * 0.024 + warp + uTime * 0.065 + vPhase * 1.7;\n" +
            "    float rayCoord2 = (vWorldXZ.x * -0.58 + vWorldXZ.y * 0.81) * 0.036 - warp * 0.7 - uTime * 0.048 + vPhase * 2.9;\n" +
            "\n" +
            "    // Manual fract(u) + clamp(v) avoids mutating BTA's shared aurora.png wrap parameters\n" +
            "    float u1 = fract(rayCoord1);\n" +
            "    float u2 = fract(rayCoord2);\n" +
            "    float tv = clamp(vTexV, 0.002, 0.998);\n" +
            "    vec4 tex1 = texture(uAuroraTex, vec2(u1, tv));\n" +
            "    vec4 tex2 = texture(uAuroraTex, vec2(u2, clamp(tv * 0.97 + 0.015, 0.002, 0.998)));\n" +
            "\n" +
            "    float shimmer = 0.72 + 0.28 * sin(rayCoord1 * 2.1 - uTime * 0.55 + vPhase * 4.0);\n" +
            "    float texAlpha = clamp(tex1.a * 0.85 + tex2.a * 0.50, 0.0, 1.0) * shimmer;\n" +
            "    if (texAlpha <= 0.003) {\n" +
            "        discard;\n" +
            "    }\n" +
            "    vec3 texRgb = mix(tex1.rgb, tex2.rgb, 0.35);\n" +
            "\n" +
            "    // Authentic BTA AuroraProvider color palette: emerald green, cyan-teal, and upper violet-magenta\n" +
            "    vec2 colP = vWorldXZ * 0.0020 + vec2(uTime * 0.008, -uTime * 0.006);\n" +
            "    float nColorA = valueNoise2D(colP + vec2(17.3, 41.9));\n" +
            "    float nColorB = valueNoise2D(colP * 1.9 + vec2(83.1, 11.7));\n" +
            "    float redOff = clamp((nColorA - 0.32) * 1.35, 0.0, 0.78) + clamp((nColorB - 0.55) * 0.65, 0.0, 0.22);\n" +
            "    float upperViolet = smoothstep(0.88, 0.52, tv) * 0.32;\n" +
            "    float rCol = clamp(redOff + upperViolet * (0.4 + 0.6 * nColorA), 0.0, 0.95);\n" +
            "    float gCol = clamp(1.0 + (nColorA - 0.5) * 0.45 - clamp((nColorB - 0.45) * 0.85, 0.0, 0.45), 0.42, 1.0);\n" +
            "    float bCol = clamp(0.498 + clamp((nColorB - 0.25) * 0.42, 0.0, 0.28) + upperViolet * 0.25, 0.45, 0.92);\n" +
            "    vec3 auroraRgb = vec3(rCol, gCol, bCol) * texRgb;\n" +
            "\n" +
            "    float coldCurve = smoothstep(0.0, 1.0, vColdWeight);\n" +
            "    float alpha = texAlpha * coldCurve * distFade * uAuroraIntensity;\n" +
            "    if (alpha <= 0.003) {\n" +
            "        discard;\n" +
            "    }\n" +
            "    FragColor = vec4(auroraRgb, alpha);\n" +
            "}\n";

    public static synchronized DistantAuroraLodShader getInstance() {
        if (INSTANCE == null) {
            try {
                DistantAuroraLodShader shader = new DistantAuroraLodShader();
                ShaderProvider provider = path -> {
                    if (path.endsWith(".vsh")) return VSH_SOURCE;
                    if (path.endsWith(".fsh")) return FSH_SOURCE;
                    return null;
                };
                shader.compile(provider, "distant_aurora_lod");
                if (shader.isEnabled()) {
                    for (UniformBlock<?> block : UniformBlockManager.nameToBlockMap.values()) {
                        int blockIdx = shader.getUniformBlock(block.name);
                        if (blockIdx != -1) {
                            GL41.glUniformBlockBinding(shader.id(), blockIdx, block.index);
                        }
                    }
                    INSTANCE = shader;
                    LOGGER.info("Distant Adventures: Compiled DistantAuroraLodShader (Distant Biome Night Auroras).");
                } else {
                    LOGGER.warn("Distant Adventures: Failed to compile DistantAuroraLodShader.");
                }
            } catch (Throwable t) {
                LOGGER.error("Distant Adventures: Exception compiling DistantAuroraLodShader", t);
            }
        }
        return INSTANCE;
    }
}
