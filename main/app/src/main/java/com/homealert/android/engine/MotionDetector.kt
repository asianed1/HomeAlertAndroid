package com.homealert.android.engine

import androidx.camera.core.ImageProxy
import com.homealert.android.data.model.MotionBoundingBox
import com.homealert.android.data.model.ZoneLayout
import kotlin.math.abs

/**
 * Adaptive 4-Stage Y-Plane Computer Vision Motion & Object Detection Engine:
 * 1. Portrait Rotation-Aware Subsampling (~3.5 FPS, applies ImageInfo.rotationDegrees)
 * 2. Selective Running-Average (EMA) Background Model + Illumination-Bias Normalization + Global Exposure Jump Guard
 * 3. 3x3 Morphological Despeckling (spatial neighbor consensus erases isolated grain/insects)
 * 4. 8-Connected Component Object Clustering + Proximity Merging (locks tight green box onto primary moving object)
 *    paired with 2-frame debounce, 4/6-Zone dual-line hysteresis guardbands, and configurable cooldown.
 */
class MotionDetector(
    private val minFrameIntervalMs: Long = 100L, // ~10 FPS catches quick finger/hand waves reliably
    private val requiredConsecutiveFrames: Int = 1,
    private val globalShiftDominanceRatio: Float = 0.88f,
    private val globalShiftMinMeanDelta: Float = 18.0f,
    private val halfGuardband: Float = 0.03f // ~6% wide dual-line border guardband
) {
    data class Config(
        val sensitivityAreaPercent: Float = 0.4f,
        val pixelLumaDeltaThreshold: Int = 9,
        val cooldownSeconds: Int = 20,
        val requireRegionCrossing: Boolean = false,
        val zoneLayout: ZoneLayout = ZoneLayout.FOUR_ZONES
    )

    data class SubsampledLumaFrame(
        val bytes: ByteArray,
        val width: Int,
        val height: Int
    )

    private data class BlobStats(
        val pixelCount: Int,
        val minX: Int,
        val minY: Int,
        val maxX: Int,
        val maxY: Int,
        val sumX: Long,
        val sumY: Long
    )

    private data class QuadrantHistogramMetric(
        val totalChangedPercent: Float,
        val dominantZoneIndex: Int,
        val dominantZoneShiftFraction: Float
    )

    sealed class AnalysisResult {
        data object Throttled : AnalysisResult()
        data object BaselineCaptured : AnalysisResult()
        data class GlobalExposureSuppressed(
            val meanSignedDelta: Float,
            val dominantDirectionRatio: Float
        ) : AnalysisResult()

        data class Idle(
            val changedAreaPercent: Float,
            val consecutiveFrames: Int,
            val cooldownRemainingSeconds: Int,
            val boundingBox: MotionBoundingBox? = null
        ) : AnalysisResult()

        data class Triggered(
            val changedAreaPercent: Float,
            val timestampMs: Long,
            val boundingBox: MotionBoundingBox? = null
        ) : AnalysisResult()
    }

    private var previousLuma: ByteArray? = null
    private var backgroundLuma: FloatArray? = null
    private var lastAnalyzedTimestampMs: Long = 0L
    private var lastTriggerTimestampMs: Long = Long.MIN_VALUE / 2
    private var consecutiveMotionCount: Int = 0
    private var staticObjectFramesCount: Int = 0
    private var activeSequenceOriginLabel: String? = null
    private var lastOriginZoneSeenMs: Long = 0L

    private val originMemoryWindowMs: Long = 4_000L

    fun reset() {
        previousLuma = null
        backgroundLuma = null
        lastAnalyzedTimestampMs = 0L
        consecutiveMotionCount = 0
        staticObjectFramesCount = 0
        activeSequenceOriginLabel = null
        lastOriginZoneSeenMs = 0L
    }

    fun analyzeFrame(
        lumaSamples: ByteArray,
        timestampMs: Long,
        config: Config,
        width: Int = lumaSamples.size,
        height: Int = 1,
        previewOnly: Boolean = false
    ): AnalysisResult {
        if (lastAnalyzedTimestampMs != 0L && (timestampMs - lastAnalyzedTimestampMs) < minFrameIntervalMs) {
            return AnalysisResult.Throttled
        }
        lastAnalyzedTimestampMs = timestampMs

        val totalPixels = lumaSamples.size
        val prev = previousLuma
        val bg = backgroundLuma
        if (prev == null || bg == null || prev.size != totalPixels || bg.size != totalPixels) {
            previousLuma = lumaSamples.copyOf()
            backgroundLuma = FloatArray(totalPixels) { idx -> (lumaSamples[idx].toInt() and 0xFF).toFloat() }
            consecutiveMotionCount = 0
            staticObjectFramesCount = 0
            activeSequenceOriginLabel = null
            lastOriginZoneSeenMs = 0L
            return AnalysisResult.BaselineCaptured
        }

        if (totalPixels == 0 || width <= 0 || height <= 0) {
            return AnalysisResult.Idle(0f, 0, 0, null)
        }

        // 1. Instantaneous whole-frame light-switch / flash check (requires >= 88% uniform shift)
        var positiveShifts = 0
        var negativeShifts = 0
        var signedDeltaSum = 0L

        for (i in 0 until totalPixels) {
            val cur = lumaSamples[i].toInt() and 0xFF
            val old = prev[i].toInt() and 0xFF
            val signedDelta = cur - old
            signedDeltaSum += signedDelta
            if (signedDelta > 6) positiveShifts++
            else if (signedDelta < -6) negativeShifts++
        }

        val meanSignedDelta = signedDeltaSum.toFloat() / totalPixels.toFloat()
        val dominantRatio = maxOf(positiveShifts, negativeShifts).toFloat() / totalPixels.toFloat()
        val deltaThreshold = config.pixelLumaDeltaThreshold.toFloat()

        val isGlobalExposureCandidate =
            dominantRatio >= globalShiftDominanceRatio &&
                abs(meanSignedDelta) >= globalShiftMinMeanDelta

        if (isGlobalExposureCandidate) {
            // Compute exact p10..p90 spread of signed pixel deltas via 511-bin histogram.
            // A true uniform light-switch / cloud jump has tight p90 - p10 spread (< 16 luma);
            // a close hand + concurrent AE creates a bimodal split (wide p90 - p10 spread) and must trigger.
            val hist = IntArray(511)
            for (i in 0 until totalPixels) {
                val cur = lumaSamples[i].toInt() and 0xFF
                val old = prev[i].toInt() and 0xFF
                val d = (cur - old).coerceIn(-255, 255)
                hist[d + 255]++
            }
            val p10Target = (totalPixels * 0.10f).toInt().coerceAtLeast(1)
            val p90Target = (totalPixels * 0.90f).toInt().coerceAtLeast(1)
            var cumulative = 0
            var p10 = 0
            var p90 = 0
            var foundP10 = false
            for (bin in 0 until 511) {
                cumulative += hist[bin]
                if (!foundP10 && cumulative >= p10Target) {
                    p10 = bin - 255
                    foundP10 = true
                }
                if (cumulative >= p90Target) {
                    p90 = bin - 255
                    break
                }
            }
            val deltaSpread = p90 - p10
            if (deltaSpread < 16) {
                previousLuma = lumaSamples.copyOf()
                for (i in 0 until totalPixels) {
                    bg[i] = (bg[i] + meanSignedDelta).coerceIn(0f, 255f)
                }
                consecutiveMotionCount = 0
                staticObjectFramesCount = 0
                activeSequenceOriginLabel = null
                lastOriginZoneSeenMs = 0L
                return AnalysisResult.GlobalExposureSuppressed(
                    meanSignedDelta = meanSignedDelta,
                    dominantDirectionRatio = dominantRatio
                )
            }
        }

        // 2. Illumination-Normalized Difference against Adaptive Running Background Model
        val rawBgDiff = FloatArray(totalPixels)
        var quietDeltaSum = 0.0
        var quietCount = 0

        for (i in 0 until totalPixels) {
            val cur = (lumaSamples[i].toInt() and 0xFF).toFloat()
            val diff = cur - bg[i]
            rawBgDiff[i] = diff
            if (abs(diff) < deltaThreshold) {
                quietDeltaSum += diff
                quietCount++
            }
        }

        // Compensate for gradual sunlight / auto-exposure drift when >= 25% of scene is calm background
        val illuminationBias = if (quietCount >= totalPixels / 4 && quietCount > 0) {
            (quietDeltaSum / quietCount.toDouble()).toFloat().coerceIn(-15f, 15f)
        } else {
            0f
        }

        val rawMask = BooleanArray(totalPixels)
        for (i in 0 until totalPixels) {
            if (abs(rawBgDiff[i] - illuminationBias) >= deltaThreshold) {
                rawMask[i] = true
            }
        }

        // 3. Spatial Morphological Despeckling (3x3 neighbor consensus in 2D, 1D neighbor check for 1D slices)
        val cleanMask = BooleanArray(totalPixels)
        if (width >= 3 && height >= 3 && width * height == totalPixels) {
            for (y in 0 until height) {
                val yMin = (y - 1).coerceAtLeast(0)
                val yMax = (y + 1).coerceAtMost(height - 1)
                for (x in 0 until width) {
                    val idx = y * width + x
                    if (!rawMask[idx]) continue
                    val xMin = (x - 1).coerceAtLeast(0)
                    val xMax = (x + 1).coerceAtMost(width - 1)
                    var neighbors = 0
                    for (ny in yMin..yMax) {
                        val rowOffset = ny * width
                        for (nx in xMin..xMax) {
                            val nIdx = rowOffset + nx
                            if (nIdx != idx && rawMask[nIdx]) {
                                neighbors++
                            }
                        }
                    }
                    if (neighbors >= 2) {
                        cleanMask[idx] = true
                    }
                }
            }
        } else {
            for (i in 0 until totalPixels) {
                if (!rawMask[i]) continue
                val hasLeft = i > 0 && rawMask[i - 1]
                val hasRight = i + 1 < totalPixels && rawMask[i + 1]
                if (hasLeft || hasRight) {
                    cleanMask[i] = true
                }
            }
        }

        // 4. Connected-Component Clustering (8-connected BFS) to isolate the primary moving object
        val minClusterPixels = (totalPixels * 0.00015f).toInt().coerceIn(3, 6)
        val clusters = extractConnectedBlobs(cleanMask, width, height, totalPixels, minClusterPixels)

        var objectPixelCount = 0
        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1
        var sumX = 0L
        var sumY = 0L

        if (clusters.isNotEmpty()) {
            val primary = clusters.maxByOrNull { it.pixelCount }!!
            val marginX = (width * 0.18f).toInt().coerceAtLeast(2)
            val marginY = (height * 0.18f).toInt().coerceAtLeast(1)

            for (blob in clusters) {
                val overlapsOrNear =
                    blob === primary || (
                        blob.maxX >= primary.minX - marginX &&
                            blob.minX <= primary.maxX + marginX &&
                            blob.maxY >= primary.minY - marginY &&
                            blob.minY <= primary.maxY + marginY
                        )
                if (overlapsOrNear) {
                    objectPixelCount += blob.pixelCount
                    if (blob.minX < minX) minX = blob.minX
                    if (blob.maxX > maxX) maxX = blob.maxX
                    if (blob.minY < minY) minY = blob.minY
                    if (blob.maxY > maxY) maxY = blob.maxY
                    sumX += blob.sumX
                    sumY += blob.sumY
                }
            }
        }

        // 4.2 Per-Quadrant Soft 32-Bin Brightness Histogram Change (immune to fragmentation)
        val histMetric = computeQuadrantHistogramMetric(
            lumaSamples = lumaSamples,
            bg = bg,
            illuminationBias = illuminationBias,
            width = width,
            height = height,
            totalPixels = totalPixels,
            layout = config.zoneLayout
        )

        var activeBoxPixelCount = objectPixelCount
        val is2DFrame = width * height == totalPixels && height > 1
        if (activeBoxPixelCount == 0 && histMetric.totalChangedPercent >= config.sensitivityAreaPercent) {
            val cols = config.zoneLayout.cols
            val rows = config.zoneLayout.rows
            val dCol = histMetric.dominantZoneIndex % cols
            val dRow = histMetric.dominantZoneIndex / cols
            val zMinX = (dCol * width) / cols
            val zMaxX = (((dCol + 1) * width) / cols - 1).coerceAtLeast(zMinX)
            val zMinY = if (is2DFrame) (dRow * height) / rows else 0
            val zMaxY = if (is2DFrame) (((dRow + 1) * height) / rows - 1).coerceAtLeast(zMinY) else 0

            val softThreshold = (deltaThreshold * 0.65f).coerceAtLeast(5f)
            var softCount = 0
            var sMinX = width
            var sMinY = height
            var sMaxX = -1
            var sMaxY = -1
            var sSumX = 0L
            var sSumY = 0L

            for (y in zMinY..zMaxY) {
                val rowBase = y * width
                for (x in zMinX..zMaxX) {
                    val idx = rowBase + x
                    if (idx < totalPixels && abs(rawBgDiff[idx] - illuminationBias) >= softThreshold) {
                        softCount++
                        if (x < sMinX) sMinX = x
                        if (x > sMaxX) sMaxX = x
                        if (y < sMinY) sMinY = y
                        if (y > sMaxY) sMaxY = y
                        sSumX += x
                        sSumY += y
                    }
                }
            }

            if (softCount > 0) {
                activeBoxPixelCount = softCount
                minX = sMinX
                minY = sMinY
                maxX = sMaxX
                maxY = sMaxY
                sumX = sSumX
                sumY = sSumY
            } else {
                activeBoxPixelCount = 1
                minX = zMinX
                minY = zMinY
                maxX = zMaxX
                maxY = zMaxY
                sumX = ((zMinX + zMaxX) / 2).toLong()
                sumY = ((zMinY + zMaxY) / 2).toLong()
            }
        }

        // 4.5 Temporal Frame-to-Frame Motion Verification:
        // Reject stationary objects (|cur - prev| == 0) left behind by baseline offsets or settling scenes,
        // while keeping soft/blurred edges of moving fingers, hands, and bodies responsive.
        val temporalThreshold = maxOf(3, (deltaThreshold * 0.25f).toInt())
        val hasTemporalMotion = if (activeBoxPixelCount > 0) {
            val minTemporalPixels = (totalPixels * 0.00008f).toInt().coerceIn(2, 3)
            var temporalActiveCount = 0

            if (is2DFrame) {
                val padMinX = (minX - 2).coerceAtLeast(0)
                val padMaxX = (maxX + 2).coerceAtMost(width - 1)
                val padMinY = (minY - 2).coerceAtLeast(0)
                val padMaxY = (maxY + 2).coerceAtMost(height - 1)

                for (y in padMinY..padMaxY) {
                    val rowBase = y * width
                    for (x in padMinX..padMaxX) {
                        val idx = rowBase + x
                        val curVal = lumaSamples[idx].toInt() and 0xFF
                        val oldVal = prev[idx].toInt() and 0xFF
                        if (abs(curVal - oldVal) >= temporalThreshold) {
                            if (objectPixelCount == 0) {
                                temporalActiveCount++
                            } else {
                                var hasNeighbor = false
                                val nyMin = (y - 1).coerceAtLeast(0)
                                val nyMax = (y + 1).coerceAtMost(height - 1)
                                val nxMin = (x - 1).coerceAtLeast(0)
                                val nxMax = (x + 1).coerceAtMost(width - 1)
                                neighborLoop@ for (ny in nyMin..nyMax) {
                                    val nRow = ny * width
                                    for (nx in nxMin..nxMax) {
                                        val nIdx = nRow + nx
                                        if (nIdx != idx) {
                                            val nCur = lumaSamples[nIdx].toInt() and 0xFF
                                            val nOld = prev[nIdx].toInt() and 0xFF
                                            if (abs(nCur - nOld) >= temporalThreshold) {
                                                hasNeighbor = true
                                                break@neighborLoop
                                            }
                                        }
                                    }
                                }
                                if (hasNeighbor) temporalActiveCount++
                            }
                        }
                    }
                }
            } else {
                val padMin = (minX - 2).coerceAtLeast(0)
                val padMax = (maxX + 2).coerceAtMost(totalPixels - 1)
                for (i in padMin..padMax) {
                    val curVal = lumaSamples[i].toInt() and 0xFF
                    val oldVal = prev[i].toInt() and 0xFF
                    if (abs(curVal - oldVal) >= temporalThreshold) {
                        val leftOk = i > 0 && abs(
                            (lumaSamples[i - 1].toInt() and 0xFF) - (prev[i - 1].toInt() and 0xFF)
                        ) >= temporalThreshold
                        val rightOk = i + 1 < totalPixels && abs(
                            (lumaSamples[i + 1].toInt() and 0xFF) - (prev[i + 1].toInt() and 0xFF)
                        ) >= temporalThreshold
                        if (leftOk || rightOk) temporalActiveCount++
                    }
                }
            }

            temporalActiveCount >= minTemporalPixels
        } else {
            false
        }

        if (activeBoxPixelCount > 0 && !hasTemporalMotion) {
            staticObjectFramesCount++
        } else {
            staticObjectFramesCount = 0
        }

        if (activeSequenceOriginLabel != null &&
            (timestampMs - lastOriginZoneSeenMs) > originMemoryWindowMs
        ) {
            activeSequenceOriginLabel = null
            lastOriginZoneSeenMs = 0L
        }

        val boundingBox = if (activeBoxPixelCount > 0 && hasTemporalMotion) {
            val cx = ((sumX.toFloat() / activeBoxPixelCount.toFloat()) / width.toFloat().coerceAtLeast(1f))
                .coerceIn(0f, 1f)
            val cy = ((sumY.toFloat() / activeBoxPixelCount.toFloat()) / height.toFloat().coerceAtLeast(1f))
                .coerceIn(0f, 1f)

            val resolvedZone = resolveZoneWithHysteresis(cx, cy, config.zoneLayout, halfGuardband)
            val inGuardband = resolvedZone == null
            val origin = activeSequenceOriginLabel
            val crossedFrom = if (resolvedZone != null && origin != null && origin != resolvedZone) {
                origin
            } else {
                null
            }

            MotionBoundingBox(
                left = (minX.toFloat() / width.toFloat()).coerceIn(0f, 1f),
                top = (minY.toFloat() / height.toFloat()).coerceIn(0f, 1f),
                right = ((maxX + 1).toFloat() / width.toFloat()).coerceIn(0f, 1f),
                bottom = ((maxY + 1).toFloat() / height.toFloat()).coerceIn(0f, 1f),
                centroidX = cx,
                centroidY = cy,
                zoneLabel = resolvedZone ?: "Border Band",
                crossedFromLabel = crossedFrom,
                inGuardband = inGuardband
            )
        } else {
            null
        }

        val pixelAreaPercent = (objectPixelCount.toFloat() / totalPixels.toFloat()) * 100f
        val changedPercent = if (hasTemporalMotion) {
            maxOf(pixelAreaPercent, histMetric.totalChangedPercent)
        } else {
            0f
        }

        val cooldownMs = config.cooldownSeconds * 1000L
        val elapsedSinceTrigger = timestampMs - lastTriggerTimestampMs
        val cooldownRemaining = if (elapsedSinceTrigger < cooldownMs) {
            ((cooldownMs - elapsedSinceTrigger + 999L) / 1000L).toInt().coerceAtLeast(1)
        } else {
            0
        }

        // 5. Selective Adaptive Background Model Update + Frame History Update
        previousLuma = lumaSamples.copyOf()
        val isSignificantMotion = hasTemporalMotion && changedPercent >= config.sensitivityAreaPercent && boundingBox != null
        for (i in 0 until totalPixels) {
            val cur = (lumaSamples[i].toInt() and 0xFF).toFloat()
            val alpha = when {
                cooldownRemaining > 0 -> 0.35f
                !rawMask[i] -> 0.08f
                !hasTemporalMotion && staticObjectFramesCount >= 6 -> 0.25f // Absorb persistently unmoving objects after ~1s
                !hasTemporalMotion -> 0.03f // Preserve slow movers / brief pauses without wiping target
                !isSignificantMotion -> 0.02f // Hold partial emerging motion intact
                else -> 0.015f // Hold active movers against background
            }
            bg[i] = bg[i] + alpha * (cur - bg[i])
        }

        if (cooldownRemaining > 0) {
            consecutiveMotionCount = 0
            activeSequenceOriginLabel = null
            lastOriginZoneSeenMs = 0L
        } else if (isSignificantMotion) {
            val hadPriorZoneInWindow = activeSequenceOriginLabel != null
            if (!boundingBox.inGuardband) {
                if (!hadPriorZoneInWindow) {
                    activeSequenceOriginLabel = boundingBox.zoneLabel
                }
                lastOriginZoneSeenMs = timestampMs
            } else if (hadPriorZoneInWindow) {
                // Keep origin alive while passing through a dual-line guardband
                lastOriginZoneSeenMs = timestampMs
            }

            consecutiveMotionCount++

            val crossedDualBorder = boundingBox.crossedFromLabel != null
            val readyToTrigger = if (config.requireRegionCrossing) {
                crossedDualBorder && (consecutiveMotionCount >= requiredConsecutiveFrames || hadPriorZoneInWindow)
            } else {
                consecutiveMotionCount >= requiredConsecutiveFrames
            }

            if (!previewOnly && readyToTrigger) {
                lastTriggerTimestampMs = timestampMs
                consecutiveMotionCount = 0
                staticObjectFramesCount = 0
                activeSequenceOriginLabel = null
                lastOriginZoneSeenMs = 0L
                return AnalysisResult.Triggered(
                    changedAreaPercent = changedPercent,
                    timestampMs = timestampMs,
                    boundingBox = boundingBox
                )
            }
        } else {
            consecutiveMotionCount = 0
            if (!hasTemporalMotion && staticObjectFramesCount >= 2) {
                activeSequenceOriginLabel = null
                lastOriginZoneSeenMs = 0L
            }
        }

        return AnalysisResult.Idle(
            changedAreaPercent = changedPercent,
            consecutiveFrames = consecutiveMotionCount,
            cooldownRemainingSeconds = cooldownRemaining,
            boundingBox = boundingBox
        )
    }

    private fun computeQuadrantHistogramMetric(
        lumaSamples: ByteArray,
        bg: FloatArray,
        illuminationBias: Float,
        width: Int,
        height: Int,
        totalPixels: Int,
        layout: ZoneLayout
    ): QuadrantHistogramMetric {
        val cols = layout.cols
        val rows = layout.rows
        val zoneCount = cols * rows
        val bins = 32
        val curHist = FloatArray(zoneCount * bins)
        val bgHist = FloatArray(zoneCount * bins)
        val zoneCounts = IntArray(zoneCount)
        val is2D = width * height == totalPixels && height > 1

        for (i in 0 until totalPixels) {
            val x = i % width
            val y = if (is2D) i / width else 0
            val colIdx = ((x * cols) / width).coerceIn(0, cols - 1)
            val rowIdx = if (is2D) ((y * rows) / height).coerceIn(0, rows - 1) else 0
            val z = rowIdx * cols + colIdx
            val zBase = z * bins
            zoneCounts[z]++

            val curAdj = ((lumaSamples[i].toInt() and 0xFF).toFloat() - illuminationBias).coerceIn(0f, 255f)
            val cPos = ((curAdj - 4f) / 8f).coerceIn(0f, 30.9999f)
            val cBin = cPos.toInt()
            val cFrac = cPos - cBin
            curHist[zBase + cBin] += (1f - cFrac)
            curHist[zBase + cBin + 1] += cFrac

            val bgVal = bg[i].coerceIn(0f, 255f)
            val bPos = ((bgVal - 4f) / 8f).coerceIn(0f, 30.9999f)
            val bBin = bPos.toInt()
            val bFrac = bPos - bBin
            bgHist[zBase + bBin] += (1f - bFrac)
            bgHist[zBase + bBin + 1] += bFrac
        }

        var weightedTotalPercent = 0f
        var dominantIdx = 0
        var dominantShift = 0f

        for (z in 0 until zoneCount) {
            val count = zoneCounts[z]
            if (count <= 0) continue
            val zBase = z * bins
            var l1 = 0f
            for (b in 0 until bins) {
                l1 += abs(curHist[zBase + b] - bgHist[zBase + b])
            }
            val rawShift = (0.5f * l1 / count.toFloat()).coerceIn(0f, 1f)
            val effectiveShift = (rawShift - 0.008f).coerceAtLeast(0f)
            weightedTotalPercent += (count.toFloat() / totalPixels.toFloat()) * effectiveShift * 100f
            if (effectiveShift > dominantShift) {
                dominantShift = effectiveShift
                dominantIdx = z
            }
        }

        return QuadrantHistogramMetric(
            totalChangedPercent = weightedTotalPercent,
            dominantZoneIndex = dominantIdx,
            dominantZoneShiftFraction = dominantShift
        )
    }

    private fun extractConnectedBlobs(
        mask: BooleanArray,
        width: Int,
        height: Int,
        totalPixels: Int,
        minClusterPixels: Int
    ): List<BlobStats> {
        val visited = BooleanArray(totalPixels)
        val queue = IntArray(totalPixels)
        val blobs = mutableListOf<BlobStats>()
        val is2D = width * height == totalPixels && height > 1

        for (start in 0 until totalPixels) {
            if (!mask[start] || visited[start]) continue

            var head = 0
            var tail = 0
            queue[tail++] = start
            visited[start] = true

            var count = 0
            var minX = width
            var minY = height
            var maxX = -1
            var maxY = -1
            var sumX = 0L
            var sumY = 0L

            while (head < tail) {
                val curr = queue[head++]
                val cx = curr % width
                val cy = curr / width

                count++
                if (cx < minX) minX = cx
                if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy
                if (cy > maxY) maxY = cy
                sumX += cx
                sumY += cy

                if (is2D) {
                    val yMin = (cy - 1).coerceAtLeast(0)
                    val yMax = (cy + 1).coerceAtMost(height - 1)
                    val xMin = (cx - 1).coerceAtLeast(0)
                    val xMax = (cx + 1).coerceAtMost(width - 1)
                    for (ny in yMin..yMax) {
                        val rowOffset = ny * width
                        for (nx in xMin..xMax) {
                            val nIdx = rowOffset + nx
                            if (mask[nIdx] && !visited[nIdx]) {
                                visited[nIdx] = true
                                queue[tail++] = nIdx
                            }
                        }
                    }
                } else {
                    if (curr > 0 && mask[curr - 1] && !visited[curr - 1]) {
                        visited[curr - 1] = true
                        queue[tail++] = curr - 1
                    }
                    if (curr + 1 < totalPixels && mask[curr + 1] && !visited[curr + 1]) {
                        visited[curr + 1] = true
                        queue[tail++] = curr + 1
                    }
                }
            }

            if (count >= minClusterPixels) {
                blobs.add(
                    BlobStats(
                        pixelCount = count,
                        minX = minX,
                        minY = minY,
                        maxX = maxX,
                        maxY = maxY,
                        sumX = sumX,
                        sumY = sumY
                    )
                )
            }
        }
        return blobs
    }

    companion object {
        /**
         * Resolves a centroid (cx, cy in 0..1) into a 4-Zone (2x2) or 6-Zone (3x2) label,
         * returning null when the centroid lies inside any dual-line border guardband.
         */
        fun resolveZoneWithHysteresis(
            cx: Float,
            cy: Float,
            layout: ZoneLayout,
            halfBand: Float = 0.03f
        ): String? {
            for (k in 1 until layout.cols) {
                val border = k.toFloat() / layout.cols.toFloat()
                if (cx >= (border - halfBand) && cx <= (border + halfBand)) {
                    return null
                }
            }
            for (r in 1 until layout.rows) {
                val border = r.toFloat() / layout.rows.toFloat()
                if (cy >= (border - halfBand) && cy <= (border + halfBand)) {
                    return null
                }
            }

            val colIdx = (cx * layout.cols).toInt().coerceIn(0, layout.cols - 1)
            val rowIdx = (cy * layout.rows).toInt().coerceIn(0, layout.rows - 1)
            val rowName = if (rowIdx == 0) "Top" else "Bottom"
            val colName = when (layout) {
                ZoneLayout.FOUR_ZONES -> if (colIdx == 0) "Left" else "Right"
                ZoneLayout.SIX_ZONES -> when (colIdx) {
                    0 -> "Left"
                    1 -> "Center"
                    else -> "Right"
                }
            }
            return "$rowName-$colName"
        }

        fun rotateSubsampledLuma(
            rawBytes: ByteArray,
            srcWidth: Int,
            srcHeight: Int,
            rotationDegrees: Int
        ): SubsampledLumaFrame {
            val normalizedRot = ((rotationDegrees % 360) + 360) % 360
            if (normalizedRot == 0 || srcWidth <= 0 || srcHeight <= 0 || rawBytes.size != srcWidth * srcHeight) {
                return SubsampledLumaFrame(rawBytes, srcWidth, srcHeight)
            }

            val (outWidth, outHeight) = when (normalizedRot) {
                90, 270 -> srcHeight to srcWidth
                else -> srcWidth to srcHeight
            }
            val rotated = ByteArray(rawBytes.size)
            for (sy in 0 until srcHeight) {
                val srcRow = sy * srcWidth
                for (sx in 0 until srcWidth) {
                    val value = rawBytes[srcRow + sx]
                    val (dx, dy) = when (normalizedRot) {
                        90 -> (srcHeight - 1 - sy) to sx
                        180 -> (srcWidth - 1 - sx) to (srcHeight - 1 - sy)
                        270 -> sy to (srcWidth - 1 - sx)
                        else -> sx to sy
                    }
                    rotated[dy * outWidth + dx] = value
                }
            }
            return SubsampledLumaFrame(rotated, outWidth, outHeight)
        }

        fun extractSubsampledLuma(image: ImageProxy, sampleStep: Int = 3): SubsampledLumaFrame {
            val yPlane = image.planes[0]
            val buffer = yPlane.buffer
            val rowStride = yPlane.rowStride
            val pixelStride = yPlane.pixelStride
            val width = image.width
            val height = image.height

            val sampledCols = (width + sampleStep - 1) / sampleStep
            val sampledRows = (height + sampleStep - 1) / sampleStep
            val rawOutput = ByteArray(sampledCols * sampledRows)

            buffer.rewind()
            var outIdx = 0
            for (y in 0 until height step sampleStep) {
                val rowBase = y * rowStride
                for (x in 0 until width step sampleStep) {
                    val index = rowBase + x * pixelStride
                    if (index < buffer.limit() && outIdx < rawOutput.size) {
                        rawOutput[outIdx++] = buffer.get(index)
                    }
                }
            }
            return rotateSubsampledLuma(
                rawBytes = rawOutput,
                srcWidth = sampledCols,
                srcHeight = sampledRows,
                rotationDegrees = image.imageInfo.rotationDegrees
            )
        }
    }
}
