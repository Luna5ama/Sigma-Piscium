#!/usr/bin/env kotlin

/**
 * Video encoder for Minecraft shader pack playback.
 * Produces a custom delta-compressed binary file from any FFmpeg-readable source video.
 *
 * Usage:  kotlin videoencode.main.kts <input-video> <output-dir> [threshold] [frame-divisor]
 *
 * Output files written to <output-dir>:
 *   meta.json         human-readable metadata (width, height, frameCount, totalDeltas, frameDivisor)
 *   nrd.dll W×H×4    – RGBA8, row-major, top-to-bottom
 *   nvngx_dlss.dll    D×8      – uvec2[]: coord=(y<<16|x), color=(0xFF<<24|b<<16|g<<8|r)
 *   fsr4.dll (F-1)×8  – uvec2[]: x=start index, y=delta count in nvngx_dlss.dll for each non-initial frame
 */

import java.io.*
import kotlin.math.*
import kotlin.system.exitProcess

// ─── CLI ─────────────────────────────────────────────────────────────────────

if (args.size < 2) {
    System.err.println(
        """
        Usage: kotlin videoencode.main.kts <input-video> <output-dir> [threshold] [frame-divisor]
          input-video  Path to source video (any FFmpeg-supported format)
          output-dir   Directory to write output files into (created if absent)
          threshold    Base CIEDE2000 threshold; effective per-pixel threshold = threshold / framesSinceLastUpdate (default: 4.0)
          frame-divisor Keep 1 out of every N decoded frames, always preserving frame 0 (default: 1)

        Output files:
          meta.json          Human-readable metadata (width, height, frameCount, totalDeltas, frameDivisor)
          nrd.dll  First frame as RGBA8 (width × height × 4 bytes)
          nvngx_dlss.dll     Pixel-change entries as uvec2[] (totalDeltas × 8 bytes)
          fsr4.dll  Per-frame (offset, count) uvec2 pairs into nvngx_dlss.dll ((frameCount-1) × 8 bytes)
        """.trimIndent()
    )
    exitProcess(1)
}

val inputPath = args[0]
val outputDir = File(args[1]).also { it.mkdirs() }
val threshold = args.getOrNull(2)?.toDoubleOrNull() ?: 4.0
val frameDivisorArg = args.getOrNull(3)
val frameDivisor = when {
    frameDivisorArg == null -> 1
    else -> frameDivisorArg.toIntOrNull() ?: run {
        System.err.println("frame-divisor must be a positive integer, got: $frameDivisorArg")
        exitProcess(1)
    }
}

if (frameDivisor <= 0) {
    System.err.println("frame-divisor must be a positive integer, got: $frameDivisor")
    exitProcess(1)
}

// ─── FFprobe / FFmpeg helpers ─────────────────────────────────────────────────

data class VideoInfo(val width: Int, val height: Int, val frameCount: Int)

/**
 * Uses ffprobe to retrieve video dimensions and frame count.
 * Returns frameCount = -1 if nb_frames is unavailable in the container.
 */
fun probeVideo(path: String): VideoInfo {
    val proc = ProcessBuilder(
        "ffprobe", "-v", "error",
        "-select_streams", "v:0",
        "-show_entries", "stream=width,height,nb_frames",
        "-of", "csv=p=0",
        path
    ).redirectError(ProcessBuilder.Redirect.INHERIT).start()

    val output = proc.inputStream.bufferedReader().readText().trim()
    val rc = proc.waitFor()
    check(rc == 0) { "ffprobe exited with code $rc" }

    val parts = output.split(",")
    val w  = parts.getOrNull(0)?.trim()?.toIntOrNull()
        ?: error("Cannot parse width from ffprobe output: '$output'")
    val h  = parts.getOrNull(1)?.trim()?.toIntOrNull()
        ?: error("Cannot parse height from ffprobe output: '$output'")
    val fc = parts.getOrNull(2)?.trim()?.toIntOrNull() ?: -1   // -1 = unknown
    return VideoInfo(w, h, fc)
}

/**
 * Launches FFmpeg and yields one RGB24 frame (ByteArray of width×height×3 bytes) at a time.
 * The sequence drains FFmpeg stdout; FFmpeg stderr is forwarded to the console.
 */
fun decodeFrames(path: String, width: Int, height: Int): Sequence<ByteArray> = sequence {
    val frameBytes = width * height * 3
    val proc = ProcessBuilder(
        "ffmpeg", "-i", path,
        "-f", "rawvideo", "-pix_fmt", "rgb24",
        "-v", "error",
        "pipe:1"
    ).redirectError(ProcessBuilder.Redirect.INHERIT).start()

    val input = proc.inputStream
    val buf   = ByteArray(frameBytes)
    try {
        outer@ while (true) {
            var filled = 0
            while (filled < frameBytes) {
                val n = input.read(buf, filled, frameBytes - filled)
                if (n < 0) break@outer
                filled += n
            }
            if (filled == frameBytes) yield(buf.copyOf())
        }
    } finally {
        input.close()
        proc.waitFor()
    }
}

// ─── Little-endian binary write helper ───────────────────────────────────────

fun OutputStream.writeUInt32LE(v: Int) {
    write(v          and 0xFF)
    write((v ushr  8) and 0xFF)
    write((v ushr 16) and 0xFF)
    write((v ushr 24) and 0xFF)
}

// ─── 15×15 tent (triangle) filter ────────────────────────────────────────────

/**
 * Applies a separable 15×15 tent filter to [data] in-place.
 * Kernel weights: w(k) = 8 - |k| for k in [-7, 7], sum = 64.
 * Border pixels use edge-replication (clamp) so normalisation is always correct.
 * [tmp] is a caller-supplied scratch buffer of the same size as [data].
 */
fun tentFilter15(data: FloatArray, tmp: FloatArray, width: Int, height: Int) {
    val R = 7                     // radius; kernel size = 2R+1 = 15
    val kSum = ((R + 1) * (R + 1)).toFloat()  // 64 — sum of 1-D tent weights

    // ── Horizontal pass: data → tmp ───────────────────────────────────────────
    for (y in 0 until height) {
        val row = y * width
        for (x in 0 until width) {
            var acc = 0f
            for (k in -R..R) {
                val xk = (x + k).coerceIn(0, width - 1)
                acc += data[row + xk] * (R + 1 - abs(k))
            }
            tmp[row + x] = acc / kSum
        }
    }

    // ── Vertical pass: tmp → data ─────────────────────────────────────────────
    for (x in 0 until width) {
        for (y in 0 until height) {
            var acc = 0f
            for (k in -R..R) {
                val yk = (y + k).coerceIn(0, height - 1)
                acc += tmp[yk * width + x] * (R + 1 - abs(k))
            }
            data[y * width + x] = acc / kSum
        }
    }
}

// ─── Color science ────────────────────────────────────────────────────────────

/** Inverse sRGB companding (gamma decode). Input/output in [0, 1]. */
fun srgbToLinear(c: Double) =
    if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

/**
 * Converts a 0–255 sRGB pixel to CIELAB (D65 illuminant).
 * Returns (L*, a*, b*).
 */
fun rgbToLab(r: Int, g: Int, b: Int): Triple<Double, Double, Double> {
    // sRGB → linear RGB
    val rl = srgbToLinear(r / 255.0)
    val gl = srgbToLinear(g / 255.0)
    val bl = srgbToLinear(b / 255.0)

    // Linear RGB → CIE XYZ (D65, sRGB primaries)
    val x = 0.4124564 * rl + 0.3575761 * gl + 0.1804375 * bl
    val y = 0.2126729 * rl + 0.7151522 * gl + 0.0721750 * bl
    val z = 0.0193339 * rl + 0.1191920 * gl + 0.9503041 * bl

    // CIE XYZ → CIELAB (D65 reference white)
    val xn = 0.95047; val yn = 1.0; val zn = 1.08883
    val delta = 6.0 / 29.0
    val deltaC = 3.0 * delta * delta   // 3·(6/29)²

    fun f(t: Double) =
        if (t > delta * delta * delta) t.pow(1.0 / 3.0) else t / deltaC + 4.0 / 29.0

    val fx = f(x / xn); val fy = f(y / yn); val fz = f(z / zn)
    return Triple(116.0 * fy - 16.0, 500.0 * (fx - fy), 200.0 * (fy - fz))
}

/**
 * Full CIE Delta E 2000 between two CIELAB colours.
 * Parametric weighting factors kL = kC = kH = 1.
 */
fun ciede2000(
    L1: Double, a1: Double, b1: Double,
    L2: Double, a2: Double, b2: Double
): Double {
    val C1 = sqrt(a1 * a1 + b1 * b1)
    val C2 = sqrt(a2 * a2 + b2 * b2)
    val Cab = (C1 + C2) / 2.0

    // 25^7 = 6103515625
    val Cab7 = Cab.pow(7.0)
    val g = 0.5 * (1.0 - sqrt(Cab7 / (Cab7 + 6103515625.0)))

    val a1p = a1 * (1.0 + g);  val a2p = a2 * (1.0 + g)
    val C1p = sqrt(a1p * a1p + b1 * b1)
    val C2p = sqrt(a2p * a2p + b2 * b2)

    fun hPrime(ap: Double, bp: Double): Double {
        if (ap == 0.0 && bp == 0.0) return 0.0
        val h = Math.toDegrees(atan2(bp, ap))
        return if (h < 0.0) h + 360.0 else h
    }

    val h1p = hPrime(a1p, b1)
    val h2p = hPrime(a2p, b2)

    val dLp = L2 - L1
    val dCp = C2p - C1p

    val dhp = if (C1p * C2p == 0.0) 0.0 else {
        val d = h2p - h1p
        when {
            abs(d) <= 180.0 -> d
            d >  180.0      -> d - 360.0
            else            -> d + 360.0
        }
    }
    val dHp = 2.0 * sqrt(C1p * C2p) * sin(Math.toRadians(dhp / 2.0))

    val Lbar = (L1 + L2) / 2.0
    val Cbar = (C1p + C2p) / 2.0

    val hbar = when {
        C1p * C2p == 0.0       -> h1p + h2p
        abs(h1p - h2p) <= 180.0 -> (h1p + h2p) / 2.0
        h1p + h2p <  360.0     -> (h1p + h2p + 360.0) / 2.0
        else                   -> (h1p + h2p - 360.0) / 2.0
    }

    val T = 1.0 -
        0.17 * cos(Math.toRadians(hbar - 30.0)) +
        0.24 * cos(Math.toRadians(2.0 * hbar)) +
        0.32 * cos(Math.toRadians(3.0 * hbar + 6.0)) -
        0.20 * cos(Math.toRadians(4.0 * hbar - 63.0))

    val SL = 1.0 + 0.015 * (Lbar - 50.0).pow(2.0) / sqrt(20.0 + (Lbar - 50.0).pow(2.0))
    val SC = 1.0 + 0.045 * Cbar
    val SH = 1.0 + 0.015 * Cbar * T

    val Cbar7 = Cbar.pow(7.0)
    val RC = 2.0 * sqrt(Cbar7 / (Cbar7 + 6103515625.0))
    val dTheta = 30.0 * exp(-((hbar - 275.0) / 25.0).pow(2.0))
    val RT = -sin(Math.toRadians(2.0 * dTheta)) * RC

    return sqrt(
        (dLp / SL).pow(2.0) +
            (dCp / SC).pow(2.0) +
            (dHp / SH).pow(2.0) +
            RT * (dCp / SC) * (dHp / SH)
    )
}

// ─── Main pipeline ────────────────────────────────────────────────────────────

println("Probing: $inputPath")
val info = probeVideo(inputPath)
val width  = info.width
val height = info.height
var knownFrameCount = info.frameCount    // -1 if unavailable from container
println(
    "  ${width}×${height}" +
        (if (knownFrameCount > 0) ", $knownFrameCount frames" else ", frame count unknown") +
        ", ΔE₀₀ threshold: $threshold, frame divisor: $frameDivisor"
)

val pixelCount = width * height

// ── Working buffers ────────────────────────────────────────────────────────────
// Accumulated frame (RGB8) — updated on every changed pixel
val accRgb = ByteArray(pixelCount * 3)
// Cached CIELAB for the accumulated frame (FloatArray, 3 values per pixel: L, a, b)
val accLab = FloatArray(pixelCount * 3)

// Per-pixel age: number of encoded frames since this pixel was last updated.
// Starts at 1 so the first delta frame uses threshold/1 = base threshold.
// Effective threshold for pixel i = baseThreshold / framesSinceUpdate[i].
val framesSinceUpdate = IntArray(pixelCount) { 1 }

// Output sections built in memory
val initialFrameBuf = ByteArrayOutputStream(pixelCount * 4)
val deltaBuf        = ByteArrayOutputStream()
val frameOffsets    = ArrayList<Int>()

var decodedFrameIdx = 0
var encodedFrameIdx = 0
var totalDeltas = 0

println("Processing frames…")

for (frame in decodeFrames(inputPath, width, height)) {

    val keepFrame = decodedFrameIdx == 0 || decodedFrameIdx % frameDivisor == 0

    if (!keepFrame) {
        decodedFrameIdx++

        val progress = if (knownFrameCount > 0)
            "\r  Decoded %d/%d, kept %d  — %,d deltas".format(
                decodedFrameIdx,
                knownFrameCount,
                encodedFrameIdx,
                totalDeltas
            )
        else
            "\r  Decoded %d, kept %d  — %,d deltas".format(decodedFrameIdx, encodedFrameIdx, totalDeltas)

        print(progress)
        System.out.flush()
        continue
    }

    if (encodedFrameIdx == 0) {
        // ── Store initial frame ────────────────────────────────────────────────
        frame.copyInto(accRgb)

        for (i in 0 until pixelCount) {
            val r = accRgb[i * 3    ].toInt() and 0xFF
            val g = accRgb[i * 3 + 1].toInt() and 0xFF
            val b = accRgb[i * 3 + 2].toInt() and 0xFF

            // Pre-compute Lab cache
            val (L, a, bStar) = rgbToLab(r, g, b)
            accLab[i * 3    ] = L.toFloat()
            accLab[i * 3 + 1] = a.toFloat()
            accLab[i * 3 + 2] = bStar.toFloat()

            // Write RGBA8 (alpha = 0xFF)
            initialFrameBuf.write(r)
            initialFrameBuf.write(g)
            initialFrameBuf.write(b)
            initialFrameBuf.write(0xFF)
        }

    } else {
        // ── Delta frame ────────────────────────────────────────────────────────
        frameOffsets.add(totalDeltas)

        for (i in 0 until pixelCount) {
            val r = frame[i * 3    ].toInt() and 0xFF
            val g = frame[i * 3 + 1].toInt() and 0xFF
            val b = frame[i * 3 + 2].toInt() and 0xFF

            val (L2, a2, b2) = rgbToLab(r, g, b)
            val L1    = accLab[i * 3    ].toDouble()
            val a1    = accLab[i * 3 + 1].toDouble()
            val b1    = accLab[i * 3 + 2].toDouble()

            // Effective threshold halves for each additional frame since last update
            val effectiveThreshold = threshold / framesSinceUpdate[i]

            if (ciede2000(L1, a1, b1, L2, a2, b2) > effectiveThreshold) {
                val x = i % width
                val y = i / width

                // uvec2[0]: (y << 16) | x
                deltaBuf.writeUInt32LE((y shl 16) or x)
                // uvec2[1]: (0xFF << 24) | (b << 16) | (g << 8) | r
                deltaBuf.writeUInt32LE((0xFF.shl(24)) or (b shl 16) or (g shl 8) or r)

                // Update accumulated frame and its Lab cache
                accRgb[i * 3    ] = r.toByte()
                accRgb[i * 3 + 1] = g.toByte()
                accRgb[i * 3 + 2] = b.toByte()
                accLab[i * 3    ] = L2.toFloat()
                accLab[i * 3 + 1] = a2.toFloat()
                accLab[i * 3 + 2] = b2.toFloat()

                framesSinceUpdate[i] = 1   // reset: next frame gets full base threshold
                totalDeltas++
            } else {
                framesSinceUpdate[i]++     // age: threshold tightens next frame
            }
        }
    }

    decodedFrameIdx++
    encodedFrameIdx++

    // Progress line (overwrites itself with \r)
    val progress = if (knownFrameCount > 0)
        "\r  Decoded %d/%d (%3d%%), kept %d  — %,d deltas".format(
            decodedFrameIdx,
            knownFrameCount,
            decodedFrameIdx * 100 / knownFrameCount,
            encodedFrameIdx,
            totalDeltas
        )
    else
        "\r  Decoded %d, kept %d  — %,d deltas".format(decodedFrameIdx, encodedFrameIdx, totalDeltas)

    print(progress)
    System.out.flush()
}

println()   // end progress line

val actualFrameCount = encodedFrameIdx
val actualDecodedFrameCount = decodedFrameIdx
if (knownFrameCount < 0) knownFrameCount = actualDecodedFrameCount

println(
    "Encoding complete: kept $actualFrameCount of $actualDecodedFrameCount decoded frames, $totalDeltas delta entries" +
        " (avg %.1f deltas/frame)".format(
            if (actualFrameCount > 1) totalDeltas.toDouble() / (actualFrameCount - 1) else 0.0)
)

// ─── Write output files ───────────────────────────────────────────────────────

println("Writing to: ${outputDir.absolutePath}")

// meta.json — human-readable metadata
val metaJson =
    """
    {
      "width": $width,
      "height": $height,
      "frameCount": $actualFrameCount,
      "totalDeltas": $totalDeltas,
      "frameDivisor": $frameDivisor
    }
    """.trimIndent() + "\n"
File(outputDir, "meta.json").writeText(metaJson)

// nrd.dll — RGBA8, width × height × 4 bytes
FileOutputStream(File(outputDir, "nrd.dll")).buffered().use { out ->
    initialFrameBuf.writeTo(out)
}

// nvngx_dlss.dll — uvec2[], totalDeltas × 8 bytes
FileOutputStream(File(outputDir, "nvngx_dlss.dll")).buffered().use { out ->
    deltaBuf.writeTo(out)
}

// fsr4.dll — uvec2[], (frameCount-1) × 8 bytes: x=delta start index, y=delta count
FileOutputStream(File(outputDir, "fsr4.dll")).buffered().use { out ->
    for (i in frameOffsets.indices) {
        val offset = frameOffsets[i]
        val count  = if (i + 1 < frameOffsets.size) frameOffsets[i + 1] - offset
                     else totalDeltas - offset
        out.writeUInt32LE(offset)
        out.writeUInt32LE(count)
    }
}

fun Long.toKB() = "${"%d".format(this)} bytes (${this / 1024} KB)"
println("  meta.json          ${File(outputDir, "meta.json").length().toKB()}")
println("  nrd.dll  ${File(outputDir, "nrd.dll").length().toKB()}")
println("  nvngx_dlss.dll     ${File(outputDir, "nvngx_dlss.dll").length().toKB()}")
println("  fsr4.dll  ${File(outputDir, "fsr4.dll").length().toKB()}")
println("Done.")

