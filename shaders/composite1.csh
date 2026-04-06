#version 430 compatibility

layout(local_size_x = 1) in;
const ivec3 workGroups = ivec3(1, 1, 1);

layout(std430, binding = 0) buffer GlobalData {
    uvec4 dispatchSize1;
};

uniform float frameTimeCounter;
uniform int frameCounter;

uniform usampler1D usam_fsr4;

void main() {
    uint currFrame = uint(frameTimeCounter * 10.0) % 68u;
    if (currFrame == 0u) {
        dispatchSize1 = uvec4((400u * 300u + 127u) / 128u, 1u, 1u, 0u);
    } else {
        uvec2 offsetAndCount = texelFetch(usam_fsr4, int(currFrame - 1), 0).xy;
        dispatchSize1 = uvec4((offsetAndCount.y + 127u) / 128u, 1u, 1u, 0u);
    }
}