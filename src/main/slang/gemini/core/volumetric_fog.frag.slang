// Slang source of truth. Generated Minecraft GLSL is written to build/generated.
// GLSL-compatible spellings below are provided by Slang's compatibility module.
// ═══════════════════════════════════════════════════════════════════
//  Volumetric fog volume — fragment stage
//
//  Each fog volume is a real world-space box mesh.  The fragment finds the
//  ray/box segment (the camera may be inside or outside the box), ray-marches
//  the 3D density field through that segment, and stops at the scene depth.
//  Output is colour = average in-scatter, alpha = 1 - transmittance, blended
//  over the frame.  No billboards, no screen copy, no full-screen pass: the
//  only thing drawn is the box mesh itself.
//
//  The main atmospheric volume is simply the special case where the box is
//  centred on the camera (VolumeCenter = 0); the smaller drifting fog volumes
//  use the same shader with their own centre and extents.
//
//  Depth convention: Minecraft 26.3 uses a reversed-Z projection (device
//  depth 1 = near, 0 = far).  zeroToOne selects the backend's [0,1] range.
//
//  Uniforms (FogUniforms, std140, 128 bytes = 8 × vec4):
//    vec4 Params:        time(sec), near, far, zeroToOne
//    vec4 CameraPos:     xyz=camera world position, w=unused
//    vec4 VolumeCenter:  xyz=box centre in camera-relative space, w=unused
//    vec4 VolumeExtents: xyz=box half extents, w=radial fade start (0..1)
//    vec4 FogParams:     density, heightFalloff, baseHeightOffset, visibility
//    vec4 NoiseParams:   noiseScale, windDirX, windDirZ, windSpeed
//    vec4 ColorParams:   fogR, fogG, fogB, opacity
//    vec4 MiscParams:    steps, noiseStrength, nearHaze, boundaryStart
// ═══════════════════════════════════════════════════════════════════

uniform sampler2D DepthSampler;

layout(std140) uniform DynamicTransforms {
    mat4 ModelViewMat;
    mat4 TextureMat;
    vec4 ColorModulator;
    vec3 ModelOffset;
};

layout(std140) uniform Projection {
    mat4 ProjMat;
};

layout(std140) uniform FogUniforms {
    vec4 Params;
    vec4 CameraPos;
    vec4 VolumeCenter;
    vec4 VolumeExtents;
    vec4 FogParams;
    vec4 NoiseParams;
    vec4 ColorParams;
    vec4 MiscParams;
};

in vec3 vRelPos;
out vec4 fragColor;

// ── Hash / value noise ────────────────────────────────────────────

float hash31(vec3 p3) {
    p3 = fract(p3 * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

float valueNoise3(vec3 p) {
    vec3 i = floor(p);
    vec3 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);

    float n000 = hash31(i + vec3(0.0, 0.0, 0.0));
    float n100 = hash31(i + vec3(1.0, 0.0, 0.0));
    float n010 = hash31(i + vec3(0.0, 1.0, 0.0));
    float n110 = hash31(i + vec3(1.0, 1.0, 0.0));
    float n001 = hash31(i + vec3(0.0, 0.0, 1.0));
    float n101 = hash31(i + vec3(1.0, 0.0, 1.0));
    float n011 = hash31(i + vec3(0.0, 1.0, 1.0));
    float n111 = hash31(i + vec3(1.0, 1.0, 1.0));

    float nx00 = mix(n000, n100, f.x);
    float nx10 = mix(n010, n110, f.x);
    float nx01 = mix(n001, n101, f.x);
    float nx11 = mix(n011, n111, f.x);
    float nxy0 = mix(nx00, nx10, f.y);
    float nxy1 = mix(nx01, nx11, f.y);
    return mix(nxy0, nxy1, f.z);
}

float fbm3(vec3 p) {
    float base = valueNoise3(p);
    float detail = valueNoise3(p * 2.03 + vec3(19.1, 7.3, 3.7));
    return base * 0.65 + detail * 0.35;
}

// ── Depth → forward distance (reversed-Z) ────────────────────────

float linearDepth(float depth, float nearPlane, float farPlane, float zeroToOne) {
    if (zeroToOne > 0.5) {
        return (farPlane * nearPlane)
             / max(depth * (farPlane - nearPlane) + nearPlane, 0.0001);
    }
    float z = depth * 2.0 - 1.0;
    return (2.0 * farPlane * nearPlane)
         / max(z * (farPlane - nearPlane) + (farPlane + nearPlane), 0.0001);
}

// ── Density shaping ───────────────────────────────────────────────

float fogShape(vec3 worldPos, vec3 windOffset) {
    const float wrap = 16384.0;
    vec3 wrapped = vec3(
            mod(worldPos.x + wrap * 0.5, wrap) - wrap * 0.5,
            worldPos.y,
            mod(worldPos.z + wrap * 0.5, wrap) - wrap * 0.5);
    vec3 np = wrapped * NoiseParams.x + windOffset;
    float n = fbm3(np);
    float billow = n * n;
    return mix(1.0, 0.35 + 1.30 * billow, MiscParams.y);
}

[shader("fragment")]

void main() {
    // Camera-relative position of the fragment on the far box face.
    float boxDist = length(vRelPos);
    if (boxDist <= 0.001) {
        discard;
    }
    vec3 rayDir = vRelPos / boxDist;

    // The depth sample belongs to this pixel, so build its UV from the pixel
    // itself. Re-projecting vRelPos through ProjMat * ModelViewMat only agrees
    // with the rasterised pixel while the two matrices are the exact pair the
    // level was drawn with; view bob, a changed projection or a clipped box
    // face makes them disagree, and the depth lookup then reads a different
    // part of the screen. The clamp keeps the sample off the border texels,
    // whose repeated depth would stretch the fog into a band.
    vec2 depthSize = vec2(textureSize(DepthSampler, 0));
    vec2 screenUv = gl_FragCoord.xy / max(depthSize, vec2(1.0));
    screenUv = clamp(screenUv, vec2(0.5) / max(depthSize, vec2(1.0)),
                     1.0 - vec2(0.5) / max(depthSize, vec2(1.0)));

    float nearPlane = Params.y;
    float farPlane = Params.z;
    float depth = clamp(texture(DepthSampler, screenUv).r, 0.0, 1.0);
    bool isSky = depth <= 0.000001;

    // linearDepth() is the view-space Z of the scene, while the march below
    // runs along the view ray in Euclidean distance. On a wide frame the two
    // differ by up to ~25% at the screen edge; feeding Z into the segment
    // length ended the volume short of the terrain there, so the fog visibly
    // peeled away from the ground and from silhouettes towards the frame
    // border. Convert Z to the true ray distance with the projection scale.
    vec2 ndc = screenUv * 2.0 - 1.0;
    float projY = max(abs(ProjMat[1][1]), 1e-4);
    float projX = max(abs(ProjMat[0][0]), 1e-4);
    float tanHalf = 1.0 / projY;
    float aspect = projY / projX;
    float rayScale = length(vec3(ndc.x * aspect * tanHalf, ndc.y * tanHalf, 1.0));

    float sceneDist = farPlane;
    if (!isSky) {
        sceneDist = min(linearDepth(depth, nearPlane, farPlane, Params.w) * rayScale, farPlane);
    }

    // ── Ray / box segment ────────────────────────────────────────
    // The camera is at the origin of this space, so the segment is the
    // intersection of the ray with [centre - extents, centre + extents].
    vec3 extents = max(VolumeExtents.xyz, vec3(0.001));
    vec3 boxMin = VolumeCenter.xyz - extents;
    vec3 boxMax = VolumeCenter.xyz + extents;

    vec3 invDir = 1.0 / rayDir;
    vec3 t0 = boxMin * invDir;
    vec3 t1 = boxMax * invDir;
    vec3 tSmall = min(t0, t1);
    vec3 tBig = max(t0, t1);

    float tEnter = max(max(tSmall.x, tSmall.y), tSmall.z);
    float tExit = min(min(tBig.x, tBig.y), tBig.z);
    tEnter = max(tEnter, 0.0);

    if (tExit <= tEnter + 0.01) {
        discard;
    }

    // Opaque geometry may end the segment before the far box face.
    float rayEnd = min(tExit, sceneDist);
    float segment = rayEnd - tEnter;
    if (segment <= 0.05) {
        discard;
    }

    vec3 cameraPos = CameraPos.xyz;
    vec3 windOffset = vec3(NoiseParams.y, 0.045, NoiseParams.z)
                    * (Params.x * NoiseParams.w);

    // Density is per block. The old 4x factor made the "Visibility" slider a
    // quarter of its label: at density 0.9 / visibility 48 the scene died at
    // roughly 12 blocks, so everything past the middle distance collapsed
    // into one flat colour and the far transition had no gradient left to
    // show. At 2x the label is close to the truth and the fade to the horizon
    // keeps its depth ordering.
    float visibility = max(FogParams.w, 1.0);
    float baseSigma = FogParams.x * 2.0 / visibility;

    int steps = int(clamp(MiscParams.x, 4.0, 48.0));
    float stepSize = segment / float(steps);

    // Ordered dither instead of a white-noise hash. The old jitter folded the
    // frame time into a per-pixel hash, so the sample offsets re-rolled every
    // frame: on flat ground that read as flickering grain and blocky
    // segmentation, not as banding removal. Interleaved gradient noise is
    // stable in screen space, so it still breaks up the step lattice without
    // sparkling.
    vec2 pixelPos = screenUv * vec2(textureSize(DepthSampler, 0));
    float jitter = fract(52.9829189 * fract(dot(pixelPos, vec2(0.06711056, 0.00583715))));

    float transmittance = 1.0;
    vec3 accumulated = vec3(0.0);

    for (int i = 0; i < 48; i++) {
        if (i >= steps) break;

        float t = tEnter + (float(i) + jitter) * stepSize;
        if (t >= rayEnd) break;

        vec3 sampleRel = rayDir * t;
        vec3 worldPos = cameraPos + sampleRel;

        float heightFactor = exp(-FogParams.y * (worldPos.y - (cameraPos.y + FogParams.z)));
        heightFactor = clamp(heightFactor, 0.05, 8.0);
        float shape = fogShape(worldPos, windOffset);

        // Ellipsoidal falloff inside the box: the mesh is a real 3D box, but
        // the density dies out on an ellipsoid surface, so the visible volume
        // is a soft cloud rather than a translucent cube.
        //
        // The fade start comes per volume (VolumeExtents.w). The atmosphere box
        // is finite and surrounds the camera; with a short fade its last
        // samples still carry density, so the fog ends on a bright shell at the
        // box boundary. Seen from inside, that shell is a hard horizontal band
        // over the horizon — the "split" in the night screenshot. The
        // atmosphere therefore fades over most of its radius, while the small
        // drifting volumes keep the configured edge and stay compact.
        vec3 local = (sampleRel - VolumeCenter.xyz) / extents;
        float radial = length(local);
        float fadeStart = VolumeExtents.w > 0.001 ? VolumeExtents.w : MiscParams.w;
        float boundary = 1.0 - smoothstep(clamp(fadeStart, 0.05, 0.98), 1.0, radial);

        // The camera sits in the main atmospheric volume, so the first few
        // blocks are denser than the bulk. The boost is kept short-range: a
        // strong tail here lifted the whole mid field and flattened the
        // distance ramp the scene needs to read as depth.
        float nearBoost = 1.0 + MiscParams.z * 1.8 * exp(-t * 0.5);

        float sigma = baseSigma * shape * heightFactor * nearBoost * boundary;
        float stepTransmittance = exp(-sigma * stepSize);
        float absorbed = 1.0 - stepTransmittance;

        vec3 sampleColor = ColorParams.rgb * (0.88 + 0.24 * smoothstep(tEnter, rayEnd, t));
        accumulated += sampleColor * absorbed * transmittance;
        transmittance *= stepTransmittance;

        if (transmittance < 0.004) break;
    }

    float coverage = 1.0 - transmittance;
    if (coverage <= 0.0001) {
        discard;
    }

    fragColor = vec4(accumulated / coverage, coverage * ColorParams.w);
}
