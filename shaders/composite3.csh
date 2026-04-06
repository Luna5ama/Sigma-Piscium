#version 430 compatibility

layout(local_size_x = 128) in;

layout(std430, binding = 1) buffer DeltaData {
    uvec2 deltaData[];
};

uniform float frameTimeCounter;
uniform int frameCounter;

uniform usampler1D usam_fsr4;
uniform sampler2D usam_nrd;

layout(rgba8) uniform image2D uimg_accum;

void main() {
    uint currFrame = uint(frameTimeCounter * 10.0) % 68u;
    if (currFrame == 0u) {
        ivec2 coord;
        coord.x = int(gl_GlobalInvocationID.x % 400);
        coord.y = int(gl_GlobalInvocationID.x / 400);
        imageStore(uimg_accum, coord, texelFetch(usam_nrd, coord, 0));
    } else {
        uvec2 offsetAndCount = texelFetch(usam_fsr4, int(currFrame - 1), 0).xy;
        uvec2 loadData = deltaData[gl_GlobalInvocationID.x + offsetAndCount.x];
        ivec2 coord;
        coord.x = int(bitfieldExtract(loadData.x, 0, 16));
        coord.y = int(bitfieldExtract(loadData.x, 16, 16));
        vec4 newColor = unpackUnorm4x8(loadData.y);
        imageStore(uimg_accum, coord, newColor);
    }
}