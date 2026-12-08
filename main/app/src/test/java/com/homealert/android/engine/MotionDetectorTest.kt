package com.homealert.android.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionDetectorTest {

    private fun solidFrame(size: Int, luma: Int): ByteArray =
        ByteArray(size) { luma.toByte() }

    private fun frameWithPatch(
        totalSize: Int,
        baseLuma: Int,
        patchStart: Int,
        patchCount: Int,
        patchLuma: Int
    ): ByteArray {
        val arr = ByteArray(totalSize) { baseLuma.toByte() }
        for (i in patchStart until (patchStart + patchCount).coerceAtMost(totalSize)) {
            arr[i] = patchLuma.toByte()
        }
        return arr
    }

    @Test
    fun identicalFramesRemainIdle() {
        val detector = MotionDetector(minFrameIntervalMs = 250L)
        val config = MotionDetector.Config(sensitivityAreaPercent = 5f, pixelLumaDeltaThreshold = 25, cooldownSeconds = 10)
        val frame = solidFrame(1000, 80)

        val r1 = detector.analyzeFrame(frame, 1_000L, config)
        assertTrue(r1 is MotionDetector.AnalysisResult.BaselineCaptured)

        val r2 = detector.analyzeFrame(frame, 1_300L, config)
        assertTrue(r2 is MotionDetector.AnalysisResult.Idle)
        assertEquals(0f, (r2 as MotionDetector.AnalysisResult.Idle).changedAreaPercent, 0.01f)
    }

    @Test
    fun throttlesFramesFasterThanInterval() {
        val detector = MotionDetector(minFrameIntervalMs = 280L)
        val config = MotionDetector.Config()
        val frame = solidFrame(100, 50)

        detector.analyzeFrame(frame, 1_000L, config)
        val throttled = detector.analyzeFrame(frame, 1_100L, config)
        assertTrue(throttled is MotionDetector.AnalysisResult.Throttled)
    }

    @Test
    fun requiresTwoConsecutiveFramesDebounceBeforeTriggering() {
        val detector = MotionDetector(minFrameIntervalMs = 200L, requiredConsecutiveFrames = 2)
        val config = MotionDetector.Config(sensitivityAreaPercent = 5f, pixelLumaDeltaThreshold = 25, cooldownSeconds = 15)

        val bg = solidFrame(1000, 60)
        val motion1 = frameWithPatch(1000, 60, patchStart = 100, patchCount = 120, patchLuma = 180)
        val motion2 = frameWithPatch(1000, 60, patchStart = 220, patchCount = 120, patchLuma = 180)

        detector.analyzeFrame(bg, 1_000L, config)

        // Frame 1 with localized 12% motion should debounce (count = 1/2), not trigger yet
        val firstHit = detector.analyzeFrame(motion1, 1_300L, config)
        assertTrue(firstHit is MotionDetector.AnalysisResult.Idle)
        assertEquals(1, (firstHit as MotionDetector.AnalysisResult.Idle).consecutiveFrames)

        // Frame 2 with localized motion confirms trigger
        val secondHit = detector.analyzeFrame(motion2, 1_600L, config)
        assertTrue(secondHit is MotionDetector.AnalysisResult.Triggered)
    }

    @Test
    fun globalExposureJumpIsFilteredWithoutFalseAlarm() {
        val detector = MotionDetector(minFrameIntervalMs = 200L)
        val config = MotionDetector.Config(sensitivityAreaPercent = 5f, pixelLumaDeltaThreshold = 25, cooldownSeconds = 15)

        val darkFrame = solidFrame(1000, 60)
        // Entire frame jumps +45 luma uniformly (e.g., cloud cleared or camera auto-exposure stepped up)
        val brightFrame = solidFrame(1000, 105)

        detector.analyzeFrame(darkFrame, 1_000L, config)
        val res = detector.analyzeFrame(brightFrame, 1_300L, config)
        assertTrue(res is MotionDetector.AnalysisResult.GlobalExposureSuppressed)
    }

    @Test
    fun enforcesCooldownTimerAfterTrigger() {
        val detector = MotionDetector(minFrameIntervalMs = 200L, requiredConsecutiveFrames = 2)
        val config = MotionDetector.Config(sensitivityAreaPercent = 5f, pixelLumaDeltaThreshold = 25, cooldownSeconds = 20)

        val bg = solidFrame(1000, 50)
        val m1 = frameWithPatch(1000, 50, 0, 100, 170)
        val m2 = frameWithPatch(1000, 50, 100, 100, 170)
        val m3 = frameWithPatch(1000, 50, 200, 100, 170)
        val m4 = frameWithPatch(1000, 50, 300, 100, 170)

        detector.analyzeFrame(bg, 1_000L, config)
        detector.analyzeFrame(m1, 1_300L, config)
        val triggered = detector.analyzeFrame(m2, 1_600L, config)
        assertTrue(triggered is MotionDetector.AnalysisResult.Triggered)

        // 5 seconds later: still inside 20s cooldown
        detector.analyzeFrame(m3, 6_000L, config)
        val duringCooldown = detector.analyzeFrame(m4, 6_300L, config)
        assertTrue(duringCooldown is MotionDetector.AnalysisResult.Idle)
        assertTrue((duringCooldown as MotionDetector.AnalysisResult.Idle).cooldownRemainingSeconds > 0)

        // 21 seconds after trigger: cooldown cleared, can trigger again
        detector.analyzeFrame(m1, 22_000L, config)
        val afterCooldown = detector.analyzeFrame(m2, 22_300L, config)
        assertTrue(afterCooldown is MotionDetector.AnalysisResult.Triggered)
    }

    private fun frameWith2DBox(
        width: Int,
        height: Int,
        baseLuma: Int,
        xRange: IntRange,
        yRange: IntRange,
        patchLuma: Int
    ): ByteArray {
        val arr = ByteArray(width * height) { baseLuma.toByte() }
        for (y in yRange) {
            for (x in xRange) {
                if (x in 0 until width && y in 0 until height) {
                    arr[y * width + x] = patchLuma.toByte()
                }
            }
        }
        return arr
    }

    @Test
    fun sixZoneDualLineHysteresisIgnoresGuardbandJitterAndTriggersOnFullCrossing() {
        val detector = MotionDetector(minFrameIntervalMs = 200L, requiredConsecutiveFrames = 2)
        val config = MotionDetector.Config(
            sensitivityAreaPercent = 4f,
            pixelLumaDeltaThreshold = 25,
            cooldownSeconds = 10,
            requireRegionCrossing = true,
            zoneLayout = com.homealert.android.data.model.ZoneLayout.SIX_ZONES
        )

        val w = 30
        val h = 20
        val bg = solidFrame(w * h, 50)
        // Top-Left zone (x in 1..6, y in 1..10 -> cx ~ 0.12, cy ~ 0.27)
        val topLeftA = frameWith2DBox(w, h, 50, 1..6, 1..10, 170)
        val topLeftB = frameWith2DBox(w, h, 50, 3..8, 1..10, 170)
        // Two consecutive frames hovering inside the Left|Center guardband (cx in 0.303..0.363)
        val guardbandA = frameWith2DBox(w, h, 50, 8..12, 0..12, 170)
        val guardbandB = frameWith2DBox(w, h, 50, 7..12, 0..12, 170)
        // Cleanly past second parallel border line into Top-Center (cx = 0.55, cy = 0.225)
        val topCenter = frameWith2DBox(w, h, 50, 14..19, 1..8, 170)

        detector.analyzeFrame(bg, 1_000L, config, w, h)
        val r1 = detector.analyzeFrame(topLeftA, 1_300L, config, w, h)
        assertTrue(r1 is MotionDetector.AnalysisResult.Idle)
        assertEquals("Top-Left", (r1 as MotionDetector.AnalysisResult.Idle).boundingBox?.zoneLabel)

        // Still inside Top-Left -> does not trigger
        val r2 = detector.analyzeFrame(topLeftB, 1_600L, config, w, h)
        assertTrue(r2 is MotionDetector.AnalysisResult.Idle)

        // Enters dual-line guardband only -> suspect, must NOT trigger yet
        val rBandEnter = detector.analyzeFrame(guardbandA, 1_900L, config, w, h)
        assertTrue(rBandEnter is MotionDetector.AnalysisResult.Idle)
        val rBandHover = detector.analyzeFrame(guardbandB, 2_200L, config, w, h)
        assertTrue(rBandHover is MotionDetector.AnalysisResult.Idle)
        assertTrue((rBandHover as MotionDetector.AnalysisResult.Idle).boundingBox?.inGuardband == true)

        // Exits past second parallel line into Top-Center -> confirmed crossing triggers!
        val r3 = detector.analyzeFrame(topCenter, 2_500L, config, w, h)
        assertTrue(r3 is MotionDetector.AnalysisResult.Triggered)
        val triggeredBox = (r3 as MotionDetector.AnalysisResult.Triggered).boundingBox
        assertEquals("Top-Center", triggeredBox?.zoneLabel)
        assertEquals("Top-Left", triggeredBox?.crossedFromLabel)
    }

    @Test
    fun fourZoneSingleBorderCrossingTriggersAfterPauseAndPreviewModeNeverTriggers() {
        val detector = MotionDetector(minFrameIntervalMs = 200L, requiredConsecutiveFrames = 2)
        val config = MotionDetector.Config(
            sensitivityAreaPercent = 4f,
            pixelLumaDeltaThreshold = 25,
            cooldownSeconds = 10,
            requireRegionCrossing = true,
            zoneLayout = com.homealert.android.data.model.ZoneLayout.FOUR_ZONES
        )

        val w = 30
        val h = 20
        val bg = solidFrame(w * h, 50)
        // Top-Left (24px -> cy = 0.175); Bottom-Left (48px -> cy = 0.775 > 0.53 guardband)
        val topLeft = frameWith2DBox(w, h, 50, 2..7, 2..5, 170)
        val topLeftShifted = frameWith2DBox(w, h, 50, 2..7, 3..6, 170)
        val bottomLeft = frameWith2DBox(w, h, 50, 2..9, 13..18, 170)

        // Setup previewOnly = true emits bounding box without triggering alert
        detector.analyzeFrame(bg, 1_000L, config, w, h, previewOnly = true)
        detector.analyzeFrame(topLeft, 1_300L, config, w, h, previewOnly = true)
        val previewCross = detector.analyzeFrame(bottomLeft, 1_600L, config, w, h, previewOnly = true)
        assertTrue(previewCross is MotionDetector.AnalysisResult.Idle)
        assertEquals("Bottom-Left", (previewCross as MotionDetector.AnalysisResult.Idle).boundingBox?.zoneLabel)
        assertEquals("Top-Left", previewCross.boundingBox?.crossedFromLabel)

        // Now armed (previewOnly = false): crosses horizontal dual-line border Top-Left -> Bottom-Left after pause
        detector.reset()
        detector.analyzeFrame(bg, 2_000L, config, w, h)
        detector.analyzeFrame(topLeft, 2_300L, config, w, h)
        detector.analyzeFrame(topLeftShifted, 3_300L, config, w, h) // brief 1s pause
        val rCross = detector.analyzeFrame(bottomLeft, 3_700L, config, w, h)
        assertTrue(rCross is MotionDetector.AnalysisResult.Triggered)
        assertEquals("Bottom-Left", (rCross as MotionDetector.AnalysisResult.Triggered).boundingBox?.zoneLabel)
        assertEquals("Top-Left", rCross.boundingBox?.crossedFromLabel)
    }

    @Test
    fun despecklingAndConnectedComponentsIsolatePrimaryObject() {
        val detector = MotionDetector(minFrameIntervalMs = 200L, requiredConsecutiveFrames = 2)
        val config = MotionDetector.Config(sensitivityAreaPercent = 4f, pixelLumaDeltaThreshold = 25, cooldownSeconds = 10)
        val w = 30
        val h = 20
        val bg = solidFrame(w * h, 50)

        // Intruder block in Top-Left (4..9, 2..9 = 48px -> right edge 10/30 = 0.333)
        val frame = frameWith2DBox(w, h, 50, 4..9, 2..9, 170)
        // Plus isolated single-pixel sensor noise & a distant minor flicker in Bottom-Right
        frame[18 * w + 28] = 200.toByte()
        frame[17 * w + 26] = 200.toByte()
        frame[19 * w + 25] = 200.toByte()
        frame[18 * w + 27] = 200.toByte() // small disconnected cluster in far corner (2x2? wait no, diagonal/small)
        frame[19 * w + 28] = 200.toByte()
        frame[19 * w + 27] = 200.toByte()

        detector.analyzeFrame(bg, 1_000L, config, w, h)
        val res = detector.analyzeFrame(frame, 1_300L, config, w, h, previewOnly = true)
        assertTrue(res is MotionDetector.AnalysisResult.Idle)
        val box = (res as MotionDetector.AnalysisResult.Idle).boundingBox!!
        assertEquals("Top-Left", box.zoneLabel)
        // Bounding box must stay tight around the primary object (<= 0.35), NOT span to x=29!
        assertTrue(box.right <= 0.35f)
        assertTrue(box.bottom <= 0.52f)
    }

    @Test
    fun slowMovingIntruderTriggersReliably() {
        val detector = MotionDetector(minFrameIntervalMs = 160L, requiredConsecutiveFrames = 2)
        val config = MotionDetector.Config(sensitivityAreaPercent = 5f, pixelLumaDeltaThreshold = 20, cooldownSeconds = 20)
        val w = 30
        val h = 20
        val bg = solidFrame(w * h, 50)
        // Intruder moves slowly (1px per frame -> 16 edge pixels changed between frames)
        val slowPos1 = frameWith2DBox(w, h, 50, 20..25, 4..11, 170)
        val slowPos2 = frameWith2DBox(w, h, 50, 21..26, 4..11, 170)

        detector.analyzeFrame(bg, 1_000L, config, w, h)
        val f1 = detector.analyzeFrame(slowPos1, 1_250L, config, w, h)
        assertTrue(f1 is MotionDetector.AnalysisResult.Idle)
        val f2 = detector.analyzeFrame(slowPos2, 1_500L, config, w, h)
        assertTrue(f2 is MotionDetector.AnalysisResult.Triggered)
    }

    @Test
    fun stationaryObjectNeverTriggersFalseSnapshot() {
        val detector = MotionDetector(minFrameIntervalMs = 160L, requiredConsecutiveFrames = 2)
        val config = MotionDetector.Config(sensitivityAreaPercent = 1.5f, pixelLumaDeltaThreshold = 16, cooldownSeconds = 20)
        val w = 30
        val h = 20
        val bg = solidFrame(w * h, 50)
        // A static object (e.g., chair or settled mug) appears relative to an unsettled baseline and never moves afterward
        val staticObject = frameWith2DBox(w, h, 50, 18..25, 4..12, 170)

        detector.analyzeFrame(bg, 1_000L, config, w, h)
        val f1 = detector.analyzeFrame(staticObject, 1_250L, config, w, h)
        assertTrue(f1 is MotionDetector.AnalysisResult.Idle)

        val f2 = detector.analyzeFrame(staticObject, 1_500L, config, w, h)
        assertTrue(f2 is MotionDetector.AnalysisResult.Idle)
        assertEquals(0, (f2 as MotionDetector.AnalysisResult.Idle).consecutiveFrames)

        val f3 = detector.analyzeFrame(staticObject, 1_750L, config, w, h)
        assertTrue(f3 is MotionDetector.AnalysisResult.Idle)
    }

    @Test
    fun smallMovingFingerTriggersAtDefaultSensitivity() {
        val detector = MotionDetector(minFrameIntervalMs = 160L, requiredConsecutiveFrames = 2)
        val config = MotionDetector.Config() // default: 1.5% area, 16 luma delta
        val w = 30
        val h = 20 // 600 px; 1.5% = 9 px
        val bg = solidFrame(w * h, 100)
        // Small moving finger (~2% of frame: 2x6 = 12 px) waves across FOV
        val finger1 = frameWith2DBox(w, h, 100, 12..13, 6..11, 145)
        val finger2 = frameWith2DBox(w, h, 100, 14..15, 6..11, 145)

        detector.analyzeFrame(bg, 1_000L, config, w, h)
        val f1 = detector.analyzeFrame(finger1, 1_200L, config, w, h)
        assertTrue(f1 is MotionDetector.AnalysisResult.Idle)

        val f2 = detector.analyzeFrame(finger2, 1_400L, config, w, h)
        assertTrue(f2 is MotionDetector.AnalysisResult.Triggered)
    }

    @Test
    fun gradualIlluminationDriftIsCompensatedWhileIsolatingObject() {
        val detector = MotionDetector(minFrameIntervalMs = 200L, requiredConsecutiveFrames = 2)
        val config = MotionDetector.Config(sensitivityAreaPercent = 4f, pixelLumaDeltaThreshold = 25, cooldownSeconds = 10)
        val w = 30
        val h = 20
        val bg = solidFrame(w * h, 60)
        val drift1 = solidFrame(w * h, 66)
        // Entire room drifts gradually (+6 -> +12 luma cumulative), AND an intruder (165) stands at Top-Right (20..25, 2..7)
        val drift2WithPerson = frameWith2DBox(w, h, 72, 20..25, 2..7, 165)

        detector.analyzeFrame(bg, 1_000L, config, w, h)
        detector.analyzeFrame(drift1, 1_300L, config, w, h, previewOnly = true)
        val res = detector.analyzeFrame(drift2WithPerson, 1_600L, config, w, h, previewOnly = true)
        assertTrue(res is MotionDetector.AnalysisResult.Idle)
        val box = (res as MotionDetector.AnalysisResult.Idle).boundingBox!!
        assertEquals("Top-Right", box.zoneLabel)
        assertTrue(box.left >= 0.60f)
    }

    @Test
    fun rotatesSubsampledLumaToMatchPortraitOrientation() {
        // Landscape 4x2 where top-left (0,0) = 99
        val raw = byteArrayOf(
            99, 1, 2, 3,
            4, 5, 6, 7
        )
        val rot90 = MotionDetector.rotateSubsampledLuma(raw, srcWidth = 4, srcHeight = 2, rotationDegrees = 90)
        assertEquals(2, rot90.width)
        assertEquals(4, rot90.height)
        // Rotating 90 deg CW places raw(0,0) at portrait top-right (x=1, y=0)
        assertEquals(99, rot90.bytes[0 * 2 + 1].toInt() and 0xFF)
    }

    @Test
    fun closeObjectWithAutoExposureShiftIsNotSuppressed() {
        val detector = MotionDetector(minFrameIntervalMs = 200L, requiredConsecutiveFrames = 2)
        val config = MotionDetector.Config(sensitivityAreaPercent = 5f, pixelLumaDeltaThreshold = 20, cooldownSeconds = 20)
        val w = 30
        val h = 20
        val daylightBg = solidFrame(w * h, 120)
        // Hand passes close in front of lens (luma 40) while camera auto-exposure drops scene 120 -> 104 (-16 global shift)
        val handWithAe1 = frameWith2DBox(w, h, 104, 10..17, 4..13, 40)
        val handWithAe2 = frameWith2DBox(w, h, 104, 11..18, 4..13, 40)

        detector.analyzeFrame(daylightBg, 1_000L, config, w, h)
        val f1 = detector.analyzeFrame(handWithAe1, 1_250L, config, w, h)
        assertTrue(f1 is MotionDetector.AnalysisResult.Idle)

        val f2 = detector.analyzeFrame(handWithAe2, 1_500L, config, w, h)
        assertTrue(f2 is MotionDetector.AnalysisResult.Triggered)
    }

    @Test
    fun largeCloseHandCoveringHalfScreenWithExposureDropStillTriggers() {
        val detector = MotionDetector(minFrameIntervalMs = 200L, requiredConsecutiveFrames = 2)
        val config = MotionDetector.Config(sensitivityAreaPercent = 5f, pixelLumaDeltaThreshold = 20, cooldownSeconds = 20)
        val w = 30
        val h = 20
        val daylightBg = solidFrame(w * h, 120)
        // Large close hand covers ~50% of screen (-32 luma -> 88) while AE drops background -12 luma (-> 108)
        // Previously this tripped GlobalExposureSuppressed even though the hand is clearly moving across the lens!
        val largeHand1 = frameWith2DBox(w, h, 108, 0..14, 0..19, 88)
        val largeHand2 = frameWith2DBox(w, h, 108, 3..17, 0..19, 88)

        detector.analyzeFrame(daylightBg, 1_000L, config, w, h)
        val f1 = detector.analyzeFrame(largeHand1, 1_250L, config, w, h)
        assertTrue(f1 is MotionDetector.AnalysisResult.Idle)

        val f2 = detector.analyzeFrame(largeHand2, 1_500L, config, w, h)
        assertTrue(f2 is MotionDetector.AnalysisResult.Triggered)
    }

    @Test
    fun perQuadrantHistogramDetectsFragmentedMotionWithinSingleQuadrant() {
        val detector = MotionDetector(minFrameIntervalMs = 100L, requiredConsecutiveFrames = 1)
        val config = MotionDetector.Config(sensitivityAreaPercent = 0.4f, pixelLumaDeltaThreshold = 9, cooldownSeconds = 20)
        val w = 30
        val h = 20 // 600 px total, 150 px in Top-Left
        val bg = solidFrame(w * h, 100)

        // Scattered 1px dots (2x5 checkerboard = 10 non-contiguous pixels = 1.67% of frame, ~6.7% of Top-Left)
        // Individual isolated pixels get erased by 3x3 despeckling, yet Top-Left quadrant histogram catches them!
        val fragmented = bg.copyOf()
        for (y in 2..8 step 2) {
            for (x in 2..10 step 2) {
                fragmented[y * w + x] = 160.toByte()
            }
        }

        detector.analyzeFrame(bg, 1_000L, config, w, h)
        val res = detector.analyzeFrame(fragmented, 1_200L, config, w, h)
        assertTrue(res is MotionDetector.AnalysisResult.Triggered)
    }
}
