# Video Encoding for Minecraft Shader Pack Playback

A `videoencode.main.kts` Kotlin script encodes a source video into a custom delta-compressed binary format optimized for real-time playback inside a Minecraft shader pack.

---

## 1. Output Binary Format

All binary multi-byte values are **little-endian**. Output is written as four separate files to a chosen output directory.

### File Layout

| File | Type | Size (bytes) | Description |
|---|----------|------------------------|---|
| **`meta.json`** | JSON | variable | Human-readable metadata (`width`, `height`, `frameCount`, `totalDeltas`, `frameDivisor`) |
| **`initial_frame.bin`** | RGBA8 | `width × height × 4` | First frame pixel data, row-major, top-to-bottom |
| **`delta_data.bin`** | uvec2[] | `totalDeltas × 8` | Packed pixel-change entries for frames 1 … N-1 |
| **`frame_offsets.bin`** | uvec2[] | `(frameCount - 1) × 8` | Per-frame `(offset, count)` pairs into the delta data array |

### 1.1 `meta.json`

Example:

```json
{
  "width": 1920,
  "height": 1080,
  "frameCount": 240,
  "totalDeltas": 1234567,
  "frameDivisor": 2
}
```

- `frameCount` is the number of encoded output frames after applying frame decimation.
- `frameDivisor` means the encoder keeps decoded frames `0, N, 2N, 3N, ...`.

### 1.2 `initial_frame.bin`

- **Format:** Packed RGBA8, 4 bytes per pixel.
- **Order:** Row-major, left-to-right, top-to-bottom (first byte = top-left R).
- **Size:** `width × height × 4` bytes.

### 1.3 `delta_data.bin` (uvec2 array)

Each entry is a pair of two `uint32` values (8 bytes total):

| Word | Packing | Description |
|---|---|---|
| `uint32[0]` | `(y << 16) \| x` | Pixel coordinates — x in low 16 bits, y in high 16 bits |
| `uint32[1]` | `(a << 24) \| (b << 16) \| (g << 8) \| r` | RGBA8 color — packed as little-endian ABGR byte order |

- Coordinates are 0-based, origin at top-left.
- Alpha is always `0xFF` for opaque video content.
- Entries for all frames are concatenated contiguously.

### 1.4 `frame_offsets.bin` (uvec2 array)

- One `uvec2` entry per frame **after** the initial frame (i.e. `frameCount - 1` entries, `(frameCount - 1) × 8` bytes total).
- `uvec2.x` — **starting index** (0-based, in units of uvec2 entries, not bytes) of that frame's delta run inside `delta_data.bin`.
- `uvec2.y` — **count** of delta entries for that frame.
- Both values are `uint32` little-endian.

---

## 2. Algorithm

### 2.1 Decode Source Video

Use **FFmpeg CLI** to decode the input video to raw pixel data:

```
ffmpeg -i input.mp4 -f rawvideo -pix_fmt rgb24 -v error pipe:1
```

Also extract resolution and frame count via `ffprobe`:

```
ffprobe -v error -select_streams v:0 \
  -show_entries stream=width,height,nb_frames \
  -of csv=p=0 input.mp4
```

Read the raw byte stream and split it into frames of `width × height × 3` bytes each.

### 2.2 Store Initial Frame

- Write the first frame's RGBA8 data directly into the Initial Frame section.
- Keep a mutable copy of this frame as the **accumulated frame** (reference for subsequent delta computation).

### 2.3 Compute Per-Frame Deltas

For each decoded frame `f` from index 1 to N-1:

0. If `f % frameDivisor != 0`, skip the frame entirely.
1. Otherwise, treat it as the next encoded output frame and compare every pixel `(x, y)` against the accumulated frame using **CIE Delta E 2000** (CIEDE2000).
2. Compute raw per-pixel `ΔE₀₀` and apply a separable Gaussian blur over the `ΔE` map before threshold testing.
   - `sigma = blurSigma` (CLI argument, default `3.0`)
   - radius is auto-sized to the largest integer `R` such that the outermost kernel tap satisfies `exp(-R² / (2σ²)) > 1/255`
3. Each pixel has a per-pixel age counter `framesSinceUpdate[x,y]` initialised to `1` after the initial frame.  
   The effective threshold for that pixel is: `effectiveThreshold = baseThreshold / framesSinceUpdate[x,y]`  
   — so a pixel that hasn't changed for a long time accumulates a progressively *tighter* threshold, making it more likely to be captured.
4. If blurred `ΔE₀₀ > effectiveThreshold`, the pixel is considered **changed**:
   - Append a `uvec2` entry to the delta buffer with packed coordinates and new RGBA8 color.
   - Update the accumulated frame at `(x, y)` with the new color.
   - Reset `framesSinceUpdate[x,y] = 1`.
5. Otherwise: `framesSinceUpdate[x,y]++`.
6. Record the starting index of this encoded frame's delta run in the offsets array.

### 2.4 CIEDE2000 Color Difference

The comparison uses the full **CIE Delta E 2000** formula (not simplified ΔE76 or ΔE94). The pipeline is:

1. **sRGB → Linear RGB** — Apply inverse sRGB companding (gamma decode):
   - If `c ≤ 0.04045`: `linear = c / 12.92`
   - Else: `linear = ((c + 0.055) / 1.055) ^ 2.4`
   - where `c` is the sRGB channel value normalized to [0, 1].

2. **Linear RGB → CIE XYZ** — Multiply with the sRGB-to-XYZ matrix (D65 illuminant):
   ```
   X = 0.4124564·R + 0.3575761·G + 0.1804375·B
   Y = 0.2126729·R + 0.7151522·G + 0.0721750·B
   Z = 0.0193339·R + 0.1191920·G + 0.9503041·B
   ```

3. **CIE XYZ → CIELAB** — Using D65 reference white (Xn=0.95047, Yn=1.0, Zn=1.08883):
   - `f(t) = t^(1/3)` if `t > (6/29)³`, else `t / (3·(6/29)²) + 4/29`
   - `L* = 116·f(Y/Yn) - 16`
   - `a* = 500·(f(X/Xn) - f(Y/Yn))`
   - `b* = 200·(f(Y/Yn) - f(Z/Zn))`

4. **CIEDE2000** — Apply the full ΔE₀₀ formula with parametric weights `kL = kC = kH = 1`.

### 2.5 Write Output Binary

Write four files into the output directory: `meta.json` → `initial_frame.bin` → `delta_data.bin` → `frame_offsets.bin`.

All values in `delta_data.bin` and `frame_offsets.bin` are little-endian binary integers.

---

## 3. Implementation Plan (`videoencode.main.kts`)

### 3.1 Dependencies

The script is a self-contained **Kotlin Script** (`.kts`). External runtime requirements:

- **JDK 17+** — for running the script.
- **FFmpeg / FFprobe** — must be on `PATH`.

No Maven/Gradle dependencies required — all math (sRGB, XYZ, Lab, CIEDE2000) is implemented inline.

### 3.2 Script Structure

```
videoencode.main.kts
├─ Configuration & CLI arg parsing
│  ├─ inputPath   : String     (source video file)
│  ├─ outputDir   : String     (directory for output files)
│  ├─ threshold   : Double     (ΔE₀₀ threshold, default 4.0)
│  └─ frameDivisor: Int        (keep 1 out of every N decoded frames)
│
├─ FFmpeg helpers
│  ├─ probeVideo(path) → (width, height, frameCount)
│  └─ decodeVideo(path, width, height) → Sequence<ByteArray>  (frame stream)
│
├─ Color science
│  ├─ srgbToLinear(c: Double) → Double
│  ├─ linearRgbToXyz(r, g, b) → Triple<Double,Double,Double>
│  ├─ xyzToLab(x, y, z) → Triple<Double,Double,Double>
│  ├─ rgbToLab(r: Int, g: Int, b: Int) → Triple<Double,Double,Double>
│  └─ ciede2000(L1,a1,b1, L2,a2,b2) → Double
│
├─ Encoding pipeline
│  ├─ Read first frame → store as initial frame + accumulated frame
│  ├─ For each subsequent frame:
│  │  ├─ Compare to accumulated frame (CIEDE2000)
│  │  ├─ Collect changed pixels → append to delta list
│  │  ├─ Update accumulated frame
│  │  └─ Record frame offset
│  └─ Assemble output buffer
│
└─ Output writer
   └─ Write `meta.json`, `initial_frame.bin`, `delta_data.bin`, `frame_offsets.bin`
```

### 3.3 CLI Usage

```bash
kotlin videoencode.main.kts <input-video> <output-dir> [threshold] [frame-divisor] [blur-sigma]
```

| Argument | Required | Default | Description |
|---|---|---|---|
| `input-video` | Yes | — | Path to source video file (any FFmpeg-supported format) |
| `output-dir` | Yes | — | Directory to write output files into (created if absent) |
| `threshold` | No | `4.0` | Base CIEDE2000 threshold. Effective per-pixel threshold = `threshold / framesSinceLastUpdate` — tightens the longer a pixel goes unchanged |
| `frame-divisor` | No | `1` | Keep one out of every N decoded frames, always preserving frame 0 |
| `blur-sigma` | No | `3.0` | Gaussian blur sigma applied to the per-frame ΔE map before thresholding; radius auto-sized so outermost kernel weight is `> 1/255` |

### 3.4 Performance Considerations

- **Streaming frames** — Decode via FFmpeg stdout pipe; process one frame at a time to avoid holding all frames in memory.
- **Lab cache** — Cache the CIELAB values of the accumulated frame to avoid redundant RGB→Lab conversions each frame.
- **Pre-allocated buffers** — Use growable `ByteArrayOutputStream` or `IntArray` lists for delta and offset data to minimize allocations.
- **Parallelism** — Pixel comparisons within a single frame are independent and could be parallelized, but for a script the I/O-bound FFmpeg pipe is typically the bottleneck.

---

## 4. Shader-Side Playback (Future)

On the GPU, a compute or fragment shader reconstructs each frame:

1. On the first frame, sample the **Initial Frame** texture directly.
2. On each subsequent game tick:
   - Read the current frame's offset from the **Frame Offsets** texture.
   - Read the next frame's offset (or `totalDeltas`) to determine the delta count.
   - Loop over the delta entries, unpacking coordinates and color, and writing them into a persistent framebuffer texture.
3. Display the framebuffer texture.

This design keeps GPU work proportional to the number of changed pixels per frame rather than full-frame resolution.

---

## 5. Implementation Checklist

```
- [ ] Step 1: Scaffold main.kts with CLI arg parsing and configuration
- [ ] Step 2: Implement FFprobe helper to extract width, height, frameCount
- [ ] Step 3: Implement FFmpeg raw frame streaming via Process/pipe
- [ ] Step 4: Implement color science functions (sRGB→Linear→XYZ→Lab, CIEDE2000)
- [ ] Step 5: Implement delta computation loop (compare frames, collect changes, update accumulated frame)
- [ ] Step 6: Implement output writers (`meta.json`, initial frame, delta data, frame offsets)
- [ ] Step 7: End-to-end test with a short sample video
- [ ] Step 8: Add progress reporting / logging
```
