#version 330 compatibility

uniform sampler2D usam_accum;

in vec2 texcoord;

layout(location = 0) out vec4 color;

uniform float viewWidth;
uniform float viewHeight;

void main() {
	// Get source texture size (fall back to 1 to avoid division by zero)
	ivec2 texSize = textureSize(usam_accum, 0);
	float srcW = max(1.0, float(texSize.x));
	float srcH = max(1.0, float(texSize.y));
	float vw = max(1.0, viewWidth);
	float vh = max(1.0, viewHeight);

	// Compute scale that fits the source into the viewport while preserving aspect
	float scale = min(vw / srcW, vh / srcH);

	// Displayed fraction of the viewport occupied by the source texture
	float dispW = (srcW * scale) / vw; // normalized width (0..1)
	float dispH = (srcH * scale) / vh; // normalized height (0..1)

	// Center the image in the viewport
	float x0 = 0.5 - dispW * 0.5;
	float y0 = 0.5 - dispH * 0.5;
	float x1 = x0 + dispW;
	float y1 = y0 + dispH;

	// Outside the fitted area, output black (padding)
	if (texcoord.x < x0 || texcoord.x > x1 || texcoord.y < y0 || texcoord.y > y1) {
		color = vec4(0.0, 0.0, 0.0, 1.0);
		return;
	}

	// Map viewport texcoord into source texture UVs
	vec2 srcUV;
	srcUV.x = (texcoord.x - x0) / dispW;
	srcUV.y = (texcoord.y - y0) / dispH;

	// Keep the original shader's Y-flip behaviour
	srcUV.y = 1.0 - srcUV.y;

	color = texture(usam_accum, srcUV);
}