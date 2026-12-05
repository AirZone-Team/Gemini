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
    fragColor = texture(ReflectionSampler, vUv);
}
