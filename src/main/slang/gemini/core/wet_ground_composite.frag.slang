// Slang source of truth. Generated Minecraft GLSL is written to build/generated.
// GLSL-compatible spellings below are provided by Slang's compatibility module.
// ═══════════════════════════════════════════════════════════════════
//  WetGround — composite stage
//
//  The reflection pass runs at reduced resolution and writes a premultiplied
//  layer: rgb = reflection * amount + sheen, a = amount + wet darkening. This
//  pass upsamples that layer and blends it over the frame with
//  ONE, ONE_MINUS_SRC_ALPHA, which reproduces
//
//      scene * (1 - darken) * (1 - amount) + reflection * amount + sheen
//
//  without a full-resolution scene copy: the reflection pass can read the
//  frame directly because it writes somewhere else, and the only write to the
//  frame is this blend.
// ═══════════════════════════════════════════════════════════════════

uniform sampler2D ReflectionSampler;

in vec2 vUv;
out vec4 fragColor;

[shader("fragment")]

void main() {
    // Plain bilinear upsampling of the half-resolution layer leaves the layer
    // visibly blocky, because the four texels it interpolates are: one step
    // of the ray march, one puddle edge, one silhouette. A tent over 2x2
    // low-resolution texels costs five taps and removes that grid without
    // meaningfully softening the reflection.
    vec2 texel = 1.0 / vec2(textureSize(ReflectionSampler, 0));
    vec2 halfTexel = texel * 0.5;

    vec4 c = texture(ReflectionSampler, vUv) * 4.0;
    c += texture(ReflectionSampler, vUv + vec2( halfTexel.x,  halfTexel.y));
    c += texture(ReflectionSampler, vUv + vec2(-halfTexel.x,  halfTexel.y));
    c += texture(ReflectionSampler, vUv + vec2( halfTexel.x, -halfTexel.y));
    c += texture(ReflectionSampler, vUv + vec2(-halfTexel.x, -halfTexel.y));
    fragColor = c * 0.125;
}
