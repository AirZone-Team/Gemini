// Slang source of truth. Generated Minecraft GLSL is written to build/generated.
// GLSL-compatible spellings below are provided by Slang's compatibility module.
// ═══════════════════════════════════════════════════════════════════
//  Volumetric fog volume — vertex stage
//
//  The mesh is a camera-centred box.  Vertices arrive camera-relative, so the
//  view-rotation matrix in DynamicTransforms lifts them into view space and
//  the projection matrix finishes the job.  The fragment stage gets the
//  camera-relative surface position; it rebuilds the screen UV there so the
//  depth lookup stays correct even for vertices behind the near plane.
// ═══════════════════════════════════════════════════════════════════

layout(std140) uniform DynamicTransforms {
    mat4 ModelViewMat;
    mat4 TextureMat;
    vec4 ColorModulator;
    vec3 ModelOffset;
};

layout(std140) uniform Projection {
    mat4 ProjMat;
};

in vec3 Position;

out vec3 vRelPos;

[shader("vertex")]

void main() {
    vRelPos = Position;
    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
}
