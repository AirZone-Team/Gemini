package geminiclient.gemini.customRenderer.glsl.modules;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;

import geminiclient.gemini.customRenderer.GeminiRenderPipelines;
import geminiclient.gemini.customRenderer.GeminiRenderTargets;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.buffers.Std140SizeCalculator;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.renderer.RenderPipelines;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;
import java.util.function.Consumer;

import static geminiclient.gemini.base.MinecraftInstance.mc;
import static geminiclient.gemini.customRenderer.SlangShaderAssets.variant;
import static geminiclient.gemini.utils.ResourceLocationUtils.getIdentifier;

/**
 * Post-processing pipeline for the Hypernova Kill Effect.
 *
 * <h3>Render pass chain</h3>
 * <pre>
 * [Scene FBO]
 *     │
 *     ├── Bright Pass (Edge) ──→ Bloom A  (half res; HDR + depth-edge highlights)
 *     ├── Blur H            ──→ Bloom B  (half res; separable horizontal gaussian)
 *     ├── Blur V            ──→ Bloom A  (half res; separable vertical gaussian)
 *     │                                    ↓
 *     ├── Composite         ──→ Ping B   (scene + upsampled bloom)
 *     ├── Screen Lighting   ──→ Ping A   (dynamic N·L lighting, depth-aware)  [NEW]
 *     ├── Distortion        ──→ Ping B   (screen-space heat haze)
 *     ├── GodRay            ──→ Ping A   (screen-space radial blur)
 *     ├── Volumetric GodRay ──→ Ping B   (ray-marched shafts, depth-aware)  [NEW]
 *     ├── SSRT              ──→ Ping A   (screen-space reflections, depth)   [NEW]
 *     ├── Chromatic         ──→ Ping B   (RGB channel separation)
 *     ├── BH Center         ──→ Ping A   (gravitational lensing + 3-layer)
 *     ├── Glow Flash        ──→ Ping B   (pre-supernova pulse)
 *     ├── Flash Screen      ──→ Ping A   (full-screen white flash)
 *     ├── Shockwave         ──→ Ping B   (expanding shock rings)
 *     ├── Afterimage        ──→ History  (temporal motion trails, ping-ponged)
 *     └── ACES              ──→ Main FB  (HDR→LDR tone mapping)
 * </pre>
 *
 * <h3>Uniform layout (std140, 176 bytes = 11 × vec4)</h3>
 * <pre>
 * vec4 Params:       fbWidth, fbHeight, bloomStrength, threshold
 * vec4 TimePack:     timeSec, frameIndex, 0, 0
 * vec4 Center1:      ndcX, ndcY, worldDist, centerVis
 * vec4 Center2:      ndcX, ndcY, active, 0
 * vec4 PassParams:   distortionStr, godRayStr, chromaticStr, bloomRadius
 * vec4 BHParams:     bhRadiusUV, bhStage, bhProgress, bhIntensity
 *                    (bhRadiusUV in the shaders' WIDTH-normalized distance
 *                     units: delta = (uv-center)*(1, fbH/fbW), see below)
 * vec4 CameraParams: fovRad, aspect, near, far
 * vec4 LightViewPos: viewX, viewY, viewZ, radius
 * vec4 LightColor:   r, g, b, intensity
 * vec4 MiscParams:   ssrIntensity, volumetricSteps, chainFade, bloomFalloff
 * vec4 DiskPlane:    axisX, axisY, squash, farSide
 * </pre>
 *
 * <p><b>chainFade</b> (MiscParams.z): 0→1 smoothstep ramp driven by effect
 * age. The ACES pass crossfades between the raw scene and the tone-mapped
 * output by this value, so the global tone/vignette shift eases in rather
 * than popping the moment the chain activates (flash fix).</p>
 *
 * <p><b>bloomFalloff</b> (MiscParams.w): spatial gating of the bright-pass
 * extraction. 0 = legacy whole-screen bloom (Hypernova); &gt;0 = the bloom
 * source fades exponentially with screen-space distance to the effect
 * center, so Hell Hand's glow wraps the rift instead of hazing the whole
 * screen.</p>
 *
 * <p><b>DiskPlane</b>: the black hole's accretion disk as it actually projects
 * onto this frame — the screen direction of the disk normal (the world up
 * axis), its foreshortening, and which side of the ellipse is the far one.
 * Only the BLACK_HOLE pass reads it.</p>
 *
 * <p><b>centerVis</b> (Center1.w): 0 while the effect centre is behind the
 * camera, ramping to 1 just in front of the view plane. Every screen-space
 * pass here anchors on Center1 (or on the residual light, which sits next to
 * it), and the projection below has no valid NDC once the centre is behind —
 * it leaves (0,0), the middle of the frame. Without this gate a player facing
 * away from the detonation still gets the flash, shockwave, heat haze and
 * rays painted dead centre.</p>
 */
public final class KillEffectPostProcessor {

    private static final Logger LOGGER = LoggerFactory.getLogger(KillEffectPostProcessor.class);

    private KillEffectPostProcessor() {}

    // ── Shader path ────────────────────────────────────────────────

    private static final String POST_VSH = "core/kill_effect_post";
    private static final String POST_FSH = "core/kill_effect_post";

    // ── Uniform layout (10 × vec4 = 160 bytes) ──────────────────────

    private static final int UNIFORM_SIZE = new Std140SizeCalculator()
            .putVec4()  // Params:       fbWidth, fbHeight, bloomStrength, threshold
            .putVec4()  // TimePack:     time, frameIndex, 0, 0
            .putVec4()  // Center1:      ndcX, ndcY, worldDist, 0
            .putVec4()  // Center2:      ndcX, ndcY, 0, 0
            .putVec4()  // PassParams:   distortion, godRay, chromatic, bloomRadius
            .putVec4()  // BHParams:     bhRadius, stage, progress, intensity
            .putVec4()  // CameraParams: fovRad, aspect, near, far
            .putVec4()  // LightViewPos: viewX, viewY, viewZ, radius
            .putVec4()  // LightColor:   r, g, b, intensity
            .putVec4()  // MiscParams:   ssrIntensity, volumetricSteps, chainFade, bloomFalloff
            .putVec4()  // DiskPlane:    axisX, axisY, squash, farSide
            .get();

    // ── Ping-pong texture targets ──────────────────────────────────

    private static TextureTarget ping;    // ping-pong A
    private static TextureTarget pong;    // ping-pong B
    private static TextureTarget sceneCopy; // original scene snapshot

    // Bloom runs at half resolution: it is a low-frequency effect, and the
    // three extraction/blur passes are the most expensive full-screen work in
    // the chain. The composite pass upsamples these with a linear sampler.
    private static TextureTarget bloomA;  // half-res bloom ping
    private static TextureTarget bloomB;  // half-res bloom pong

    // Temporal afterimage history buffers. Ping-ponged so the pass writes the
    // other buffer instead of copying its result back into the read buffer.
    private static TextureTarget history1; // read: previous frame (N-1)
    private static TextureTarget history2; // write: current frame (N)

    // ── Uniform buffer ─────────────────────────────────────────────

    private static GpuBuffer uniforms;

    // ── Pipelines (one per pass) ───────────────────────────────────

    private static RenderPipeline brightPipe;
    private static RenderPipeline blurHPipe;
    private static RenderPipeline blurVPipe;
    private static RenderPipeline compositePipe;
    private static RenderPipeline distortionPipe;
    private static RenderPipeline godRayPipe;
    private static RenderPipeline chromaticPipe;
    private static RenderPipeline blackHolePipe;
    private static RenderPipeline glowFlashPipe;
    private static RenderPipeline shockwavePipe;
    private static RenderPipeline flashScreenPipe;
    private static RenderPipeline afterimagePipe;
    private static RenderPipeline acesPipe;

    // ── Extended passes (depth-aware) ─────────────────────────────────
    private static RenderPipeline brightEdgePipe;
    private static RenderPipeline volumetricGodRayPipe;
    private static RenderPipeline screenLightingPipe;
    private static RenderPipeline ssrtPipe;

    // ════════════════════════════════════════════════════════════════
    //  Initialization
    // ════════════════════════════════════════════════════════════════

    private static void ensureInit() {
        if (uniforms == null) {
            uniforms = RenderSystem.getDevice().createBuffer(
                    () -> "KillEffectPostUniforms",
                    GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_UNIFORM,
                    UNIFORM_SIZE);
        }
        if (brightPipe == null)           brightPipe           = buildPipe("kill_effect_bright",      "BRIGHT_PASS",      false);
        if (brightEdgePipe == null)       brightEdgePipe       = buildPipe("kill_effect_bright_edge", "BRIGHT_PASS_EDGE", true);
        if (blurHPipe == null)            blurHPipe            = buildPipe("kill_effect_blur_h",      "BLUR_H",           false);
        if (blurVPipe == null)            blurVPipe            = buildPipe("kill_effect_blur_v",      "BLUR_V",           false);
        if (compositePipe == null)        compositePipe        = buildPipe("kill_effect_composite",   "COMPOSITE",        false);
        if (screenLightingPipe == null)   screenLightingPipe   = buildPipe("kill_effect_sclight",    "SCREEN_LIGHTING",  true);
        if (distortionPipe == null)       distortionPipe       = buildPipe("kill_effect_distort",     "DISTORTION",       false);
        if (godRayPipe == null)           godRayPipe           = buildPipe("kill_effect_godray",      "GODRAY",           false);
        if (volumetricGodRayPipe == null) volumetricGodRayPipe = buildPipe("kill_effect_vgodray",    "VOLUMETRIC_GODRAY", true);
        if (ssrtPipe == null)             ssrtPipe             = buildPipe("kill_effect_ssrt",        "SSRT",             true);
        if (chromaticPipe == null)        chromaticPipe        = buildPipe("kill_effect_chromatic",   "CHROMATIC",        false);
        if (blackHolePipe == null)        blackHolePipe        = buildPipe("kill_effect_bh",          "BLACK_HOLE",       false);
        if (glowFlashPipe == null)        glowFlashPipe        = buildPipe("kill_effect_flash",       "GLOW_FLASH",       false);
        if (shockwavePipe == null)        shockwavePipe        = buildPipe("kill_effect_shock",       "SHOCKWAVE",        false);
        if (flashScreenPipe == null)      flashScreenPipe      = buildPipe("kill_effect_fscreen",     "FLASH_SCREEN",     false);
        if (afterimagePipe == null)       afterimagePipe       = buildPipe("kill_effect_afterimg",    "AFTERIMAGE",       false);
        if (acesPipe == null)             acesPipe             = buildPipe("kill_effect_aces",        "ACES",             false);
    }

    private static RenderPipeline buildPipe(String loc, String define, boolean needsDepth) {
        var builder = RenderPipeline.builder(RenderPipelines.POST_PROCESSING_SNIPPET)
                .withLocation(getIdentifier("pipeline/" + loc))
                .withVertexShader(getIdentifier(POST_VSH))
                .withFragmentShader(getIdentifier(variant(POST_FSH, define)))
                .withBindGroupLayout(needsDepth
                        ? GeminiRenderPipelines.uniformAndSamplers(
                                "PostUniforms", "SceneSampler", "BloomSampler", "DepthSampler")
                        : GeminiRenderPipelines.uniformAndSamplers(
                                "PostUniforms", "SceneSampler", "BloomSampler"));
        // Every pass is a full-screen replacement that writes alpha 1.0, so
        // blending only makes the GPU read the destination for nothing.
        return builder.withColorTargetState(ColorTargetState.DEFAULT)
                .withCull(false)
                .build();
    }

    // ── Registration ───────────────────────────────────────────────

    public static void registerPipeline(Consumer<RenderPipeline> registry) {
        ensureInit();
        registry.accept(brightPipe);
        registry.accept(brightEdgePipe);
        registry.accept(blurHPipe);
        registry.accept(blurVPipe);
        registry.accept(compositePipe);
        registry.accept(screenLightingPipe);
        registry.accept(distortionPipe);
        registry.accept(godRayPipe);
        registry.accept(volumetricGodRayPipe);
        registry.accept(ssrtPipe);
        registry.accept(chromaticPipe);
        registry.accept(blackHolePipe);
        registry.accept(glowFlashPipe);
        registry.accept(shockwavePipe);
        registry.accept(flashScreenPipe);
        registry.accept(afterimagePipe);
        registry.accept(acesPipe);
    }

    /**
     * Compile every pass variant into the active pipeline cache.
     *
     * <p>Called from {@code UiShaderWarmup} after the resource reload installs
     * the new shader cache. Without this the first kill effect compiles all
     * seventeen variants in one frame — a multi-second freeze exactly when
     * combat is busiest. The loading screen already blocks on shader work, so
     * paying it there costs nothing perceptually.</p>
     */
    public static void warmupPipelines() {
        ensureInit();
        RenderPipeline[] pipelines = {
                brightPipe, brightEdgePipe, blurHPipe, blurVPipe, compositePipe,
                screenLightingPipe, distortionPipe, godRayPipe, volumetricGodRayPipe,
                ssrtPipe, chromaticPipe, blackHolePipe, glowFlashPipe, shockwavePipe,
                flashScreenPipe, afterimagePipe, acesPipe
        };
        long start = System.nanoTime();
        int failed = 0;
        for (RenderPipeline pipeline : pipelines) {
            if (pipeline != null && RenderSystem.getCompiledPipelineNullable(pipeline) == null) {
                failed++;
            }
        }
        if (failed > 0) {
            LOGGER.warn("[KillEffect] {} post pipeline(s) failed to compile during warmup", failed);
        }
        LOGGER.info("[KillEffect] Warmed up {} post pipelines in {} ms",
                pipelines.length - failed, (System.nanoTime() - start) / 1_000_000L);
    }

    // ════════════════════════════════════════════════════════════════
    //  Resource management
    // ════════════════════════════════════════════════════════════════

    private static void ensureTargets(int w, int h) {
        if (ping == null)  ping  = GeminiRenderTargets.colorTarget("KillPing", w, h, false);
        if (pong == null)  pong  = GeminiRenderTargets.colorTarget("KillPong", w, h, false);
        if (sceneCopy == null) sceneCopy = GeminiRenderTargets.colorTarget("KillScene", w, h, false);
        if (history1 == null) history1 = GeminiRenderTargets.colorTarget("KillHist1", w, h, false);
        if (history2 == null) history2 = GeminiRenderTargets.colorTarget("KillHist2", w, h, false);
        if (ping.width != w || ping.height != h)  { ping.resize(w, h);  pong.resize(w, h); }
        if (sceneCopy.width != w || sceneCopy.height != h) sceneCopy.resize(w, h);
        if (history1.width != w || history1.height != h) history1.resize(w, h);
        if (history2.width != w || history2.height != h) history2.resize(w, h);

        int bloomW = Math.max(1, (w + 1) / 2);
        int bloomH = Math.max(1, (h + 1) / 2);
        if (bloomA == null) bloomA = GeminiRenderTargets.colorTarget("KillBloomA", bloomW, bloomH, false);
        if (bloomB == null) bloomB = GeminiRenderTargets.colorTarget("KillBloomB", bloomW, bloomH, false);
        if (bloomA.width != bloomW || bloomA.height != bloomH) {
            bloomA.resize(bloomW, bloomH);
            bloomB.resize(bloomW, bloomH);
        }
    }

    public static void destroy() {
        ping = null;  pong = null;  sceneCopy = null;
        history1 = null;  history2 = null;
        bloomA = null;  bloomB = null;
        if (uniforms != null)  { uniforms.close();  uniforms = null; }
        brightPipe = brightEdgePipe = blurHPipe = blurVPipe = compositePipe = null;
        screenLightingPipe = distortionPipe = godRayPipe = volumetricGodRayPipe = null;
        ssrtPipe = chromaticPipe = blackHolePipe = acesPipe = null;
        glowFlashPipe = shockwavePipe = flashScreenPipe = afterimagePipe = null;
    }

    // ════════════════════════════════════════════════════════════════
    //  NDC: simplified direction-to-screen projection.
    //  Used within processFrame() inline — no separate method needed.
    // ════════════════════════════════════════════════════════════════

    // ════════════════════════════════════════════════════════════════
    //  Per-pass rendering helpers
    // ════════════════════════════════════════════════════════════════

    /**
     * Execute a single post-processing pass.
     *
     * @param encoder        active command encoder
     * @param pipe           the pipeline for this pass
     * @param sceneSrc       texture bound to SceneSampler
     * @param bloomSrc       texture bound to BloomSampler
     * @param dest           output render target (or main FB for final)
     * @param label          debug label for the render pass
     */
    private static void runPass(CommandEncoder encoder, RenderPipeline pipe,
                                 GpuTextureView sceneSrc, GpuTextureView bloomSrc,
                                 GpuTextureView dest, String label) {
        boolean toMainFb = (dest == null);
        RenderTarget fb = mc.gameRenderer.mainRenderTarget();

        try (RenderPass pass = encoder.createRenderPass(
                () -> label,
                toMainFb ? fb.getColorTextureView() : dest,
                toMainFb ? Optional.empty() : Optional.empty())) {
            pass.setPipeline(RenderSystem.getCompiledPipeline(pipe));
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("PostUniforms", uniforms);
            pass.setUniform("SceneSampler", sceneSrc,
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            pass.setUniform("BloomSampler", bloomSrc,
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            pass.draw(3, 1, 0, 0);
        }
    }

    /**
     * Execute a post-processing pass with depth texture binding.
     *
     * <p>Used by depth-aware passes (BRIGHT_PASS_EDGE, SCREEN_LIGHTING,
     * VOLUMETRIC_GODRAY, SSRT) that need to reconstruct view-space
     * position from the depth buffer.</p>
     *
     * @param encoder        active command encoder
     * @param pipe           the pipeline for this pass
     * @param sceneSrc       texture bound to SceneSampler
     * @param bloomSrc       texture bound to BloomSampler
     * @param depthSrc       texture bound to DepthSampler (main FB depth)
     * @param dest           output render target
     * @param label          debug label for the render pass
     */
    private static void runPassWithDepth(CommandEncoder encoder, RenderPipeline pipe,
                                          GpuTextureView sceneSrc, GpuTextureView bloomSrc,
                                          GpuTextureView depthSrc, GpuTextureView dest,
                                          String label) {
        try (RenderPass pass = encoder.createRenderPass(
                () -> label, dest, Optional.empty())) {
            pass.setPipeline(RenderSystem.getCompiledPipeline(pipe));
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("PostUniforms", uniforms);
            pass.setUniform("SceneSampler", sceneSrc,
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            pass.setUniform("BloomSampler", bloomSrc,
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            pass.setUniform("DepthSampler", depthSrc,
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
            pass.draw(3, 1, 0, 0);
        }
    }

    /** smoothstep(0,1,x) — zero-slope ease at both ends. */
    private static float smoothstep01(float x) {
        float t = Math.clamp(x, 0f, 1f);
        return t * t * (3f - 2f * t);
    }

    // ════════════════════════════════════════════════════════════════
    //  Main entry point
    // ════════════════════════════════════════════════════════════════

    /**
     * Run the full post-processing pipeline.
     *
     * @param bloomStrength     bloom intensity (0=none)
     * @param threshold         luminance threshold for bright extraction
     * @param distortionStr     heat distortion strength (0=none)
     * @param godRayStr         god ray strength (0=none)
     * @param chromaticStr      chromatic aberration strength (0=none)
     * @param bloomRadius       gaussian blur radius in pixels
     * @param center1World      world-space position of primary effect (or null)
     * @param center2World      world-space position of secondary effect (or null)
     * @param bhStage           black hole stage ID (0=inactive)
     * @param bhProgress        black hole stage progress 0→1
     * @param bhIntensity       black hole intensity multiplier
     * @param bhShadowRadius    apparent event-horizon radius of the hole in
     *                          blocks — the same value the world-space billboard
     *                          is sized from, so the two renders cover one disk
     * @param lightWorldPos     world-space {x, y, z, radius} of glow sphere (or null)
     * @param lightColor        light color {r, g, b, intensity} (or null)
     * @param ssrIntensity      screen-space reflection strength (0=none)
     * @param volumetricSteps   ray-march step count for volumetric god rays (8-32)
     * @param chainFade         global chain fade-in 0→1 (smoothstep); crossfades
     *                          the ACES output with the raw scene to avoid pops
     * @param bloomFalloff      spatial bloom gating: 0 = whole-screen bloom
     *                          (Hypernova), &gt;0 = bloom extraction fades with
     *                          screen-space distance to center1 (Hell Hand)
     */
    public static void processFrame(float bloomStrength, float threshold,
                                     float distortionStr, float godRayStr,
                                     float chromaticStr, float bloomRadius,
                                     double[] center1World, double[] center2World,
                                     int bhStage, float bhProgress, float bhIntensity,
                                     float bhShadowRadius,
                                     float[] lightWorldPos, float[] lightColor,
                                     float ssrIntensity, int volumetricSteps,
                                     float chainFade, float bloomFalloff) {
        boolean lightActive = lightWorldPos != null && lightColor != null
                && lightColor.length >= 4 && lightColor[3] > 0.01f;
        if (bloomStrength <= 0f && distortionStr <= 0f
                && godRayStr <= 0f && chromaticStr <= 0f
                && bhStage <= 0 && ssrIntensity <= 0f && !lightActive) return;

        ensureInit();
        RenderTarget fb = mc.gameRenderer.mainRenderTarget();
        if (fb.getColorTexture() == null || fb.getColorTextureView() == null) return;

        int fbW = mc.getWindow().getWidth();
        int fbH = mc.getWindow().getHeight();
        if (fbW <= 0 || fbH <= 0) return;
        ensureTargets(fbW, fbH);

        // ── Camera & view-projection data ──────────────────────────
        var cam = mc.gameRenderer.mainCamera();
        float cx = (float) cam.position().x;
        float cy = (float) cam.position().y;
        float cz = (float) cam.position().z;

        // Derive camera basis from rotation quaternion
        org.joml.Quaternionf camRot = cam.rotation();
        org.joml.Vector3f forward = camRot.transform(new org.joml.Vector3f(0, 0, -1));
        org.joml.Vector3f up      = camRot.transform(new org.joml.Vector3f(0, 1, 0));
        org.joml.Vector3f right   = camRot.transform(new org.joml.Vector3f(1, 0, 0));

        // The camera's own FOV — it already folds in the user's setting, the
        // sprint/scoping modifiers and the partial-tick lerp, which is what the
        // projection matrix the world pass rendered with is built from. A
        // hardcoded 70° put Center1 and the horizon radius on a different
        // screen mapping than the billboard they have to line up with.
        float fovRad = (float) Math.toRadians(cam.getFov());
        float h = (float) Math.tan(fovRad * 0.5);
        float aspect = (float) fbW / (float) fbH;
        float zNear = 0.05f;
        float zFar = Math.max(mc.options.getEffectiveRenderDistance() * 16f * 4f, 256f);

        // ── NDC projection for center1 / center2 ───────────────────
        float ndc1x = 0f, ndc1y = 0f, worldDist1 = 0f;
        float ndc2x = 0f, ndc2y = 0f;
        float bhRadiusUV = 0f;
        // Cosine of the angle between the view direction and the direction to
        // Center1: < 0 means the effect is behind the camera. Defaults to 1
        // (no centre supplied — nothing to gate).
        float centerFacing = 1f;
        // Accretion disk as projected on this frame: screen direction of the
        // disk normal, its foreshortening, and which side is the far one.
        float diskAxisX = 0f, diskAxisY = 1f, diskSquash = 0.235f, diskFarSide = 1f;

        if (center1World != null) {
            float rx = (float)(center1World[0] - cx);
            float ry = (float)(center1World[1] - cy);
            float rz = (float)(center1World[2] - cz);

            float viewX = rx * right.x + ry * right.y + rz * right.z;
            float viewY = rx * up.x    + ry * up.y    + rz * up.z;
            float viewZ = rx * forward.x + ry * forward.y + rz * forward.z;

            worldDist1 = (float) Math.sqrt(rx*rx + ry*ry + rz*rz);
            if (worldDist1 > 1e-3f) {
                centerFacing = viewZ / worldDist1;
            }
            if (viewZ > 0.05f) {
                ndc1x = viewX / (viewZ * aspect * h);
                ndc1y = viewY / (viewZ * h);
                ndc1x = Math.clamp(ndc1x, -2f, 2f);
                ndc1y = Math.clamp(ndc1y, -2f, 2f);
            }

            // ── BH screen-space radius ─────────────────────────────
            // Angular size of the horizon → NDC (height-based), then into the
            // WIDTH-normalized units the BLACK_HOLE / SHOCKWAVE passes measure
            // distances in: those shaders use delta = (uv - center) * (1, fbH/fbW),
            // so a radius R in that space spans R·fbW pixels. Mixing the
            // height-based UV radius straight into that metric inflates the
            // screen-space event horizon by fbW/fbH (~1.78× on 16:9) — the black
            // disk swallows the world-space photon ring and the two hole renders
            // visibly disagree on size. Convert explicitly: rWidth = rHeight·fbH/fbW.
            if (viewZ > 0.05f && bhShadowRadius > 0f) {
                bhRadiusUV = (bhShadowRadius / viewZ) / h * 0.5f;
                bhRadiusUV *= (float) fbH / (float) fbW;   // height UV → width-normalized
                bhRadiusUV = Math.clamp(bhRadiusUV, 0.002f, 2.0f);
            }

            // The disk lies in the world XZ plane, so its normal is world up.
            // Projected, it becomes an ellipse whose minor axis runs along the
            // screen image of that normal and whose minor/major ratio is the
            // foreshortening |up · holeToCamera|. Hardcoding one squash instead
            // made the shader disk keep a fixed tilt while the 3D accretion
            // particles turned with the view, so the two disagreed everywhere
            // but the angle the constant was tuned for.
            float axisLen = (float) Math.hypot(right.y, up.y);
            if (axisLen > 1e-4f) {
                diskAxisX = right.y / axisLen;
                diskAxisY = up.y / axisLen;
            }
            if (worldDist1 > 1e-3f) {
                diskSquash = Math.clamp(Math.abs(ry) / worldDist1, 0.05f, 1f);
                // ry < 0 ⇔ the camera sits above the hole ⇔ we look down on the
                // disk, so its far rim lands on the upper side of the ellipse.
                diskFarSide = ry <= 0f ? 1f : -1f;
            }
        }
        if (center2World != null) {
            float rx = (float)(center2World[0] - cx);
            float ry = (float)(center2World[1] - cy);
            float rz = (float)(center2World[2] - cz);

            float viewX = rx * right.x + ry * right.y + rz * right.z;
            float viewY = rx * up.x    + ry * up.y    + rz * up.z;
            float viewZ = rx * forward.x + ry * forward.y + rz * forward.z;

            if (viewZ > 0.05f) {
                ndc2x = viewX / (viewZ * aspect * h);
                ndc2y = viewY / (viewZ * h);
                ndc2x = Math.clamp(ndc2x, -2f, 2f);
                ndc2y = Math.clamp(ndc2y, -2f, 2f);
            }
        }

        // ── Facing gate ─────────────────────────────────────────────
        // Every screen-space pass in this chain is anchored to Center1 (or to
        // the residual light, which sits within a block of it). Once the
        // centre falls behind the camera the projection above has no valid
        // NDC — it leaves (0,0), the middle of the frame — and the passes
        // would paint the whole detonation in front of a player looking the
        // other way. Gate the chain on the centre being in front of the view
        // plane; the short ramp keeps a fast turn across it from popping.
        float centerVis = centerFacing <= 0f
                ? 0f
                : smoothstep01(Math.min(centerFacing / 0.05f, 1f));
        if (centerVis <= 0.001f) {
            // Nothing in this chain may touch the frame. Keep the afterimage
            // history current — but only in the one stage that reads it, or
            // turning back mid-hypernova would replay a stale frame as a ghost.
            // Other stages do not need this full-resolution copy at all.
            if (bhStage == 8) {
                CommandEncoder sync = RenderSystem.getDevice().createCommandEncoder();
                sync.copyTextureToTexture(fb.getColorTexture(), history1.getColorTexture(),
                        0, 0, 0, 0, 0, fbW, fbH);
            }
            return;
        }

        // Fade the whole chain with the centre crossing the view plane. The
        // light-driven passes read their intensity from LightColor below, so
        // they fade with it as well.
        bloomStrength *= centerVis;
        distortionStr *= centerVis;
        godRayStr     *= centerVis;
        chromaticStr  *= centerVis;
        ssrIntensity  *= centerVis;
        bhIntensity   *= centerVis;
        chainFade     *= centerVis;

        // ── Light position in view space ────────────────────────────
        float lvX = 0f, lvY = 0f, lvZ = 0f, lvRadius = 1f;
        float lcR = 1f, lcG = 0.85f, lcB = 0.55f, lcI = 0f;
        if (lightWorldPos != null && lightWorldPos.length >= 4) {
            float rx = lightWorldPos[0] - cx;
            float ry = lightWorldPos[1] - cy;
            float rz = lightWorldPos[2] - cz;
            lvX = rx * right.x + ry * right.y + rz * right.z;
            lvY = rx * up.x    + ry * up.y    + rz * up.z;
            lvZ = rx * forward.x + ry * forward.y + rz * forward.z;
            lvRadius = Math.max(lightWorldPos[3], 1f);
        }
        if (lightColor != null && lightColor.length >= 4) {
            lcR = lightColor[0];
            lcG = lightColor[1];
            lcB = lightColor[2];
            lcI = lightColor[3] * centerVis;
        }

        // ── Depth texture availability ──────────────────────────────
        GpuTextureView depthView = fb.getDepthTextureView();
        boolean hasDepth = (depthView != null);

        // ── Write shared uniforms ───────────────────────────────────
        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        float time = System.currentTimeMillis() / 1000f;
        float frameIdx = (float) (time * 60f); // approximate frame counter
        int steps = Math.clamp(volumetricSteps, 8, 32);
        try (GpuBufferSlice.MappedView view = uniforms.map(false, true)) {
            Std140Builder b = Std140Builder.intoBuffer(view.data());
            b.putVec4(fbW, fbH, bloomStrength, threshold);
            b.putVec4(time, frameIdx, 0f, 0f);
            b.putVec4(ndc1x, ndc1y, worldDist1, centerVis);
            // z = secondary-centre active flag: the god-ray pass must not
            // treat the default (0,0) NDC as a real second centre and spend
            // sixteen extra samples per pixel around the screen middle.
            b.putVec4(ndc2x, ndc2y, center2World != null ? 1f : 0f, 0f);
            b.putVec4(distortionStr, godRayStr, chromaticStr, bloomRadius);
            b.putVec4(bhRadiusUV, (float)bhStage, bhProgress, bhIntensity);
            b.putVec4(fovRad, aspect, zNear, zFar);                    // CameraParams
            b.putVec4(lvX, lvY, lvZ, lvRadius);                       // LightViewPos
            b.putVec4(lcR, lcG, lcB, lcI);                            // LightColor
            b.putVec4(ssrIntensity, (float)steps, chainFade, bloomFalloff); // MiscParams
            b.putVec4(diskAxisX, diskAxisY, diskSquash, diskFarSide);       // DiskPlane
        }

        // ══════════════════════════════════════════════════════════
        //  Copy scene to sceneCopy
        // ══════════════════════════════════════════════════════════

        encoder.copyTextureToTexture(
                fb.getColorTexture(), sceneCopy.getColorTexture(),
                0, 0, 0, 0, 0, fbW, fbH);

        GpuTextureView sceneView  = sceneCopy.getColorTextureView();
        GpuTextureView pingView   = ping.getColorTextureView();
        GpuTextureView pongView   = pong.getColorTextureView();
        // Placeholder for passes whose shader does not read BloomSampler. The
        // scene copy is never a render target, so binding it here cannot alias
        // the pass's own destination (ping/pong).
        GpuTextureView dummyBloom = sceneView;

        // ══════════════════════════════════════════════════════════
        //  Pass chain
        // ══════════════════════════════════════════════════════════

        // Bloom is a low-frequency effect, so extract and blur it at half
        // resolution: the three most expensive bloom passes then touch a
        // quarter of the pixels. The composite pass upsamples the result with
        // the sampler's bilinear filter, which a blurred image does not notice.
        GpuTextureView composited;
        if (bloomStrength > 0.001f) {
            GpuTextureView bloomAView = bloomA.getColorTextureView();
            GpuTextureView bloomBView = bloomB.getColorTextureView();

            // ── Pass 1: Bright Extract ────────────────────────────
            if (hasDepth) {
                runPassWithDepth(encoder, brightEdgePipe, sceneView, dummyBloom,
                        depthView, bloomAView, "Kill BrightEdge");
            } else {
                runPass(encoder, brightPipe, sceneView, dummyBloom, bloomAView, "Kill Bright");
            }

            // ── Pass 2a: Blur H ───────────────────────────────────
            runPass(encoder, blurHPipe, bloomAView, dummyBloom, bloomBView, "Kill BlurH");

            // ── Pass 2b: Blur V ───────────────────────────────────
            runPass(encoder, blurVPipe, bloomBView, dummyBloom, bloomAView, "Kill BlurV");

            // ── Pass 3: Composite (scene + bloom) ─────────────────
            runPass(encoder, compositePipe, sceneView, bloomAView, pongView, "Kill Composite");
            composited = pongView;
        } else {
            // Bloom is off (fade-out stage): the scene copy already is the
            // composited image, so four full-screen passes are skipped.
            composited = sceneView;
        }

        // ── Pass 3b: Screen-Space Lighting ────────────────────────
        // Pseudo ray-traced residual light: active whenever the light
        // source is alive (flash → hypernova → afterglow → fade-out).
        if (hasDepth && lightWorldPos != null && lcI > 0.01f) {
            GpuTextureView slDest = (composited == pingView) ? pongView : pingView;
            runPassWithDepth(encoder, screenLightingPipe, composited, dummyBloom,
                    depthView, slDest, "Kill ScreenLight");
            composited = slDest;
        }

        // ── Pass 4: Distortion ────────────────────────────────────
        if (distortionStr > 0.001f) {
            GpuTextureView dDest = (composited == pingView) ? pongView : pingView;
            runPass(encoder, distortionPipe, composited, dummyBloom, dDest, "Kill Distort");
            composited = dDest;
        }

        // ── Pass 5a: God Rays (screen-space) ──────────────────────
        if (godRayStr > 0.001f) {
            GpuTextureView grDest = (composited == pingView) ? pongView : pingView;
            runPass(encoder, godRayPipe, composited, dummyBloom, grDest, "Kill GodRay");
            composited = grDest;
        }

        // ── Pass 5b: Volumetric God Rays (ray-marched) ────────────
        // Active during BH + hypernova stages (3-8), and during
        // afterglow/fade-out whenever the residual glow ball is alive —
        // the final glow ball becomes the ray-marched light source.
        if (hasDepth && lightWorldPos != null && godRayStr > 0.01f
                && ((bhStage >= 3 && bhStage <= 8) || lcI > 0.01f)) {
            GpuTextureView vgrDest = (composited == pingView) ? pongView : pingView;
            runPassWithDepth(encoder, volumetricGodRayPipe, composited, dummyBloom,
                    depthView, vgrDest, "Kill VolGodRay");
            composited = vgrDest;
        }

        // ── Pass 5c: SSRT ────────────────────────────────────────
        // Active during hypernova (stage 7-8) near light
        if (hasDepth && lightWorldPos != null && ssrIntensity > 0.01f
                && (bhStage == 7 || bhStage == 8)) {
            GpuTextureView ssrtDest = (composited == pingView) ? pongView : pingView;
            runPassWithDepth(encoder, ssrtPipe, composited, dummyBloom,
                    depthView, ssrtDest, "Kill SSRT");
            composited = ssrtDest;
        }

        // ── Pass 6: Chromatic Aberration ──────────────────────────
        if (chromaticStr > 0.001f) {
            GpuTextureView chDest = (composited == pingView) ? pongView : pingView;
            runPass(encoder, chromaticPipe, composited, dummyBloom, chDest, "Kill Chromatic");
            composited = chDest;
        }

        // ── Pass 7a: Black Hole Center (stages 3-5) ──────────────
        if (bhRadiusUV > 0.002f && bhStage >= 3 && bhStage <= 5) {
            GpuTextureView bhDest = (composited == pingView) ? pongView : pingView;
            runPass(encoder, blackHolePipe, composited, dummyBloom, bhDest, "Kill BH Center");
            composited = bhDest;
        }

        // ── Pass 7b: Glow Flash (stage 7) ────────────────────────
        if (bhStage == 7) {
            GpuTextureView gfDest = (composited == pingView) ? pongView : pingView;
            runPass(encoder, glowFlashPipe, composited, dummyBloom, gfDest, "Kill Glow Flash");
            composited = gfDest;
        }

        // ── Pass 7c: Flash Screen (stages 7-8) ───────────────────
        if (bhStage == 7 || bhStage == 8) {
            GpuTextureView fsDest = (composited == pingView) ? pongView : pingView;
            runPass(encoder, flashScreenPipe, composited, dummyBloom, fsDest, "Kill Flash Screen");
            composited = fsDest;
        }

        // ── Pass 7d: Shockwave (stage 8) ─────────────────────────
        if (bhStage == 8) {
            GpuTextureView swDest = (composited == pingView) ? pongView : pingView;
            runPass(encoder, shockwavePipe, composited, dummyBloom, swDest, "Kill Shockwave");
            composited = swDest;
        }

        // ── Pass 7e: Temporal Afterimage (stage 8) ───────────────
        if (bhStage == 8) {
            // Ping-pong the history buffers: the pass reads last frame's
            // result and writes the other buffer, so the full-resolution copy
            // that used to update the history every frame is gone.
            GpuTextureView aiDest = history2.getColorTextureView();
            runPass(encoder, afterimagePipe, composited,
                    history1.getColorTextureView(), aiDest, "Kill Afterimage");
            composited = aiDest;

            TextureTarget swap = history1;
            history1 = history2;
            history2 = swap;
        }

        // ── Pass 8: ACES Tone Mapping → Main FB ──────────────────
        runPass(encoder, acesPipe, composited, dummyBloom, null, "Kill ACES");
    }
}
