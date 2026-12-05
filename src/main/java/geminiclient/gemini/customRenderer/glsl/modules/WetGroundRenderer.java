package geminiclient.gemini.customRenderer.glsl.modules;

import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.buffers.Std140SizeCalculator;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import geminiclient.gemini.customRenderer.GeminiRenderPipelines;
import geminiclient.gemini.customRenderer.GeminiRenderTargets;
import geminiclient.gemini.customRenderer.glsl.CustomRendererRegistry;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static geminiclient.gemini.base.MinecraftInstance.mc;
import static geminiclient.gemini.utils.ResourceLocationUtils.getIdentifier;

/**
 * Rain-soaked ground with screen-space reflections and water ripples.
 *
 * <p>Two passes, both hung off the end of the level render where the depth
 * buffer is still intact (the GUI clears it):</p>
 * <ol>
 *   <li><b>Reflection</b> — a half-resolution pass that reads the frame colour
 *       and depth directly, reconstructs world position and a depth-derived
 *       normal, keeps only upward-facing surfaces, perturbs the normal with
 *       rain-drop and footstep rings, and marches the reflected ray through
 *       screen space. It writes a premultiplied layer: rgb = reflection *
 *       amount + sheen, a = amount + wet darkening.</li>
 *   <li><b>Composite</b> — a full-resolution pass that blends that layer over
 *       the frame with {@code ONE, ONE_MINUS_SRC_ALPHA}. Folding the wet
 *       darkening into the alpha makes the blend reproduce
 *       {@code scene * (1 - darken) * (1 - amount) + reflection * amount}
 *       without ever copying the full-resolution scene, and the reflection
 *       ray-march only touches a quarter of the pixels.</li>
 * </ol>
 *
 * <p>Wetness is a frame-rate independent state: it rises with
 * {@code Level#getRainLevel} while it rains and dries at the configured speed
 * afterwards. Splash rings come from the local player and nearby living
 * entities; a splash is emitted whenever a walker has travelled far enough on
 * the ground, plus one stronger ring on touchdown.</p>
 */
public final class WetGroundRenderer {

    private static final Logger LOGGER = LoggerFactory.getLogger(WetGroundRenderer.class);

    private static final String SHADER = "core/wet_ground";

    /** Splash slots handed to the shader. */
    private static final int MAX_SPLASHES = 12;

    /** Seconds a splash ring lives, and how fast it expands (blocks/sec). */
    private static final float SPLASH_MAX_AGE = 1.6f;
    private static final float SPLASH_SPEED = 2.2f;

    /** Slope scale that turns the ripple gradients into a normal tilt. */
    private static final float NORMAL_SCALE = 0.020f;

    private static final float NEAR_PLANE = 0.05f;

    /** Distance between two footstep splashes. */
    private static final double STEP_DISTANCE = 0.85;
    private static final double ENTITY_RANGE_SQ = 24.0 * 24.0;

    // ── Uniform layout (36 × vec4 = 576 bytes) ─────────────────────

    private static final int UNIFORM_SIZE = new Std140SizeCalculator()
            .putVec4()  // Params:        fbW, fbH, time, wetness
            .putVec4()  // CameraPos:     xyz, near
            .putVec4()  // CamRight:      xyz, far
            .putVec4()  // CamUp:         xyz, tanHalfFov
            .putVec4()  // CamForward:    xyz, aspect
            .putVec4()  // Look:          reflection, ripple, maxDistance, steps
            .putVec4()  // Weather:       rain, puddleAmount, puddleScale, wetDarken
            .putVec4()  // Ripple:        rainScale, rainSpeed, 0, 0
            .putVec4()  // Sky:           fog rgb, skyReflection
            .putVec4()  // Misc:          zeroToOne, normalScale, splashSpeed, splashMaxAge
            .putVec4()  // Tint:          rgb, tintMix
            .putVec4()  // StabilizedEye: xyz = virtual eye for reflection, w = blend
            .putVec4().putVec4().putVec4().putVec4().putVec4().putVec4()
            .putVec4().putVec4().putVec4().putVec4().putVec4().putVec4()  // SplashPos[12]
            .putVec4().putVec4().putVec4().putVec4().putVec4().putVec4()
            .putVec4().putVec4().putVec4().putVec4().putVec4().putVec4()  // SplashData[12]
            .get();

    // ── Pipelines ──────────────────────────────────────────────────

    /** Writes a premultiplied reflection layer; no blend needed. */
    public static final RenderPipeline WET_GROUND_PIPE = RenderPipeline.builder(
                    RenderPipelines.POST_PROCESSING_SNIPPET)
            .withLocation(getIdentifier("pipeline/wet_ground"))
            .withVertexShader(getIdentifier(SHADER))
            .withFragmentShader(getIdentifier(SHADER))
            .withBindGroupLayout(GeminiRenderPipelines.uniformAndSamplers(
                    "WetGroundUniforms", "SceneSampler", "DepthSampler"))
            .withColorTargetState(ColorTargetState.DEFAULT)
            .withCull(false)
            .build();

    /**
     * Premultiplied-alpha blend: the reflection layer is added on top and the
     * destination is multiplied by {@code 1 - alpha}, which is where both the
     * reflection mix and the wet darkening come from. The alpha factors keep
     * the frame's own alpha channel untouched.
     */
    private static final ColorTargetState COMPOSITE_BLEND = new ColorTargetState(
            new BlendFunction(BlendFactor.ONE, BlendFactor.ONE_MINUS_SRC_ALPHA,
                    BlendFactor.ZERO, BlendFactor.ONE));

    public static final RenderPipeline WET_GROUND_COMPOSITE_PIPE = RenderPipeline.builder(
                    RenderPipelines.POST_PROCESSING_SNIPPET)
            .withLocation(getIdentifier("pipeline/wet_ground_composite"))
            .withVertexShader(getIdentifier(SHADER))
            .withFragmentShader(getIdentifier("core/wet_ground_composite"))
            .withBindGroupLayout(GeminiRenderPipelines.samplers("ReflectionSampler"))
            .withColorTargetState(COMPOSITE_BLEND)
            .withCull(false)
            .build();

    // ── GPU resources ──────────────────────────────────────────────

    private static GpuBuffer uniforms;
    private static TextureTarget reflectionTarget;

    // ── Wetness / ripple state ─────────────────────────────────────

    private static final long TIME_ORIGIN_NANOS = System.nanoTime();

    private static float wetState;
    private static long lastFrameNanos;
    private static boolean loggedActive;

    private static final float[] splashX = new float[MAX_SPLASHES];
    private static final float[] splashY = new float[MAX_SPLASHES];
    private static final float[] splashZ = new float[MAX_SPLASHES];
    private static final float[] splashAge = new float[MAX_SPLASHES];
    private static final float[] splashStrength = new float[MAX_SPLASHES];
    private static int splashCount;

    private static final Map<Integer, Walker> walkers = new HashMap<>();

    /** Scratch vectors: the basis is rebuilt every frame, no need to allocate. */
    private static final Vector3f CAM_FORWARD = new Vector3f();
    private static final Vector3f CAM_UP = new Vector3f();
    private static final Vector3f CAM_RIGHT = new Vector3f();

    /**
     * Virtual eye used for the reflection direction. The live camera climbs
     * with the player while jumping, which slides a planar screen-space mirror
     * across the ground. While airborne we hold the eye at the last grounded
     * height; when back on the ground it follows the camera again.
     */
    private static boolean virtualEyeInitialized;
    private static float virtualEyeX;
    private static float virtualEyeY;
    private static float virtualEyeZ;
    /** 0 = reflection uses the live eye, 1 = fully stabilized virtual eye. */
    private static float eyeStabilize;
    /** Seconds spent continuously airborne, used to ignore tiny step-offs. */
    private static float airborneForSec;

    private WetGroundRenderer() {}

    /** Complete look for one frame. Distances are blocks, times are seconds. */
    public record Settings(
            boolean reflections,
            float reflectionStrength,
            int tintColor,
            float wetness,
            float wetDarkening,
            boolean wetAfterRain,
            float dryingSpeed,
            float puddleAmount,
            float puddleScale,
            float rippleStrength,
            boolean rainRipples,
            float rippleScale,
            boolean footstepRipples,
            float splashStrength,
            float skyReflection,
            float maxDistance,
            int steps,
            float resolutionScale
    ) {}

    // ── Registration ───────────────────────────────────────────────

    public static void registerPipeline(Consumer<RenderPipeline> registry) {
        registry.accept(WET_GROUND_PIPE);
        registry.accept(WET_GROUND_COMPOSITE_PIPE);
    }

    /**
     * Compile the passes into the active pipeline cache during the loading
     * screen, so the first rainstorm does not compile them in one frame.
     */
    public static void warmupPipelines() {
        try {
            if (RenderSystem.getCompiledPipelineNullable(WET_GROUND_PIPE) == null) {
                LOGGER.warn("[WetGround] Reflection pipeline did not compile during warmup; will retry lazily");
            }
            if (RenderSystem.getCompiledPipelineNullable(WET_GROUND_COMPOSITE_PIPE) == null) {
                LOGGER.warn("[WetGround] Composite pipeline did not compile during warmup; will retry lazily");
            }
        } catch (Throwable t) {
            LOGGER.warn("[WetGround] Pipeline warmup failed; will compile lazily", t);
        }
    }

    // ════════════════════════════════════════════════════════════════
    //  Rendering
    // ════════════════════════════════════════════════════════════════

    public static void render(Settings settings, Vector4f fogColor, float partialTick) {
        if (!CustomRendererRegistry.areShadersReady()) return;
        if (mc.level == null || mc.player == null || mc.gui.overlay() != null) return;

        RenderTarget fb = mc.gameRenderer.mainRenderTarget();
        if (fb.getColorTexture() == null || fb.getColorTextureView() == null) return;
        GpuTextureView depthView = fb.getDepthTextureView();
        if (depthView == null) return;

        Camera camera = mc.gameRenderer.mainCamera();
        if (camera == null) return;

        // Underwater / in lava the wet film is not visible and the pass would
        // only cost frames; the camera fluid is the authoritative test because
        // third-person can put the eye somewhere the player entity is not.
        FogType fluid = camera.getFluidInCamera();
        if (fluid == FogType.WATER || fluid == FogType.LAVA || fluid == FogType.POWDER_SNOW) {
            return;
        }

        int width = mc.getWindow().getWidth();
        int height = mc.getWindow().getHeight();
        if (width <= 0 || height <= 0) return;

        // ── Frame state ────────────────────────────────────────────
        long now = System.nanoTime();
        float delta = lastFrameNanos == 0L
                ? 0f
                : Math.clamp((now - lastFrameNanos) / 1_000_000_000f, 0f, 0.1f);
        lastFrameNanos = now;

        float rain = Math.clamp(mc.level.getRainLevel(partialTick), 0f, 1f);
        updateWetness(settings, rain, delta);
        float wetness = wetState * settings.wetness();

        ageSplashes(delta);
        updateWalkers(settings, wetState);

        if (wetness <= 0.01f) return;

        if (!loggedActive) {
            loggedActive = true;
            LOGGER.info("[WetGround] pass active (wetness={}, rain={})", wetness, rain);
        }

        // The reflection is a low-frequency signal: running it below native
        // resolution cuts the ray-march pixel count by 4x (half) or 16x
        // (quarter), and the composite upsamples it with the bilinear filter.
        float scale = Math.clamp(settings.resolutionScale(), 0.25f, 1f);
        int lowWidth = Math.max(1, Math.round(width * scale));
        int lowHeight = Math.max(1, Math.round(height * scale));
        ensureResources(lowWidth, lowHeight);

        // ── Camera basis ───────────────────────────────────────────
        Vec3 eye = camera.position();
        float camX = (float) eye.x;
        float camY = (float) eye.y;
        float camZ = (float) eye.z;

        // The jump-driven eye motion is removed from the reflection direction
        // so a planar mirror stays glued to the ground instead of swimming.
        updateVirtualEye(camX, camY, camZ, delta);

        var rotation = camera.rotation();
        Vector3f forward = rotation.transform(CAM_FORWARD.set(0f, 0f, -1f));
        Vector3f up = rotation.transform(CAM_UP.set(0f, 1f, 0f));
        Vector3f right = rotation.transform(CAM_RIGHT.set(1f, 0f, 0f));

        // Looking above the horizon by more than half the vertical FOV means
        // no ground is on screen at all — skip the copy and the pass.
        float halfFovRad = (float) Math.toRadians(camera.getFov()) * 0.5f;
        float pitchRad = (float) Math.asin(Math.clamp(-forward.y, -1f, 1f));
        if (pitchRad < -(halfFovRad + 0.10f)) {
            return;
        }

        float tanHalfFov = (float) Math.tan(Math.toRadians(camera.getFov()) * 0.5);
        float aspect = (float) width / (float) height;
        // Matches Camera#prepare: renderDistance(blocks) * 4, or the cloud range.
        float farPlane = Math.max(
                mc.options.getEffectiveRenderDistance() * 16f * 4f,
                mc.options.cloudRange().get() * 16f);

        float fogR = fogColor != null ? fogColor.x : 0.55f;
        float fogG = fogColor != null ? fogColor.y : 0.62f;
        float fogB = fogColor != null ? fogColor.z : 0.72f;

        // The fog colour is a sky colour, not a radiance. Used at face value it
        // paints the same pale sky reflection on the water at midnight as at
        // noon: a flat bright sheet with a hard lower edge, exactly the "split"
        // in the night frame. The camera fog colour is not time-modulated, so
        // expose it here the same way the volumetric fog does. Only the sky
        // fallback and the sheen use it — a real screen-space hit already
        // samples the night-lit scene.
        float night = Math.clamp(mc.level.getSkyDarken() / 11f, 0f, 1f);
        float exposure = Math.clamp(1f - 0.72f * night, 0.28f, 1f);
        fogR *= exposure;
        fogG *= exposure;
        fogB *= exposure;

        float[] tint = rgb(settings.tintColor());

        float time = (now - TIME_ORIGIN_NANOS) / 1_000_000_000f;
        float zeroToOne = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne() ? 1f : 0f;

        // ── Write the uniform block ────────────────────────────────
        try (GpuBufferSlice.MappedView view = uniforms.map(false, true)) {
            Std140Builder b = Std140Builder.intoBuffer(view.data());
            b.putVec4(lowWidth, lowHeight, time, wetness);
            b.putVec4(camX, camY, camZ, NEAR_PLANE);
            b.putVec4(right.x, right.y, right.z, farPlane);
            b.putVec4(up.x, up.y, up.z, tanHalfFov);
            b.putVec4(forward.x, forward.y, forward.z, aspect);
            b.putVec4(settings.reflections() ? settings.reflectionStrength() : 0f,
                    settings.rippleStrength(), settings.maxDistance(), settings.steps());
            b.putVec4(settings.rainRipples() ? rain : 0f,
                    settings.puddleAmount(), settings.puddleScale(), settings.wetDarkening());
            b.putVec4(settings.rippleScale(), 0.9f, splashCount, 0f);
            b.putVec4(fogR, fogG, fogB, settings.skyReflection());
            b.putVec4(zeroToOne, NORMAL_SCALE, SPLASH_SPEED, SPLASH_MAX_AGE);
            b.putVec4(tint[0], tint[1], tint[2], 0.18f);
            b.putVec4(virtualEyeX, virtualEyeY, virtualEyeZ, eyeStabilize);

            for (int i = 0; i < MAX_SPLASHES; i++) {
                if (i < splashCount) {
                    b.putVec4(splashX[i], splashY[i], splashZ[i], splashAge[i]);
                } else {
                    b.putVec4(0f, 0f, 0f, -1f);
                }
            }
            for (int i = 0; i < MAX_SPLASHES; i++) {
                b.putVec4(i < splashCount ? splashStrength[i] : 0f, 0f, 0f, 0f);
            }
        }

        // ── Reflection pass (half resolution) ──────────────────────
        // The frame colour is read directly: this pass writes to its own
        // target, so there is no copy and no read/write hazard.
        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        try (RenderPass pass = encoder.createRenderPass(
                () -> "WetGround reflection",
                reflectionTarget.getColorTextureView(), Optional.empty())) {
            pass.setPipeline(RenderSystem.getCompiledPipeline(WET_GROUND_PIPE));
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("WetGroundUniforms", uniforms);
            pass.setUniform("SceneSampler", fb.getColorTextureView(),
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            pass.setUniform("DepthSampler", depthView,
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
            pass.draw(3, 1, 0, 0);
        }

        // ── Composite (one blended write) ──────────────────────────
        try (RenderPass pass = encoder.createRenderPass(
                () -> "WetGround composite", fb.getColorTextureView(), Optional.empty())) {
            pass.setPipeline(RenderSystem.getCompiledPipeline(WET_GROUND_COMPOSITE_PIPE));
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("ReflectionSampler", reflectionTarget.getColorTextureView(),
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            pass.draw(3, 1, 0, 0);
        }
    }

    // ════════════════════════════════════════════════════════════════
    //  Reflection eye stabilization
    // ════════════════════════════════════════════════════════════════

    /**
     * Keep the mirror's virtual eye at the last grounded height while the
     * player is airborne. A planar screen-space reflection is only stable for
     * a fixed eye: letting the live eye climb with a jump changes the
     * reflected ray every frame and the reflected scene slides over the floor.
     *
     * <p>We still need real vertical motion when the player genuinely changes
     * level (stairs, slopes, riding an elevator), so the virtual eye follows
     * the camera whenever it is grounded or has been airborne only briefly.
     * Stabilization kicks in after {@link #AIRBORNE_GRACE_SEC} in the air and
     * eases in over {@link #STABILIZE_RAMP_SEC} to avoid a visible snap at the
     * moment of take-off.</p>
     */
    private static final float AIRBORNE_GRACE_SEC = 0.12f;
    private static final float STABILIZE_RAMP_SEC = 0.18f;

    private static void updateVirtualEye(float camX, float camY, float camZ, float delta) {
        boolean airborne = mc.player != null && !mc.player.onGround();

        if (!virtualEyeInitialized) {
            virtualEyeInitialized = true;
            virtualEyeX = camX;
            virtualEyeY = camY;
            virtualEyeZ = camZ;
            airborneForSec = 0f;
            eyeStabilize = 0f;
            return;
        }

        // Horizontal motion always tracks the camera — only vertical drift is
        // stabilized, so turning and strafing keep their correct parallax.
        virtualEyeX = camX;
        virtualEyeZ = camZ;

        if (airborne) {
            airborneForSec += delta;
            if (airborneForSec >= AIRBORNE_GRACE_SEC) {
                // Sustained jump: ramp to a fully fixed eye at the last
                // grounded height, so the planar mirror stops swimming.
                eyeStabilize = Math.min(1f, eyeStabilize + delta / STABILIZE_RAMP_SEC);
                // virtualEyeY stays frozen at the last grounded value.
            } else {
                // Brief step-off: follow normally so small ledges look natural.
                eyeStabilize = Math.max(0f, eyeStabilize - delta / STABILIZE_RAMP_SEC);
                virtualEyeY = camY;
            }
        } else {
            // Grounded: re-arm for the next jump. The live eye is back near the
            // frozen height on landing, so releasing the stabilization is smooth.
            airborneForSec = 0f;
            eyeStabilize = Math.max(0f, eyeStabilize - delta / STABILIZE_RAMP_SEC);
            virtualEyeY = camY;
        }
    }

    // ════════════════════════════════════════════════════════════════
    //  Wetness
    // ════════════════════════════════════════════════════════════════

    private static void updateWetness(Settings settings, float rain, float delta) {
        if (!settings.wetAfterRain()) {
            // Follow the weather directly; the ground dries the moment rain stops.
            wetState = rain;
            return;
        }
        if (rain >= wetState) {
            // Soaking takes a moment, so a rain shower ramps in instead of snapping.
            wetState = Math.min(rain, wetState + delta * 0.45f);
        } else {
            wetState = Math.max(0f, wetState - delta * settings.dryingSpeed() * 0.25f);
        }
    }

    // ════════════════════════════════════════════════════════════════
    //  Splash rings
    // ════════════════════════════════════════════════════════════════

    private static void ageSplashes(float delta) {
        int write = 0;
        for (int i = 0; i < splashCount; i++) {
            float age = splashAge[i] + delta;
            if (age >= SPLASH_MAX_AGE) continue;

            splashX[write] = splashX[i];
            splashY[write] = splashY[i];
            splashZ[write] = splashZ[i];
            splashAge[write] = age;
            splashStrength[write] = splashStrength[i];
            write++;
        }
        splashCount = write;
    }

    private static void emitSplash(float x, float y, float z, float strength) {
        if (strength <= 0.001f) return;

        if (splashCount >= MAX_SPLASHES) {
            // Recycle the oldest ring rather than dropping the new splash: the
            // freshest impact is the one the player is looking at.
            int oldest = 0;
            for (int i = 1; i < splashCount; i++) {
                if (splashAge[i] > splashAge[oldest]) oldest = i;
            }
            splashX[oldest] = x;
            splashY[oldest] = y;
            splashZ[oldest] = z;
            splashAge[oldest] = 0f;
            splashStrength[oldest] = strength;
            return;
        }

        int slot = splashCount++;
        splashX[slot] = x;
        splashY[slot] = y;
        splashZ[slot] = z;
        splashAge[slot] = 0f;
        splashStrength[slot] = strength;
    }

    private static void updateWalkers(Settings settings, float wetState) {
        if (mc.level == null || mc.player == null) return;
        if (!settings.footstepRipples() || wetState <= 0.08f) return;

        long now = System.currentTimeMillis();
        updateWalker(mc.player, settings, now, true);

        for (Entity entity : mc.level.entitiesForRendering()) {
            if (entity == mc.player || !(entity instanceof LivingEntity living)) continue;
            if (living.isInvisible() || !living.isAlive()) continue;
            if (entity.distanceToSqr(mc.player.getX(), mc.player.getY(), mc.player.getZ())
                    > ENTITY_RANGE_SQ) {
                continue;
            }
            updateWalker(living, settings, now, false);
        }

        walkers.entrySet().removeIf(entry -> now - entry.getValue().lastSeenMs > 5_000L);
    }

    private static void updateWalker(LivingEntity entity, Settings settings,
                                     long now, boolean local) {
        Walker walker = walkers.computeIfAbsent(entity.getId(), id -> new Walker());
        walker.lastSeenMs = now;

        double x = entity.getX();
        double y = entity.getY();
        double z = entity.getZ();
        boolean onGround = entity.onGround();

        if (!walker.initialized) {
            walker.initialized = true;
            walker.lastX = walker.emitX = x;
            walker.lastY = walker.emitY = y;
            walker.lastZ = walker.emitZ = z;
            walker.wasOnGround = onGround;
            return;
        }

        double dx = x - walker.lastX;
        double dz = z - walker.lastZ;

        // A teleport or respawn must not smear a wake across the world.
        if (dx * dx + dz * dz > 64.0 || Math.abs(y - walker.lastY) > 4.0) {
            walker.lastX = walker.emitX = x;
            walker.lastY = walker.emitY = y;
            walker.lastZ = walker.emitZ = z;
            walker.wasOnGround = onGround;
            return;
        }

        // Horizontal speed in blocks per second, from the entity's own motion
        // vector (per tick), not from the frame delta — the latter spikes on
        // the one frame out of three where a 20 TPS entity actually moves.
        Vec3 motion = entity.getDeltaMovement();
        float speed = (float) Math.sqrt(motion.x * motion.x + motion.z * motion.z) * 20f;

        double stepX = x - walker.emitX;
        double stepZ = z - walker.emitZ;
        double sinceSplash = Math.sqrt(stepX * stepX + stepZ * stepZ);
        boolean cooldown = now - walker.lastEmitMs > 70L;

        // Local footsteps need solid ground; remote entities are only gated by
        // the shader's vertical check, because their onGround flag is not
        // simulated locally and a remote player's deltaMovement is usually zero
        // (position packets move it, not velocity).
        boolean canStep = local ? onGround : true;
        boolean moving = canStep && sinceSplash > STEP_DISTANCE && (!local || speed > 0.6f);
        boolean landed = local && !walker.wasOnGround && onGround && speed > 0.2f;

        if (cooldown && (moving || landed)) {
            float strength;
            if (landed) {
                strength = 1.15f;
            } else if (local) {
                strength = Math.clamp(speed / 5.5f, 0.28f, 1.0f);
            } else {
                strength = 0.70f;
            }
            emitSplash((float) x, (float) y + 0.02f, (float) z,
                    strength * settings.splashStrength());
            walker.emitX = x;
            walker.emitY = y;
            walker.emitZ = z;
            walker.lastEmitMs = now;
        }

        walker.lastX = x;
        walker.lastY = y;
        walker.lastZ = z;
        walker.wasOnGround = onGround;
    }

    private static final class Walker {
        double lastX;
        double lastY;
        double lastZ;
        double emitX;
        double emitY;
        double emitZ;
        boolean initialized;
        boolean wasOnGround;
        long lastEmitMs;
        long lastSeenMs;
    }

    // ════════════════════════════════════════════════════════════════
    //  Resources / helpers
    // ════════════════════════════════════════════════════════════════

    private static void ensureResources(int width, int height) {
        if (uniforms == null) {
            uniforms = RenderSystem.getDevice().createBuffer(
                    () -> "Gemini WetGround Uniforms",
                    GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_UNIFORM,
                    UNIFORM_SIZE);
        }
        if (reflectionTarget == null) {
            reflectionTarget = GeminiRenderTargets.colorTarget(
                    "WetGroundReflection", width, height, false);
        } else if (reflectionTarget.width != width || reflectionTarget.height != height) {
            reflectionTarget.resize(width, height);
        }
    }

    public static void destroy() {
        if (uniforms != null) {
            uniforms.close();
            uniforms = null;
        }
        reflectionTarget = null;
        wetState = 0f;
        lastFrameNanos = 0L;
        loggedActive = false;
        splashCount = 0;
        walkers.clear();
        virtualEyeInitialized = false;
        airborneForSec = 0f;
        eyeStabilize = 0f;
    }

    private static float[] rgb(int argb) {
        return new float[]{
                ((argb >> 16) & 0xFF) / 255f,
                ((argb >> 8) & 0xFF) / 255f,
                (argb & 0xFF) / 255f
        };
    }
}
