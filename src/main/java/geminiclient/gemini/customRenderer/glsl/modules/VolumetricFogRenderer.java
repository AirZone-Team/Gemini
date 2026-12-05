package geminiclient.gemini.customRenderer.glsl.modules;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.buffers.Std140SizeCalculator;
import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import geminiclient.gemini.customRenderer.GeminiRenderPipelines;
import geminiclient.gemini.customRenderer.GeminiTesselator;
import geminiclient.gemini.customRenderer.glsl.CustomRendererRegistry;
import net.minecraft.client.Camera;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

import java.util.Optional;
import java.util.Random;
import java.util.function.Consumer;

import static geminiclient.gemini.base.MinecraftInstance.mc;
import static geminiclient.gemini.utils.ResourceLocationUtils.getIdentifier;

/**
 * World-space volumetric fog built from real 3D volume meshes.
 *
 * <p>Every layer is a box mesh in the level — there are no billboards and no
 * screen-space fog pass:</p>
 * <ul>
 *   <li><b>Atmosphere</b>: one large camera-centred volume that the player is
 *       inside. Its fragments ray-march the world-space density field from the
 *       eye to the far face, and the scene depth buffer ends each ray.</li>
 *   <li><b>Fog volumes</b>: a handful of smaller boxes scattered through the
 *       world. Each one has its own centre, extents and opacity, drifts with
 *       the wind, parallaxes, is depth-tested against terrain, and is rendered
 *       with the same volume shader.</li>
 * </ul>
 *
 * <p>For a convex box, only the faces on the far side of the camera are drawn;
 * those faces tile the box's screen area exactly once, so a volume never
 * double-blends itself. When the camera is outside, the shader intersects the
 * view ray with the box to find the entry point; when it is inside, the entry
 * is the eye.</p>
 */
public final class VolumetricFogRenderer {

    private static final String VOLUME_VSH = "core/volumetric_fog";
    private static final String VOLUME_FSH = "core/volumetric_fog";

    /** Main atmosphere plus up to 16 drifting fog volumes. */
    private static final int MAX_FOG_VOLUMES = 16;

    // ── Uniform layout (8 × vec4 = 128 bytes) ──────────────────────

    private static final int UNIFORM_SIZE = new Std140SizeCalculator()
            .putVec4()  // Params:        time, near, far, zeroToOne
            .putVec4()  // CameraPos:     xyz, 0
            .putVec4()  // VolumeCenter:  xyz (camera-relative), 0
            .putVec4()  // VolumeExtents: half xyz, 0
            .putVec4()  // FogParams:     density, heightFalloff, baseHeightOffset, visibility
            .putVec4()  // NoiseParams:   scale, windDirX, windDirZ, speed
            .putVec4()  // ColorParams:   rgb, opacity
            .putVec4()  // MiscParams:    steps, noiseStrength, nearHaze, boundaryStart
            .get();

    // ── Pipeline ───────────────────────────────────────────────────

    private static final ColorTargetState FOG_BLEND = new ColorTargetState(new BlendFunction(
            BlendFactor.SRC_ALPHA, BlendFactor.ONE_MINUS_SRC_ALPHA,
            BlendFactor.ONE, BlendFactor.ONE_MINUS_SRC_ALPHA));

    public static final RenderPipeline VOLUME_PIPE = RenderPipeline.builder(
                    GeminiRenderPipelines.MATRICES_PROJECTION_SNIPPET)
            .withLocation(getIdentifier("pipeline/volumetric_fog_volume"))
            .withVertexShader(getIdentifier(VOLUME_VSH))
            .withFragmentShader(getIdentifier(VOLUME_FSH))
            .withBindGroupLayout(GeminiRenderPipelines.uniformAndSamplers(
                    "FogUniforms", "DepthSampler"))
            .withVertexBinding(0, DefaultVertexFormat.POSITION)
            .withPrimitiveTopology(PrimitiveTopology.QUADS)
            .withColorTargetState(FOG_BLEND)
            .withCull(false)
            .build();

    // ── GPU resources ──────────────────────────────────────────────

    private static GpuBuffer[] volumeUniforms = new GpuBuffer[0];

    // ── Drifting fog volume state ──────────────────────────────────

    private static FogVolume[] fogVolumes = new FogVolume[0];
    private static int[] fogOrder = new int[0];
    private static long lastVolumeNanos;
    private static float lastVolumeSize = -1f;

    private VolumetricFogRenderer() {}

    /** Complete look for one frame. Distances are blocks. */
    public record Settings(
            float time,
            float radius,
            float height,
            float density,
            float visibility,
            float heightOffset,
            float heightFalloff,
            float noiseScale,
            float noiseStrength,
            float windSpeed,
            float nearHaze,
            int steps,
            float boundaryStart,
            int fogColor,
            int volumeCount,
            float volumeSize,
            float volumeOpacity,
            float ambient
    ) {}

    /** One volume's draw range in the shared vertex buffer. */
    private record DrawRange(int firstIndex, int indexCount, int uniformIndex) {}

    // ── Registration ───────────────────────────────────────────────

    public static void registerPipeline(Consumer<RenderPipeline> registry) {
        registry.accept(VOLUME_PIPE);
    }

    // ════════════════════════════════════════════════════════════════
    //  Rendering
    // ════════════════════════════════════════════════════════════════

    public static void render(PoseStack poseStack, Settings settings) {
        if (!CustomRendererRegistry.areShadersReady()) return;

        Camera camera = mc.gameRenderer.mainCamera();
        if (camera == null) return;

        RenderTarget fb = mc.gameRenderer.mainRenderTarget();
        if (fb.getColorTextureView() == null) return;
        GpuTextureView depthView = fb.getDepthTextureView();
        if (depthView == null) return;

        int volumeCount = Math.clamp(settings.volumeCount(), 0, MAX_FOG_VOLUMES);
        if (settings.volumeOpacity() <= 0.001f) {
            volumeCount = 0;
        }
        ensureUniforms(volumeCount + 1);

        Vector3f camPos = camera.position().toVector3f();
        float radius = Math.max(settings.radius(), 1f);
        float halfHeight = Math.max(settings.height(), 1f) * 0.5f;

        ensureFogVolumes(volumeCount);
        updateFogVolumes(camPos, radius, halfHeight, settings.windSpeed(),
                settings.volumeSize());
        sortFogVolumes(camPos);

        // ── Build every volume's far faces into one buffer ─────────
        BufferBuilder buffer = GeminiTesselator.getInstance()
                .begin(PrimitiveTopology.QUADS, DefaultVertexFormat.POSITION);

        DrawRange[] ranges = new DrawRange[volumeCount + 1];

        // Main atmosphere: centred on the camera, so every face is a far face.
        int quads = addFarFaces(buffer, 0f, 0f, 0f, radius, halfHeight, radius);
        int index = 0;
        ranges[0] = new DrawRange(0, quads * 6, 0);
        index += quads * 6;

        // Drifting volumes, far to near so alpha blending is correct.
        for (int i = 0; i < volumeCount; i++) {
            FogVolume volume = fogVolumes[fogOrder[i]];
            float cx = volume.x - camPos.x;
            float cy = volume.y - camPos.y;
            float cz = volume.z - camPos.z;

            int volumeQuads = addFarFaces(buffer, cx, cy, cz,
                    volume.sx, volume.sy, volume.sz);
            ranges[i + 1] = new DrawRange(index, volumeQuads * 6, i + 1);
            index += volumeQuads * 6;
        }

        if (index == 0) {
            return;
        }

        MeshData mesh = buffer.buildOrThrow();
        if (mesh.drawState().vertexCount() == 0) {
            mesh.close();
            return;
        }

        try {
            GpuBuffer vertices = GeminiTesselator.uploadVertexBuffer(
                    VOLUME_PIPE.getVertexFormatBinding(0), mesh.vertexBuffer());
            GpuBuffer indices;
            IndexType indexType;
            if (mesh.indexBuffer() == null) {
                RenderSystem.AutoStorageIndexBuffer autoIndices =
                        RenderSystem.getSequentialBuffer(mesh.drawState().primitiveTopology());
                indices = autoIndices.getBuffer(mesh.drawState().indexCount());
                indexType = autoIndices.type();
            } else {
                indices = GeminiTesselator.uploadIndexBuffer(
                        VOLUME_PIPE.getVertexFormatBinding(0), mesh.indexBuffer());
                indexType = mesh.drawState().indexType();
            }

            float[] rgb = rgb(settings.fogColor());
            // The module colour is a daylight look; the world may be at night,
            // in rain or inside a dark biome. The vanilla fog colour already
            // carries that exposure, so scale the preset by it instead of
            // painting a bright slab over a dark frame.
            float ambient = Math.clamp(settings.ambient(), 0.05f, 1.5f);
            rgb[0] *= ambient;
            rgb[1] *= ambient;
            rgb[2] *= ambient;
            float zeroToOne = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne() ? 1f : 0f;
            float farPlane = farPlane();

            // ── Write one uniform block per volume ─────────────────
            // The atmosphere is a finite box around the player. With the default
            // 20% edge fade its last few samples still carry visible density and
            // the volume ends on a bright shell, which reads as a hard horizontal
            // band over the horizon (very obvious at night). Give the atmosphere a
            // long fade so the density reaches zero well before the box face; the
            // drifting volumes keep the configured edge because they are small and
            // need to stay compact.
            float atmosphereFade = Math.min(settings.boundaryStart(), 0.5f);
            writeUniform(0, settings, camPos, 0f, 0f, 0f,
                    radius, halfHeight, radius, 1f, zeroToOne, farPlane, rgb, atmosphereFade);

            for (int i = 0; i < volumeCount; i++) {
                FogVolume volume = fogVolumes[fogOrder[i]];
                float cx = volume.x - camPos.x;
                float cy = volume.y - camPos.y;
                float cz = volume.z - camPos.z;

                float maxComp = Math.max(
                        Math.max(Math.abs(cx) / radius, Math.abs(cz) / radius),
                        Math.abs(cy) / halfHeight);
                float boundary = 1f - smoothstep(0.72f, 1.0f, maxComp);
                float opacity = settings.volumeOpacity() * volume.opacity * boundary;

                writeUniform(i + 1, settings, camPos, cx, cy, cz,
                        volume.sx, volume.sy, volume.sz, opacity, zeroToOne, farPlane, rgb,
                        settings.boundaryStart());
            }

            GpuBufferSlice transforms = RenderSystem.getDynamicUniforms().writeTransform(
                    new Matrix4f(poseStack.last().pose()),
                    new Vector4f(1f, 1f, 1f, 1f),
                    new Vector3f(),
                    new Matrix4f());

            CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
            try (RenderPass pass = encoder.createRenderPass(
                    () -> "VolumetricFog",
                    fb.getColorTextureView(),
                    Optional.empty())) {
                pass.setPipeline(RenderSystem.getCompiledPipeline(VOLUME_PIPE));
                RenderSystem.bindDefaultUniforms(pass);
                pass.setUniform("DynamicTransforms", transforms);
                pass.setUniform("DepthSampler", depthView,
                        RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
                pass.setVertexBuffer(0, vertices.slice());
                pass.setIndexBuffer(indices, indexType);

                for (DrawRange range : ranges) {
                    if (range == null || range.indexCount() == 0) continue;
                    pass.setUniform("FogUniforms", volumeUniforms[range.uniformIndex()]);
                    pass.drawIndexed(range.indexCount(), 1, range.firstIndex(), 0, 0);
                }
            }
        } finally {
            mesh.close();
        }
    }

    private static void writeUniform(int slot, Settings settings, Vector3f camPos,
                                     float cx, float cy, float cz,
                                     float sx, float sy, float sz,
                                     float opacity, float zeroToOne, float farPlane,
                                     float[] rgb, float fadeStart) {
        try (GpuBufferSlice.MappedView view = uniform(slot).map(false, true)) {
            Std140Builder.intoBuffer(view.data())
                    .putVec4(settings.time(), 0.05f, farPlane, zeroToOne)
                    .putVec4(camPos.x, camPos.y, camPos.z, 0f)
                    .putVec4(cx, cy, cz, 0f)
                    // w = radial position where the density starts to fade. A
                    // per-volume value instead of one global edge setting: the
                    // atmosphere needs a long fade, the small drifting volumes
                    // do not.
                    .putVec4(sx, sy, sz, fadeStart)
                    .putVec4(settings.density(), settings.heightFalloff(),
                            settings.heightOffset(), settings.visibility())
                    .putVec4(settings.noiseScale(), 0.85f, 0.45f, settings.windSpeed())
                    .putVec4(rgb[0], rgb[1], rgb[2], opacity)
                    .putVec4(settings.steps(), settings.noiseStrength(),
                            settings.nearHaze(), settings.boundaryStart());
        }
    }

    // ════════════════════════════════════════════════════════════════
    //  Box geometry: far faces only
    // ════════════════════════════════════════════════════════════════

    /**
     * Adds the faces of the box that lie on the far side of the camera.
     *
     * <p>The camera is at the origin of this space.  A face is a far face when
     * its outward normal points away from the camera, i.e. the dot product of
     * the normal and the face centre is positive.  For a camera inside the box
     * all six qualify; outside, only the three far ones do.  The far faces of a
     * convex box tile its screen projection exactly once, so the volume blends
     * itself correctly without culling or depth sorting.</p>
     *
     * @return number of quads added
     */
    private static int addFarFaces(BufferBuilder buffer,
                                   float cx, float cy, float cz,
                                   float sx, float sy, float sz) {
        int quads = 0;

        if (cx + sx > 0f) {
            addQuad(buffer,
                    cx + sx, cy - sy, cz - sz,
                    cx + sx, cy - sy, cz + sz,
                    cx + sx, cy + sy, cz + sz,
                    cx + sx, cy + sy, cz - sz);
            quads++;
        }
        if (cx - sx < 0f) {
            addQuad(buffer,
                    cx - sx, cy - sy, cz - sz,
                    cx - sx, cy + sy, cz - sz,
                    cx - sx, cy + sy, cz + sz,
                    cx - sx, cy - sy, cz + sz);
            quads++;
        }
        if (cy + sy > 0f) {
            addQuad(buffer,
                    cx - sx, cy + sy, cz - sz,
                    cx + sx, cy + sy, cz - sz,
                    cx + sx, cy + sy, cz + sz,
                    cx - sx, cy + sy, cz + sz);
            quads++;
        }
        if (cy - sy < 0f) {
            addQuad(buffer,
                    cx - sx, cy - sy, cz - sz,
                    cx - sx, cy - sy, cz + sz,
                    cx + sx, cy - sy, cz + sz,
                    cx + sx, cy - sy, cz - sz);
            quads++;
        }
        if (cz + sz > 0f) {
            addQuad(buffer,
                    cx - sx, cy - sy, cz + sz,
                    cx + sx, cy - sy, cz + sz,
                    cx + sx, cy + sy, cz + sz,
                    cx - sx, cy + sy, cz + sz);
            quads++;
        }
        if (cz - sz < 0f) {
            addQuad(buffer,
                    cx - sx, cy - sy, cz - sz,
                    cx - sx, cy + sy, cz - sz,
                    cx + sx, cy + sy, cz - sz,
                    cx + sx, cy - sy, cz - sz);
            quads++;
        }

        return quads;
    }

    private static void addQuad(BufferBuilder buffer,
                                float x1, float y1, float z1,
                                float x2, float y2, float z2,
                                float x3, float y3, float z3,
                                float x4, float y4, float z4) {
        buffer.addVertex(x1, y1, z1);
        buffer.addVertex(x2, y2, z2);
        buffer.addVertex(x3, y3, z3);
        buffer.addVertex(x4, y4, z4);
    }

    // ════════════════════════════════════════════════════════════════
    //  Drifting fog volumes
    // ════════════════════════════════════════════════════════════════

    private static final class FogVolume {
        float x;
        float y;
        float z;
        float sx;
        float sy;
        float sz;
        float opacity;
    }

    private static void ensureFogVolumes(int count) {
        if (fogVolumes.length == count) return;
        fogVolumes = new FogVolume[count];
        fogOrder = new int[count];
        for (int i = 0; i < count; i++) {
            fogVolumes[i] = new FogVolume();
        }
        lastVolumeNanos = 0L;
    }

    private static void updateFogVolumes(Vector3f camPos, float radius,
                                         float halfHeight, float windSpeed,
                                         float volumeSize) {
        long now = System.nanoTime();
        float delta = lastVolumeNanos == 0L
                ? 0f
                : Math.min(0.1f, Math.max(0f, (now - lastVolumeNanos) / 1_000_000_000f));
        lastVolumeNanos = now;

        if (fogVolumes.length == 0) return;

        // A size change reshapes every volume, so reseed the field.
        if (Math.abs(volumeSize - lastVolumeSize) > 0.001f) {
            lastVolumeSize = volumeSize;
            reseedFogVolumes(camPos, radius, halfHeight, volumeSize);
            return;
        }

        // A teleport must not drag the field across the map.
        for (FogVolume volume : fogVolumes) {
            if (Math.abs(volume.x - camPos.x) > radius * 4f
                    || Math.abs(volume.z - camPos.z) > radius * 4f
                    || Math.abs(volume.y - camPos.y) > halfHeight * 4f) {
                reseedFogVolumes(camPos, radius, halfHeight, volumeSize);
                return;
            }
        }

        if (delta > 0f) {
            float driftX = 0.85f * windSpeed * delta;
            float driftZ = 0.45f * windSpeed * delta;
            for (FogVolume volume : fogVolumes) {
                volume.x += driftX;
                volume.z += driftZ;

                float dx = volume.x - camPos.x;
                if (dx > radius) volume.x -= radius * 2f;
                else if (dx < -radius) volume.x += radius * 2f;

                float dz = volume.z - camPos.z;
                if (dz > radius) volume.z -= radius * 2f;
                else if (dz < -radius) volume.z += radius * 2f;

                float dy = volume.y - camPos.y;
                if (dy > halfHeight) volume.y -= halfHeight * 2f;
                else if (dy < -halfHeight) volume.y += halfHeight * 2f;
            }
        } else if (fogVolumes[0].sx <= 0f) {
            reseedFogVolumes(camPos, radius, halfHeight, volumeSize);
        }
    }

    private static void reseedFogVolumes(Vector3f camPos, float radius,
                                         float halfHeight, float volumeSize) {
        Random random = new Random();
        float base = Math.max(volumeSize, 1f) * 0.5f;
        for (FogVolume volume : fogVolumes) {
            volume.x = camPos.x + (random.nextFloat() * 2f - 1f) * radius * 0.8f;
            volume.y = camPos.y + (random.nextFloat() * 2f - 1f) * halfHeight * 0.8f;
            volume.z = camPos.z + (random.nextFloat() * 2f - 1f) * radius * 0.8f;

            float scale = 0.7f + random.nextFloat() * 0.6f;
            volume.sx = base * scale;
            volume.sy = base * scale * (0.6f + random.nextFloat() * 0.3f);
            volume.sz = base * scale * (0.8f + random.nextFloat() * 0.4f);
            volume.opacity = 0.5f + random.nextFloat() * 0.5f;
        }
    }

    private static void sortFogVolumes(Vector3f camPos) {
        int count = fogVolumes.length;
        for (int i = 0; i < count; i++) {
            fogOrder[i] = i;
        }
        for (int i = 1; i < count; i++) {
            int key = fogOrder[i];
            float keyDist = distanceSquared(fogVolumes[key], camPos);
            int j = i - 1;
            while (j >= 0 && distanceSquared(fogVolumes[fogOrder[j]], camPos) < keyDist) {
                fogOrder[j + 1] = fogOrder[j];
                j--;
            }
            fogOrder[j + 1] = key;
        }
    }

    private static float distanceSquared(FogVolume volume, Vector3f camPos) {
        float dx = volume.x - camPos.x;
        float dy = volume.y - camPos.y;
        float dz = volume.z - camPos.z;
        return dx * dx + dy * dy + dz * dz;
    }

    // ════════════════════════════════════════════════════════════════
    //  Resources / helpers
    // ════════════════════════════════════════════════════════════════

    private static void ensureUniforms(int count) {
        if (volumeUniforms.length >= count) return;
        GpuBuffer[] next = new GpuBuffer[count];
        System.arraycopy(volumeUniforms, 0, next, 0, volumeUniforms.length);
        volumeUniforms = next;
    }

    private static GpuBuffer uniform(int slot) {
        if (volumeUniforms[slot] == null) {
            volumeUniforms[slot] = RenderSystem.getDevice().createBuffer(
                    () -> "Gemini Volumetric Fog Uniforms " + slot,
                    GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_UNIFORM,
                    UNIFORM_SIZE);
        }
        return volumeUniforms[slot];
    }

    public static void destroy() {
        for (int i = 0; i < volumeUniforms.length; i++) {
            if (volumeUniforms[i] != null) {
                volumeUniforms[i].close();
                volumeUniforms[i] = null;
            }
        }
        fogVolumes = new FogVolume[0];
        fogOrder = new int[0];
        lastVolumeNanos = 0L;
        lastVolumeSize = -1f;
    }

    private static float farPlane() {
        return Math.max(
                mc.options.getEffectiveRenderDistance() * 16f * 4f,
                mc.options.cloudRange().get() * 16f);
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        float t = Math.clamp((x - edge0) / (edge1 - edge0), 0f, 1f);
        return t * t * (3f - 2f * t);
    }

    private static float[] rgb(int argb) {
        return new float[]{
                ((argb >> 16) & 0xFF) / 255f,
                ((argb >> 8) & 0xFF) / 255f,
                (argb & 0xFF) / 255f
        };
    }
}
