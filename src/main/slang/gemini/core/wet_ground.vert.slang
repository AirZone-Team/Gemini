// Slang source of truth. Generated Minecraft GLSL is written to build/generated.
// GLSL-compatible spellings below are provided by Slang's compatibility module.
// ═══════════════════════════════════════════════════════════════════
//  WetGround — full-screen triangle vertex stage
//
//  The wet-ground pass is a screen-space effect: it reads the scene colour
//  copy and the level depth buffer and writes the whole frame back, so the
//  only geometry it needs is one oversized triangle covering clip space.
// ═══════════════════════════════════════════════════════════════════

in uint geminiVertexId : SV_VertexID;

out vec2 vUv;

[shader("vertex")]

void main() {
    vec2 pos;
    if (geminiVertexId == 0)      pos = vec2(-1.0, -1.0);
    else if (geminiVertexId == 1) pos = vec2( 3.0, -1.0);
    else                          pos = vec2(-1.0,  3.0);
    vUv = pos * 0.5 + 0.5;
    gl_Position = vec4(pos, 0.0, 1.0);
}
