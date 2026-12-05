// Slang source of truth. Generated Minecraft GLSL is written to build/generated.
// GLSL-compatible spellings below are provided by Slang's compatibility module.
// ═══════════════════════════════════════════════════════════════════
//  WetGround — rain-soaked ground with screen-space reflections
//
//  This is the reduced-resolution reflection pass. It runs after the level
//  has rendered (and after the client's own world effects), where the depth
//  buffer is still intact, and reads the frame colour directly because it
//  writes to its own half-resolution target.
//
//  Per pixel:
//    1. linearise the reversed-Z depth and rebuild the world position
//    2. derive a world normal from the neighbouring world positions
//    3. mask the surface by up-facing-ness, distance and a puddle noise field
//    4. perturb the normal with rain-drop rings and player/entity splash rings
//    5. march the reflected view ray through screen space; on a hit sample the
//       frame colour, on a miss fall back to the fog/sky colour
//    6. write a premultiplied layer that the composite pass blends over the
//       frame, with the wet darkening folded into the alpha
//
//  Depth convention: 26.3 renders with a reversed-Z projection, so device
//  depth 1 is the near plane and 0 is the far plane. zeroToOne selects the
//  backend's [0,1] range (Vulkan) versus GL's [-1,1] clip range.
//
//  Uniforms (WetGroundUniforms, std140, 36 × vec4 = 576 bytes):
//    vec4 Params:        fbWidth, fbHeight, time(sec), wetness
//    vec4 CameraPos:     xyz = camera world position, w = near plane
//    vec4 CamRight:      xyz = camera right, w = far plane
//    vec4 CamUp:         xyz = camera up, w = tan(fov/2)
//    vec4 CamForward:    xyz = camera forward, w = aspect
//    vec4 Look:          reflectionStrength, rippleStrength, maxDistance, steps
//    vec4 Weather:       rainIntensity, puddleAmount, puddleScale, wetDarken
//    vec4 Ripple:        rainScale, rainSpeed, rippleScale, splashStrength
//    vec4 Sky:           fog rgb, skyReflection
//    vec4 Misc:          zeroToOne, normalScale, splashSpeed, splashMaxAge
//    vec4 Tint:          reflection tint rgb, tint mix
//    vec4 StabilizedEye: xyz = jump-stabilised virtual eye, w = blend (0 live, 1 fixed)
//    vec4 SplashPos[12]: xyz = splash world position, w = age (-1 = unused)
//    vec4 SplashData[12]: x = strength, yzw unused
// ═══════════════════════════════════════════════════════════════════

uniform sampler2D SceneSampler;
uniform sampler2D DepthSampler;

layout(std140) uniform WetGroundUniforms {
    vec4 Params;
    vec4 CameraPos;
    vec4 CamRight;
    vec4 CamUp;
    vec4 CamForward;
    vec4 Look;
    vec4 Weather;
    vec4 Ripple;
    vec4 Sky;
    vec4 Misc;
    vec4 Tint;
    vec4 StabilizedEye;
    vec4 SplashPos[12];
    vec4 SplashData[12];
};

in vec2 vUv;
out vec4 fragColor;

// ── Hash / value noise ────────────────────────────────────────────

float wgHash21(vec2 p) {
    p = fract(p * vec2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}

float wgValueNoise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);

    float a = wgHash21(i);
    float b = wgHash21(i + vec2(1.0, 0.0));
    float c = wgHash21(i + vec2(0.0, 1.0));
    float d = wgHash21(i + vec2(1.0, 1.0));

    return mix(mix(a, b, f.x), mix(c, d, f.x), f.y);
}

// ── Depth (reversed-Z) ────────────────────────────────────────────

float wgLinearDepth(float depth) {
    float nearPlane = CameraPos.w;
    float farPlane  = CamRight.w;

    if (Misc.x > 0.5) {
        // [0,1] clip range: 0 = far, 1 = near
        return (farPlane * nearPlane)
             / max(depth * (farPlane - nearPlane) + nearPlane, 1e-4);
    }
    // GL clip range: depth 0 -> ndc -1 (far), depth 1 -> ndc +1 (near)
    float z = depth * 2.0 - 1.0;
    return (2.0 * farPlane * nearPlane)
         / max(z * (farPlane - nearPlane) + (farPlane + nearPlane), 1e-4);
}

// Camera-basis view position -> world position.
vec3 wgViewToWorld(vec3 viewPos) {
    return CameraPos.xyz
         + CamRight.xyz   * viewPos.x
         + CamUp.xyz      * viewPos.y
         + CamForward.xyz * viewPos.z;
}

vec3 wgWorldFromUv(vec2 uv, float linearZ) {
    vec2 ndc = uv * 2.0 - 1.0;
    float tanHalf = CamUp.w;
    float aspect  = CamForward.w;
    vec3 viewPos = vec3(ndc.x * linearZ * aspect * tanHalf,
                        ndc.y * linearZ * tanHalf,
                        linearZ);
    return wgViewToWorld(viewPos);
}

float wgSampleLinearDepth(vec2 uv) {
    return wgLinearDepth(texture(DepthSampler, clamp(uv, vec2(0.0), vec2(1.0))).r);
}

// ── Depth-derived world normal ────────────────────────────────────
// Three samples (centre, right, up) are enough for a plane and cost one
// depth fetch less than the usual four-tap central difference. The ground is
// made of flat block faces, so the cheaper gradient does not lose anything
// that matters here.
//
// The function returns a confidence instead of a boolean. Rejecting a pixel
// outright at a depth discontinuity cut a hard hole into the water film along
// every silhouette and every slab edge, which is what made the ground look
// segmented into block-aligned patches. Now the surface weight fades out over
// a few depth units, so the film stays continuous and only its strength drops
// next to an edge.

float wgWorldNormal(vec2 uv, vec3 worldPos, float linearZ, out vec3 normal) {
    normal = vec3(0.0, 1.0, 0.0);

    // Params.xy are the reduced-resolution pass size. One pass texel covers two
    // full-resolution pixels, so this matches the two-pixel gradient the
    // full-resolution version used.
    vec2 texel = 1.0 / vec2(max(Params.x, 1.0), max(Params.y, 1.0));
    vec2 uvR = uv + vec2(texel.x, 0.0);
    vec2 uvU = uv + vec2(0.0, texel.y);

    if (uvR.x > 1.0 || uvU.y > 1.0) {
        return 0.0;
    }

    float zR = wgSampleLinearDepth(uvR);
    float zU = wgSampleLinearDepth(uvU);

    // A large jump means a silhouette edge; the gradient there is meaningless
    // and would paint a false slope onto the frame. The tolerance is generous
    // because a floor seen at a grazing angle has a genuinely large depth
    // gradient between neighbouring pixels.
    float tolerance = max(0.75, linearZ * 0.12);
    float jump = max(abs(zR - linearZ), abs(zU - linearZ));
    float confidence = 1.0 - smoothstep(tolerance, tolerance * 2.5, jump);

    vec3 dx = wgWorldFromUv(uvR, zR) - worldPos;
    vec3 dy = wgWorldFromUv(uvU, zU) - worldPos;
    if (length(dx) < 1e-6 || length(dy) < 1e-6) {
        return 0.0;
    }

    normal = normalize(cross(dx, dy));
    // Face the camera so that "up" is unambiguous on floors and ceilings.
    if (dot(normal, CameraPos.xyz - worldPos) < 0.0) {
        normal = -normal;
    }
    return confidence;
}

// ── Ripple fields ─────────────────────────────────────────────────
// Both return the gradient (dh/dx, dh/dz) of a height field. The normal is
// tilted by (-dh/dx, 0, -dh/dz), which is the linearised slope of the water
// surface at this point.

vec2 wgRainRipples(vec2 p, float t) {
    float cell = max(Ripple.x, 0.2);
    vec2 base = floor(p / cell);
    vec2 grad = vec2(0.0);

    for (int j = -1; j <= 1; j++) {
        for (int i = -1; i <= 1; i++) {
            vec2 c = base + vec2(float(i), float(j));
            float h = wgHash21(c);

            // Derive the sub-cell jitter from the same hash instead of paying
            // for two more hashes per cell — nine cells per pixel adds up.
            vec2 jitter = vec2(fract(h * 37.17), fract(h * 71.73));
            vec2 centre = (c + 0.15 + 0.7 * jitter) * cell;

            float period = 0.9 + h * 0.7;
            float phase  = fract(t / period + h * 11.0);
            float age    = phase * period;
            float radius = age * Ripple.y;

            vec2 delta = p - centre;
            float d = length(delta);
            if (d > radius + 0.5 || d < 1e-4) continue;

            float width = 0.10 + age * 0.06;
            float x = (d - radius) / width;
            if (abs(x) > 2.5) continue;

            float ring = exp(-x * x) * (1.0 - phase) * (1.0 - phase);
            grad += (delta / d) * (-2.0 * x / width) * ring;
        }
    }
    return grad;
}

vec2 wgSplashRipples(vec2 p, float worldY) {
    vec2 grad = vec2(0.0);

    // Ripple.z carries the live splash count, so an empty buffer costs one
    // uniform read instead of twelve slot tests.
    int active = int(clamp(Ripple.z, 0.0, 12.0));
    for (int i = 0; i < 12; i++) {
        if (i >= active) break;

        vec4 sp = SplashPos[i];
        if (sp.w < 0.0) continue;

        float strength = SplashData[i].x;
        if (strength <= 0.001) continue;

        float dy = abs(worldY - sp.y);
        if (dy > 1.4) continue;

        float age = sp.w;
        float radius = age * Misc.z;
        vec2 delta = p - sp.xz;
        float d = length(delta);
        if (d > radius + 0.8 || d < 1e-4) continue;

        float width = 0.16 + age * 0.10;
        float x = (d - radius) / width;
        if (abs(x) > 2.5) continue;

        float life = 1.0 - clamp(age / max(Misc.w, 0.01), 0.0, 1.0);
        float vertical = 1.0 - smoothstep(0.8, 1.4, dy);
        float ring = exp(-x * x) * exp(-age * 1.1) * life * vertical * strength;
        grad += (delta / d) * (-2.0 * x / width) * ring;
    }
    return grad;
}

float wgPuddleMask(vec2 p) {
    if (Weather.y <= 0.001) return 1.0;
    // One octave is enough for a large, soft puddle field; the second octave
    // doubled the noise cost without changing the silhouette of the puddles.
    // The ramp is wide (0.20 -> 0.80) so a puddle never ends on a hard contour.
    float n = wgValueNoise(p * Weather.z + vec2(3.7, 9.1));
    return mix(1.0 - 0.85 * Weather.y, 1.0, smoothstep(0.20, 0.80, n));
}

// ── Scene taps ────────────────────────────────────────────────────
// A single nearest sample of the frame colour turns every neighbouring pixel
// into a different texel, and the half-resolution pass amplifies that into a
// blocky, speckled reflection. A small cross average costs four extra taps
// only on actual hits and lets the blur grow with the ray length, which also
// reads as the roughness of a water film rather than as noise.

vec3 wgSampleScene(vec2 uv, float blurPixels) {
    vec2 texel = 1.0 / vec2(textureSize(SceneSampler, 0));
    // Keep both the centre and the four taps inside the frame. Clamp-to-edge
    // would otherwise repeat the last column of the image outwards, which
    // reads as a bright band along the border of the reflection layer.
    vec2 inset = texel * 1.5;
    uv = clamp(uv, inset, 1.0 - inset);
    vec2 o = texel * max(blurPixels, 0.5);
    vec3 c = texture(SceneSampler, uv).rgb * 2.0;
    c += texture(SceneSampler, uv + vec2(o.x, 0.0)).rgb;
    c += texture(SceneSampler, uv - vec2(o.x, 0.0)).rgb;
    c += texture(SceneSampler, uv + vec2(0.0, o.y)).rgb;
    c += texture(SceneSampler, uv - vec2(0.0, o.y)).rgb;
    return c * (1.0 / 6.0);
}

// ── Screen projection ─────────────────────────────────────────────

bool wgProjectView(vec3 viewPos, out vec2 uv) {
    uv = vec2(0.0);
    if (viewPos.z <= CameraPos.w * 1.5) return false;

    float tanHalf = CamUp.w;
    float aspect  = CamForward.w;
    uv = vec2(0.5) + vec2(viewPos.x / (viewPos.z * aspect * tanHalf),
                          viewPos.y / (viewPos.z * tanHalf)) * 0.5;

    return uv.x >= 0.0 && uv.x <= 1.0 && uv.y >= 0.0 && uv.y <= 1.0;
}

[shader("fragment")]

void main() {
    float wetness = Params.w;
    float rawDepth = texture(DepthSampler, vUv).r;

    // This pass writes a premultiplied reflection layer at reduced resolution;
    // transparent black means "leave the scene untouched" when the composite
    // blends it back over the frame.
    if (wetness <= 0.01 || rawDepth <= 0.000001) {
        fragColor = vec4(0.0);
        return;
    }

    float linearZ = wgLinearDepth(rawDepth);
    float farPlane = CamRight.w;
    if (linearZ >= farPlane * 0.98) {
        fragColor = vec4(0.0);
        return;
    }

    vec3 worldPos = wgWorldFromUv(vUv, linearZ);
    vec3 normal;
    float confidence = wgWorldNormal(vUv, worldPos, linearZ, normal);
    if (confidence <= 0.001) {
        fragColor = vec4(0.0);
        return;
    }

    // Ground mask: only surfaces facing the sky can hold a water film. The
    // ramp is deliberately wide — a narrow ramp turns the blocky depth normal
    // into hard segmentation along every block edge and tile boundary.
    float upness = smoothstep(0.15, 0.90, normal.y);
    if (upness <= 0.005) {
        fragColor = vec4(0.0);
        return;
    }

    // Long, graded fade instead of a short cut-off: the old ramp dropped the
    // film from full strength to nothing over the last third of the range,
    // which left a visible ring where the ground switched back to dry.
    float maxDistance = max(Look.z, 4.0);
    float distanceFade = 1.0 - smoothstep(maxDistance * 0.50, maxDistance, linearZ);
    if (distanceFade <= 0.001) {
        fragColor = vec4(0.0);
        return;
    }

    float wet = wetness * upness * confidence * distanceFade * wgPuddleMask(worldPos.xz);
    if (wet <= 0.002) {
        fragColor = vec4(0.0);
        return;
    }

    // ── Ripple perturbation ──────────────────────────────────────
    // With ripple strength at zero the normal is untouched, so skip both
    // fields entirely instead of computing a gradient that is multiplied by 0.
    vec2 gradient = vec2(0.0);
    if (Look.y > 0.001) {
        if (Weather.x > 0.01) {
            gradient += wgRainRipples(worldPos.xz, Params.z) * Weather.x;
        }
        if (Ripple.z > 0.5) {
            gradient += wgSplashRipples(worldPos.xz, worldPos.y);
        }
        gradient *= Look.y * Misc.y;

        // A ripple is a slope, not a wall. The analytic ring gradient is
        // singular on the crest, and near a grazing view a single crest could
        // tilt the mirror far enough to sweep the reflected ray across the
        // whole sky. The hit then lands on the bright horizon and the ring is
        // drawn as a long, thin vertical streak instead of a wave. Cap the
        // total slope so the perturbation always stays a readable ripple.
        float slope = length(gradient);
        float maxSlope = 0.35;
        if (slope > maxSlope) {
            gradient *= maxSlope / slope;
        }
    }

    // A rain film is a LEVEL water plane. The terrain's blocky depth normal is
    // used only to decide where water can sit, never as the mirror normal —
    // tilting the mirror with per-block terrain noise is what splits the
    // reflection into hard segments at every block edge. Only the ripple
    // gradients tilt the water surface.
    vec3 waterNormal = normalize(vec3(-gradient.x, 1.0, -gradient.y));

    // Reflection eye: the live camera drives depth reconstruction, but a planar
    // mirror is only stable for a fixed eye. While the player jumps the live
    // eye climbs every frame and the reflected scene slides across the ground;
    // blending towards the jump-stabilised virtual eye (held at the grounded
    // height) keeps the reflection locked to the world.
    vec3 reflectEye = mix(CameraPos.xyz, StabilizedEye.xyz, StabilizedEye.w);
    vec3 toCamera = normalize(reflectEye - worldPos);
    float cosTheta = clamp(dot(waterNormal, toCamera), 0.0, 1.0);
    // A thin water film over dark ground reads much more reflective than a
    // perfect water interface: the Fresnel curve is widened (exponent 3 and a
    // 10% base) so the building in front is actually visible at the moderate
    // viewing angles you get when looking at the ground a few blocks away.
    // Pure water F0 (2%) left the reflection at ~5% there — invisible.
    float fresnel = 0.10 + 0.90 * pow(1.0 - cosTheta, 3.0);

    float reflectionStrength = Look.x * wet * fresnel;

    // ── Screen-space reflection march ────────────────────────────
    float edgeFade = (1.0 - smoothstep(0.88, 1.0, vUv.x)) * smoothstep(0.0, 0.10, vUv.x)
                   * (1.0 - smoothstep(0.90, 1.0, vUv.y)) * smoothstep(0.0, 0.10, vUv.y);

    vec3 reflection = vec3(0.0);
    float hitMask = 0.0;
    float travelled = 0.0;
    // Last on-screen sample of the march. It is the fallback colour when the ray
    // leaves the frame: whatever the ray last saw (sky, water, shore), instead
    // of one flat sky colour. The flat colour was the pale plate over the far
    // water at night, and its cutoff at Max Distance drew the hard horizontal
    // edge the user reported.
    vec2 lastUv = vUv;
    bool sawAny = false;

    if (reflectionStrength > 0.006) {
        vec2 ndc = vUv * 2.0 - 1.0;
        float tanHalf = CamUp.w;
        float aspect  = CamForward.w;
        vec3 viewPos = vec3(ndc.x * linearZ * aspect * tanHalf,
                            ndc.y * linearZ * tanHalf,
                            linearZ);

        vec3 normalView = vec3(dot(waterNormal, CamRight.xyz),
                               dot(waterNormal, CamUp.xyz),
                               dot(waterNormal, CamForward.xyz));

        // Reflect about the level water normal. A downward ray would only ever
        // sample the ground it started from, so keep it above the water plane —
        // that is the source of the stacked / duplicated reflection layers.
        vec3 reflectedWorld = reflect(-toCamera, waterNormal);
        reflectedWorld.y = max(reflectedWorld.y, 0.05);
        reflectedWorld = normalize(reflectedWorld);
        vec3 reflectedView = vec3(dot(reflectedWorld, CamRight.xyz),
                                  dot(reflectedWorld, CamUp.xyz),
                                  dot(reflectedWorld, CamForward.xyz));

        int steps = int(clamp(Look.w, 8.0, 48.0));
        float stepLength = max(0.10, linearZ * 0.012);
        // No per-pixel random start offset. The old hash only staggered the
        // step lattice, but a different offset on every pixel meant adjacent
        // pixels landed on different reflections, and the half-resolution
        // resolve could not smooth that back out — it read as speckle and
        // blocky segmentation on the ground. The march is now deterministic,
        // and the geometric step growth plus the hit refinement already hide
        // the lattice.
        float startOffset = 0.5 * stepLength;
        vec3 rayPos = viewPos + normalView * 0.06 + reflectedView * (0.04 + startOffset);
        travelled = startOffset;
        vec3 prevPos = rayPos;

        for (int i = 0; i < 48; i++) {
            if (i >= steps) break;

            rayPos += reflectedView * stepLength;
            travelled += stepLength;
            if (travelled > maxDistance) break;
            if (rayPos.z <= CameraPos.w * 2.0) break;

            vec2 rayUv;
            if (!wgProjectView(rayPos, rayUv)) break;
            lastUv = rayUv;
            sawAny = true;

            float rayDepth = texture(DepthSampler, rayUv).r;
            if (rayDepth <= 0.000001) {
                // Sky: the ray continues but there is nothing to hit.
                prevPos = rayPos;
                stepLength *= 1.06;
                continue;
            }

            float rayZ = wgLinearDepth(rayDepth);

            // The haze/far plane is not a reflector. Accepting a crossing this
            // close to the far plane let a ray that left the level through the
            // horizon "hit" the sky sheet and paint it back as a hard bright
            // vertical streak at the water line.
            if (rayZ >= farPlane * 0.90) break;

            float difference = rayPos.z - rayZ;
            if (difference > 0.0) {
                if (travelled > 0.30) {
                    // Reconstruct the hit point in world space. A reflected
                    // ray travels upward, so any surface at or below the water
                    // plane is the ground itself — reject it instead of
                    // stacking a second copy of the floor on the reflection.
                    vec3 hitWorld = wgViewToWorld(vec3(
                            (rayUv.x * 2.0 - 1.0) * rayZ * aspect * tanHalf,
                            (rayUv.y * 2.0 - 1.0) * rayZ * tanHalf,
                            rayZ));
                    float thickness = max(0.25, stepLength * 2.0 + rayZ * 0.02);
                    if (difference < thickness && hitWorld.y > worldPos.y + 0.12) {
                        // Binary refine the crossing so neighbouring pixels
                        // agree on the hit pixel instead of snapping to
                        // different steps.
                        vec3 lo = prevPos;
                        vec3 hi = rayPos;
                        for (int k = 0; k < 4; k++) {
                            vec3 mid = (lo + hi) * 0.5;
                            vec2 midUv;
                            if (!wgProjectView(mid, midUv)) break;
                            float midDepth = texture(DepthSampler, midUv).r;
                            if (midDepth > 0.000001 && mid.z - wgLinearDepth(midDepth) > 0.0) {
                                hi = mid;
                            } else {
                                lo = mid;
                            }
                        }
                        // The refined point must still project on screen. When
                        // it does not, keep the step that was already known to
                        // be inside the frame instead of sampling a fallback
                        // texel (0,0), which is bright sky and reads as a
                        // vertical smear.
                        vec2 hitUv = rayUv;
                        vec2 refinedUv;
                        if (wgProjectView(hi, refinedUv)) {
                            hitUv = refinedUv;
                        }
                        hitMask = 1.0;
                        travelled = length(hi - viewPos);
                        // Longer rays get a wider tap footprint: far
                        // reflections are already low-frequency, and softening
                        // them keeps the half-resolution layer from breaking
                        // into pixels.
                        reflection = wgSampleScene(hitUv, clamp(travelled * 0.05, 0.5, 3.0));
                    }
                    // Otherwise the ray is behind a surface it cannot reflect:
                    // marching further would only sample geometry hidden
                    // behind that surface.
                }
                break;
            }

            prevPos = rayPos;
            stepLength *= 1.06;
        }
    }

    // ── Premultiplied reflection layer ───────────────────────────
    // The composite pass blends this over the frame with
    // ONE, ONE_MINUS_SRC_ALPHA. Folding the wet darkening into the alpha
    // makes that blend reproduce
    //   scene * (1 - darken) * (1 - amount) + reflection * amount
    // without ever copying the full-resolution scene.
    vec3 tint = mix(vec3(1.0), Tint.rgb, Tint.w);

    vec3 reflectionColor;
    float amount;
    if (hitMask > 0.5) {
        float distanceAtten = exp(-travelled * 0.04);
        amount = clamp(reflectionStrength * distanceAtten * edgeFade, 0.0, 0.85);
        // The extra 12% keeps the reflected highlight alive after tone mapping.
        reflectionColor = reflection * tint * 1.12;
    } else {
        // A flat sky/fog colour is world-independent: unlike a screen-space
        // mirror it cannot slide across the ground when the camera jumps.
        // Its weight is deliberately modest — at a grazing angle almost every
        // ray misses, and a strong fallback painted the whole far half of the
        // pond one flat pale blue, hiding the shore line and the fog gradient.
        // Sample the last thing the ray actually saw instead: a ray that never
        // left the water can only reflect water, and at night that keeps the
        // film from turning the far half of the pond into a bright plate with a
        // hard edge at Max Distance.
        vec3 missColor = sawAny ? wgSampleScene(lastUv, 1.0) : Sky.rgb;
        reflectionColor = missColor * tint;
        amount = clamp(reflectionStrength * edgeFade * Sky.w * 0.55, 0.0, 0.50);
    }

    // A faint grazing-angle sheen keeps the wet film visible even when the
    // reflected ray leaves the screen.
    vec3 sheen = Sky.rgb * tint * (fresnel * wet * Sky.w * 0.06 * edgeFade);

    // Ripple crests catch the sky light. Without this the rings are invisible
    // on open ground, where most reflected rays leave the screen and fall back
    // to the flat fog colour instead of sampling the scene.
    float rippleSheen = smoothstep(0.02, 0.20, length(gradient));
    sheen += Sky.rgb * tint * (rippleSheen * wet * 0.20 * edgeFade);

    float darkening = clamp(Weather.w * clamp(wet, 0.0, 1.0) * (1.0 - amount), 0.0, 1.0);
    fragColor = vec4(reflectionColor * amount + sheen, clamp(amount + darkening, 0.0, 1.0));
}
