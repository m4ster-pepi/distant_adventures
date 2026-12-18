package turniplabs.distantadventures.lod.stylized;

import net.minecraft.client.render.shader.Shader;
import net.minecraft.client.render.shader.ShaderProvider;
import net.minecraft.client.render.texture.stitcher.TextureRegistry;
import net.minecraft.client.render.uniform.UniformBlock;
import net.minecraft.client.render.uniform.UniformBlockManager;
import net.minecraft.core.block.Blocks;
import org.lwjgl.opengl.GL41;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * OpenGL 4.1 Core Profile shader for World-Anchored CDLOD Geomorphing Low-Poly Horizon LODs.
 *
 * Features:
 * - Continuous GPU Vertex Geomorphing (CDLOD): every odd vertex smoothly morphs between its fine
 *   terrain height (aPosCoarse.y) and its exact parent coarse edge/diagonal midpoint (aPosCoarse.w)
 *   across [uMorphStart .. uMorphEnd], with an ironclad per-edge coarse-neighbor bitmask lock
 *   (uEdgeCoarseMask) guaranteeing ZERO holes, ZERO T-junctions, and ZERO snapping as individual
 *   world-space sections progressively subdivide on approach!
 * - Tight Synchronized Dive-and-Rise Animation (matching Multiplane <-> Voxel): samples the 32x32
 *   GL_R8 uVoxelReadyTex right inside the VERTEX SHADER so Low-Poly terrain smoothly dives into the
 *   sea at the exact same moment the matching Voxel LOD region rises out of the sea (ZERO noisy dither!),
 *   while staying 100% solid wherever Voxel LOD regions haven't loaded yet!
 * - 100% Texture-Pack Dependent 5-Material Edge-Free Rugged Transitions (Grass, Snow, Sand, Stone,
 *   Scorched Earth) with pure BTA biome grass coloring and smooth shared vertex normals.
 * - Coherent 3D eye-space fog (0.0 -> 1.0) matching vanilla BTA, Voxel LODs, Ocean LODs, and Multiplanes.
 */
public class LowPolyTriangleLodShader extends Shader {
    private static final Logger LOGGER = LoggerFactory.getLogger("DistantAdventures");
    private static LowPolyTriangleLodShader INSTANCE = null;

    private float[] cachedGrassBounds = null;
    private float[] cachedSnowBounds = null;
    private float[] cachedSandBounds = null;
    private float[] cachedStoneBounds = null;
    private float[] cachedScorchedBounds = null;
    private int lastAtlasGen = -1;

    // Direct cached GL uniform locations for zero-overhead per-patch draws
    private int locMorphStart = -1;
    private int locMorphEnd = -1;
    private int locEdgeCoarseMask = -1;

    private static final String VSH_SOURCE =
            "#version 410 core\n" +
            "layout (location = 0) in vec4 aPosCoarse;\n" +   // xyz: fine world pos, w: coarse parent Y
            "layout (location = 1) in vec4 aColor;\n" +       // rgb: pure BTA biome grass tint, a: packed edgeFlags (bits 0..3 = N/S/W/E)
            "layout (location = 2) in vec4 aNormal;\n" +      // xyz: smooth averaged vertex normal, w: packed HBAO/canopy AO [0.55..1.0]
            "layout (location = 3) in vec4 aMatWeights;\n" +  // x: snow, y: sand, z: stone, w: scorched (grass = 1 - sum)
            "\n" +
            "out vec3 vColor;\n" +
            "out vec3 vWorldPos;\n" +   // un-dived terrain world pos (keeps textures locked rigidly onto diving mountains!)
            "out float vWorldY;\n" +    // actual post-dive/rise world Y (for crisp sea-level clipping!)
            "out vec3 vEyePos;\n" +
            "out vec4 vMatWeights;\n" +
            "out vec3 vSmoothNormal;\n" +
            "out float vTerrainAo;\n" +
            "\n" +
            "uniform mat4 model;\n" +
            "uniform sampler2D uVoxelReadyTex;\n" +
            "uniform vec2 uReadyOrigin;\n" +
            "uniform int uHasVoxelReadyTex;\n" +
            "uniform float uVanillaCutRadius;\n" +
            "uniform float uMaxHorizonDist;\n" +
            "uniform float uSeaLevel;\n" +
            "uniform float uMorphStart;\n" +
            "uniform float uMorphEnd;\n" +
            "uniform int uEdgeCoarseMask;\n" +
            "uniform int uDiveRiseEnabled;\n" +
            "\n" +
            "layout (std140) uniform Matrices {\n" +
            "    mat4 projection;\n" +
            "    mat4 projectionInv;\n" +
            "    mat4 view;\n" +
            "    mat4 viewInv;\n" +
            "} matrices;\n" +
            "\n" +
            "void main() {\n" +
            "    // Horizontal camera-relative distance for CDLOD geomorphing and horizon rise/dive\n" +
            "    vec4 baseEye = model * vec4(aPosCoarse.xyz, 1.0);\n" +
            "    float vertDist = length(baseEye.xz);\n" +
            "\n" +
            "    // 1. Continuous CDLOD Vertex Geomorphing (ZERO pop on split/merge + ZERO cracks at coarser neighbors!)\n" +
            "    float morph = 0.0;\n" +
            "    if (uMorphEnd > uMorphStart) {\n" +
            "        morph = clamp((vertDist - uMorphStart) / (uMorphEnd - uMorphStart), 0.0, 1.0);\n" +
            "    }\n" +
            "    int edgeBits = int(aColor.a * 255.0 + 0.5);\n" +
            "    if ((edgeBits & uEdgeCoarseMask) != 0) {\n" +
            "        morph = 1.0;\n" +
            "    }\n" +
            "    float morphedY = mix(aPosCoarse.y, aPosCoarse.w, morph);\n" +
            "\n" +
            "    // 2. Tight Synchronized Dive-and-Rise Animation (Low-Poly dives AT THE EXACT SAME TIME Voxel LOD rises!)\n" +
            "    float finalY = morphedY;\n" +
            "    float maxDive = max(8.0, morphedY - uSeaLevel + 3.0);\n" +
            "    float diveT = 0.0;\n" +
            "    if (uHasVoxelReadyTex != 0) {\n" +
            "        vec2 gridCoord = (aPosCoarse.xz * (1.0 / 128.0)) - uReadyOrigin;\n" +
            "        if (gridCoord.x >= 0.0 && gridCoord.x < 32.0 && gridCoord.y >= 0.0 && gridCoord.y < 32.0) {\n" +
            "            // min(exactRegionReady, bilinearReady) keeps unloaded regions 100% at full height while\n" +
            "            // diving loaded regions smoothly down into the sea in 1:1 lockstep with rising Voxel LODs!\n" +
            "            float centerReady = texelFetch(uVoxelReadyTex, ivec2(floor(gridCoord)), 0).r;\n" +
            "            if (centerReady > 0.005) {\n" +
            "                float smoothReady = texture(uVoxelReadyTex, gridCoord * (1.0 / 32.0)).r;\n" +
            "                diveT = min(centerReady, smoothReady);\n" +
            "            }\n" +
            "        }\n" +
            "    } else if (uDiveRiseEnabled != 0) {\n" +
            "        // Only Low-Poly mode (Voxel LODs OFF): smooth dive into sea right at vanilla render distance\n" +
            "        float vanOuter = uVanillaCutRadius + 36.0;\n" +
            "        if (vertDist < vanOuter) {\n" +
            "            float t = clamp((vanOuter - vertDist) / 36.0, 0.0, 1.0);\n" +
            "            diveT = smoothstep(0.0, 1.0, t);\n" +
            "        }\n" +
            "    }\n" +
            "    if (uDiveRiseEnabled == 0) {\n" +
            "        diveT = (diveT > 0.5) ? 1.0 : 0.0;\n" +
            "    }\n" +
            "    finalY -= diveT * maxDive;\n" +
            "\n" +
            "    // Smooth outer horizon emergence rising up out of the sea (matches Multiplane carousel rise!)\n" +
            "    if (uDiveRiseEnabled != 0) {\n" +
            "        float riseStart = uMaxHorizonDist - 80.0;\n" +
            "        if (uMaxHorizonDist > 128.0 && vertDist > riseStart) {\n" +
            "            float riseT = clamp((vertDist - riseStart) / 80.0, 0.0, 1.0);\n" +
            "            riseT = smoothstep(0.0, 1.0, riseT);\n" +
            "            finalY -= riseT * maxDive;\n" +
            "        }\n" +
            "    }\n" +
            "\n" +
            "    vec4 eyePos = model * vec4(aPosCoarse.x, finalY, aPosCoarse.z, 1.0);\n" +
            "    gl_Position = matrices.projection * matrices.view * eyePos;\n" +
            "    vColor = aColor.rgb;\n" +
            "    vWorldPos = vec3(aPosCoarse.x, morphedY, aPosCoarse.z);\n" +
            "    vWorldY = finalY;\n" +
            "    vEyePos = eyePos.xyz;\n" +
            "    vMatWeights = aMatWeights;\n" +
            "    vSmoothNormal = normalize(length(aNormal.xyz) > 0.001 ? aNormal.xyz : vec3(0.0, 1.0, 0.0));\n" +
            "    vTerrainAo = (aNormal.w > 0.01) ? clamp(aNormal.w, 0.50, 1.0) : 1.0;\n" +
            "}\n";

    private static final String FSH_SOURCE =
            "#version 410 core\n" +
            "out vec4 FragColor;\n" +
            "\n" +
            "in vec3 vColor;\n" +
            "in vec3 vWorldPos;\n" +
            "in float vWorldY;\n" +
            "in vec3 vEyePos;\n" +
            "in vec4 vMatWeights;\n" +
            "in vec3 vSmoothNormal;\n" +
            "in float vTerrainAo;\n" +
            "\n" +
            "uniform sampler2D uTerrainTexture;\n" +
            "uniform sampler2D uLightMap;\n" +
            "uniform int uHasLightMap;\n" +
            "uniform int uSmoothLighting;\n" +
            "uniform int uDynamicDayNight;\n" +
            "uniform float uLodBrightness;\n" +
            "uniform vec4 uGrassTexBounds;\n" +
            "uniform vec4 uSnowTexBounds;\n" +
            "uniform vec4 uSandTexBounds;\n" +
            "uniform vec4 uStoneTexBounds;\n" +
            "uniform vec4 uScorchedTexBounds;\n" +
            "\n" +
            "uniform vec4 uColor;\n" +
            "uniform float uVanillaCutRadius;\n" +
            "uniform float uMaxHorizonDist;\n" +
            "uniform float uSeaLevel;\n" +
            "\n" +
            "layout (std140) uniform FogState {\n" +
            "    vec4 color;\n" +
            "    int mode;\n" +
            "    float start;\n" +
            "    float end;\n" +
            "    float density;\n" +
            "} fogState;\n" +
            "\n" +
            "float hash31(vec3 p) {\n" +
            "    vec3 p3 = fract(p * 0.1031);\n" +
            "    p3 += dot(p3, p3.yzx + 33.33);\n" +
            "    return fract((p3.x + p3.y) * p3.z);\n" +
            "}\n" +
            "\n" +
            "float valueNoise3D(vec3 p) {\n" +
            "    vec3 i = floor(p);\n" +
            "    vec3 f = fract(p);\n" +
            "    f = f * f * (3.0 - 2.0 * f);\n" +
            "    float n000 = hash31(i + vec3(0.0, 0.0, 0.0));\n" +
            "    float n100 = hash31(i + vec3(1.0, 0.0, 0.0));\n" +
            "    float n010 = hash31(i + vec3(0.0, 1.0, 0.0));\n" +
            "    float n110 = hash31(i + vec3(1.0, 1.0, 0.0));\n" +
            "    float n001 = hash31(i + vec3(0.0, 0.0, 1.0));\n" +
            "    float n101 = hash31(i + vec3(1.0, 0.0, 1.0));\n" +
            "    float n011 = hash31(i + vec3(0.0, 1.0, 1.0));\n" +
            "    float n111 = hash31(i + vec3(1.0, 1.0, 1.0));\n" +
            "    float nx00 = mix(n000, n100, f.x);\n" +
            "    float nx10 = mix(n010, n110, f.x);\n" +
            "    float nx01 = mix(n001, n101, f.x);\n" +
            "    float nx11 = mix(n011, n111, f.x);\n" +
            "    float nxy0 = mix(nx00, nx10, f.y);\n" +
            "    float nxy1 = mix(nx01, nx11, f.y);\n" +
            "    return mix(nxy0, nxy1, f.z);\n" +
            "}\n" +
            "\n" +
            "void main() {\n" +
            "    // Clean sea-level clip for diving & rising terrain (matches Multiplane underwater clipping!)\n" +
            "    if (vWorldY <= uSeaLevel - 0.25) {\n" +
            "        discard;\n" +
            "    }\n" +
            "    float horizDist = length(vEyePos.xz);\n" +
            "    if (horizDist < uVanillaCutRadius) {\n" +
            "        discard;\n" +
            "    }\n" +
            "    if (uMaxHorizonDist > 0.0 && horizDist > uMaxHorizonDist) {\n" +
            "        discard;\n" +
            "    }\n" +
            "\n" +
            "    vec3 sn = normalize(vSmoothNormal);\n" +
            "\n" +
            "    // Continuous cliff-stone exposure driven by SMOOTH averaged normal sn.y (NEVER flat triangle normal!)\n" +
            "    float wSnow     = vMatWeights.x;\n" +
            "    float wSand     = vMatWeights.y;\n" +
            "    float wStone    = vMatWeights.z;\n" +
            "    float wScorched = vMatWeights.w;\n" +
            "    float baseGrass = max(0.0, 1.0 - wSnow - wSand - wStone - wScorched);\n" +
            "\n" +
            "    float cliffStone = smoothstep(0.68, 0.42, sn.y) * (1.0 - wSnow * 0.92);\n" +
            "    wStone    = max(wStone, cliffStone);\n" +
            "    wSand     = wSand * (1.0 - cliffStone * 0.80);\n" +
            "    wScorched = wScorched * (1.0 - cliffStone * 0.70);\n" +
            "    float wGrass = max(0.0, baseGrass * (1.0 - cliffStone));\n" +
            "    float totalW = max(0.0001, wGrass + wSnow + wSand + wStone + wScorched);\n" +
            "    float maxW   = max(max(wGrass, wSnow), max(wSand, max(wStone, wScorched)));\n" +
            "\n" +
            "    // Fast-path: skip expensive 3D value noise (17 hash31 calls!) on ~85% of pixels that are pure single-material\n" +
            "    // and away from the triplanar slope-switch angle (100% identical visual output, major integrated-GPU speedup!)\n" +
            "    bool needMatNoise = (maxW < totalW * 0.995);\n" +
            "    bool needAxisJitter = (abs(sn.y - 0.55) < 0.14) || (sn.y < 0.69 && abs(abs(sn.x) - abs(sn.z)) < 0.10);\n" +
            "    float axisJitter = 0.0;\n" +
            "    float ruggedThresh = 0.5;\n" +
            "    if (needMatNoise || needAxisJitter) {\n" +
            "        vec3 texel3D = floor(vWorldPos * 2.0);\n" +
            "        float macro3D = valueNoise3D(texel3D * 0.23);\n" +
            "        float micro3D = hash31(texel3D);\n" +
            "        axisJitter = (macro3D - 0.5) * 0.14 + (micro3D - 0.5) * 0.06;\n" +
            "        if (needMatNoise) {\n" +
            "            float warp3D = valueNoise3D(texel3D * 0.075);\n" +
            "            ruggedThresh = clamp(warp3D * 0.40 + macro3D * 0.36 + micro3D * 0.24, 0.002, 0.998);\n" +
            "        }\n" +
            "    }\n" +
            "\n" +
            "    // Smooth-normal-driven triplanar UVs with pixelated rugged axis switching (ZERO straight UV seams!)\n" +
            "    vec2 tileCoord;\n" +
            "    if (sn.y + axisJitter >= 0.55) {\n" +
            "        tileCoord = vWorldPos.xz * 0.125;\n" +
            "    } else if (abs(sn.x) + axisJitter * 0.5 > abs(sn.z)) {\n" +
            "        tileCoord = vec2(vWorldPos.z, vWorldPos.y) * 0.125;\n" +
            "    } else {\n" +
            "        tileCoord = vec2(vWorldPos.x, vWorldPos.y) * 0.125;\n" +
            "    }\n" +
            "    vec2 dTileDx = dFdx(vWorldPos.xz * 0.125);\n" +
            "    vec2 dTileDy = dFdy(vWorldPos.xz * 0.125);\n" +
            "    if (sn.y < 0.55) {\n" +
            "        if (abs(sn.x) > abs(sn.z)) {\n" +
            "            dTileDx = dFdx(vec2(vWorldPos.z, vWorldPos.y) * 0.125);\n" +
            "            dTileDy = dFdy(vec2(vWorldPos.z, vWorldPos.y) * 0.125);\n" +
            "        } else {\n" +
            "            dTileDx = dFdx(vec2(vWorldPos.x, vWorldPos.y) * 0.125);\n" +
            "            dTileDy = dFdy(vec2(vWorldPos.x, vWorldPos.y) * 0.125);\n" +
            "        }\n" +
            "    }\n" +
            "\n" +
            "    // Hard binary per-texel material selection (100% pure texture-pack pixels, zero blurry alpha blending!)\n" +
            "    int effType;\n" +
            "    if (!needMatNoise) {\n" +
            "        effType = (wGrass >= maxW) ? 0 : ((wSnow >= maxW) ? 1 : ((wSand >= maxW) ? 2 : ((wScorched >= maxW) ? 4 : 3)));\n" +
            "    } else {\n" +
            "        float pick = ruggedThresh * totalW;\n" +
            "        if (pick < wSnow) {\n" +
            "            effType = 1;\n" +
            "        } else if (pick < wSnow + wSand) {\n" +
            "            effType = 2;\n" +
            "        } else if (pick < wSnow + wSand + wScorched) {\n" +
            "            effType = 4;\n" +
            "        } else if (pick < wSnow + wSand + wScorched + wStone) {\n" +
            "            effType = 3;\n" +
            "        } else {\n" +
            "            effType = 0;\n" +
            "        }\n" +
            "    }\n" +
            "\n" +
            "    vec4 bounds = (effType == 1) ? uSnowTexBounds\n" +
            "                : ((effType == 2) ? uSandTexBounds\n" +
            "                : ((effType == 3) ? uStoneTexBounds\n" +
            "                : ((effType == 4) ? uScorchedTexBounds : uGrassTexBounds)));\n" +
            "\n" +
            "    vec3 albedo = (effType == 1) ? vec3(0.937, 0.984, 0.984)\n" +
            "                : ((effType == 4) ? vec3(0.70, 0.44, 0.25) : vColor);\n" +
            "    if (bounds.z > bounds.x) {\n" +
            "        vec2 uvScale = bounds.zw - bounds.xy;\n" +
            "        vec2 localUv = fract(tileCoord);\n" +
            "        vec2 atlasUv = bounds.xy + localUv * uvScale;\n" +
            "        vec2 dx = dTileDx * uvScale;\n" +
            "        vec2 dy = dTileDy * uvScale;\n" +
            "        vec3 texSample = textureGrad(uTerrainTexture, atlasUv, dx, dy).rgb;\n" +
            "        if (effType == 0) {\n" +
            "            albedo = texSample * vColor * 1.744;\n" +
            "        } else {\n" +
            "            albedo = texSample;\n" +
            "        }\n" +
            "    }\n" +
            "\n" +
            "    // BTA Voxel-Parity Lighting (Issue 21):\n" +
            "    // 1. Macroscopic voxel-staircase cardinal face shading (+Y=1.0, ±Z=0.80, ±X=0.60) from pure smooth normals\n" +
            "    //    (eliminates artificial triangle faceting & fixed-sun contrast mismatch against Voxel LODs!)\n" +
            "    vec3 an = abs(sn);\n" +
            "    float sumN = max(0.0001, an.x + an.y + an.z);\n" +
            "    float axisShade = (an.y * 1.0 + an.z * 0.80 + an.x * 0.60) / sumN;\n" +
            "\n" +
            "    // 2. Smooth-lighting-aware 2-ring Terrain HBAO + Forest Canopy Grounding (packed in aNormal.w)\n" +
            "    float aoFactor = (uSmoothLighting != 0)\n" +
            "            ? mix(0.70, 1.0, clamp((vTerrainAo - 0.55) / 0.45, 0.0, 1.0))\n" +
            "            : 1.0;\n" +
            "\n" +
            "    // 3. Live BTA 16x16 Lightmap sampling (authentic dusk/dawn/night color temperature in shaded valleys)\n" +
            "    float skyEff = mix(13.0, 15.0, aoFactor);\n" +
            "    vec3 lightRgb;\n" +
            "    if (uDynamicDayNight != 0 && uHasLightMap != 0) {\n" +
            "        vec2 lmUv = vec2(0.5 / 16.0, (skyEff + 0.5) / 16.0);\n" +
            "        lightRgb = textureLod(uLightMap, lmUv, 0.0).rgb * uLodBrightness;\n" +
            "    } else if (uDynamicDayNight != 0) {\n" +
            "        lightRgb = uColor.rgb;\n" +
            "    } else {\n" +
            "        lightRgb = vec3(uLodBrightness);\n" +
            "    }\n" +
            "    vec3 rgb = albedo * axisShade * aoFactor * lightRgb;\n" +
            "\n" +
            "    // Coherent 3D eye-space fog matching vanilla BTA terrain, Voxel LODs, Ocean LODs, and Multiplanes\n" +
            "    float fogDist = length(vEyePos);\n" +
            "    float f = 0.0;\n" +
            "    if (fogState.mode == 0) {\n" +
            "        f = 1.0 - clamp(((fogState.end - fogDist) / max(0.001, fogState.end - fogState.start)), 0.0, 1.0);\n" +
            "    } else if (fogState.mode == 1) {\n" +
            "        f = 1.0 - clamp(exp(-fogState.density * fogDist), 0.0, 1.0);\n" +
            "    } else if (fogState.mode == 2) {\n" +
            "        float fd = fogState.density * fogDist;\n" +
            "        f = 1.0 - clamp(exp2(fd * fd * -1.442695), 0.0, 1.0);\n" +
            "    }\n" +
            "    rgb = mix(rgb, fogState.color.rgb, f);\n" +
            "\n" +
            "    FragColor = vec4(rgb, uColor.a);\n" +
            "}\n";

    public void bindAtlasAndTextureBounds() {
        int curGen = TextureRegistry.reloadGeneration;
        if (curGen != lastAtlasGen || cachedGrassBounds == null) {
            lastAtlasGen = curGen;
            cachedGrassBounds = MultiplaneLodShader.resolveBlockTopBounds(Blocks.GRASS);
            cachedSnowBounds = MultiplaneLodShader.resolveBlockTopBounds(Blocks.BLOCK_SNOW);
            cachedSandBounds = MultiplaneLodShader.resolveBlockTopBounds(Blocks.SAND);
            cachedStoneBounds = MultiplaneLodShader.resolveBlockTopBounds(Blocks.STONE);
            cachedScorchedBounds = MultiplaneLodShader.resolveBlockTopBounds(Blocks.DIRT_SCORCHED);
        }

        if (TextureRegistry.worldAtlas != null && TextureRegistry.worldAtlas.colorTexture != null) {
            GL41.glActiveTexture(GL41.GL_TEXTURE0);
            GL41.glBindTexture(GL41.GL_TEXTURE_2D, TextureRegistry.worldAtlas.colorTexture.id());
            uniformInt("uTerrainTexture", 0);
        }

        uploadBounds("uGrassTexBounds", cachedGrassBounds);
        uploadBounds("uSnowTexBounds", cachedSnowBounds);
        uploadBounds("uSandTexBounds", cachedSandBounds);
        uploadBounds("uStoneTexBounds", cachedStoneBounds);
        uploadBounds("uScorchedTexBounds", cachedScorchedBounds);
    }

    private void uploadBounds(String uniformName, float[] b) {
        if (b != null) {
            uniformVec4f(uniformName, b[0], b[1], b[2], b[3]);
        } else {
            uniformVec4f(uniformName, 0.0f, 0.0f, 0.0f, 0.0f);
        }
    }

    public void setMorphRange(float start, float end) {
        if (locMorphStart != -1) GL41.glUniform1f(locMorphStart, start);
        if (locMorphEnd != -1) GL41.glUniform1f(locMorphEnd, end);
    }

    public void setEdgeCoarseMask(int mask) {
        if (locEdgeCoarseMask != -1) GL41.glUniform1i(locEdgeCoarseMask, mask);
    }

    public static synchronized LowPolyTriangleLodShader getInstance() {
        if (INSTANCE == null) {
            try {
                LowPolyTriangleLodShader shader = new LowPolyTriangleLodShader();
                ShaderProvider provider = path -> {
                    if (path.endsWith(".vsh")) return VSH_SOURCE;
                    if (path.endsWith(".fsh")) return FSH_SOURCE;
                    return null;
                };
                shader.compile(provider, "lowpoly_triangle_lod");
                if (shader.isEnabled()) {
                    for (UniformBlock<?> block : UniformBlockManager.nameToBlockMap.values()) {
                        int blockIdx = shader.getUniformBlock(block.name);
                        if (blockIdx != -1) {
                            GL41.glUniformBlockBinding(shader.id(), blockIdx, block.index);
                        }
                    }
                    shader.locMorphStart = shader.getUniform("uMorphStart");
                    shader.locMorphEnd = shader.getUniform("uMorphEnd");
                    shader.locEdgeCoarseMask = shader.getUniform("uEdgeCoarseMask");
                    INSTANCE = shader;
                    LOGGER.info("Distant Adventures: Compiled LowPolyTriangleLodShader (CDLOD geomorphing + synchronized Dive-and-Rise + 5-material rugged borders).");
                } else {
                    LOGGER.warn("Distant Adventures: Failed to compile LowPolyTriangleLodShader.");
                }
            } catch (Throwable t) {
                LOGGER.error("Distant Adventures: Error creating LowPolyTriangleLodShader", t);
            }
        }
        return INSTANCE;
    }
}
