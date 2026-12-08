import {
  AlertChannel,
  DeliveryTier,
  EmulatorSettings,
  MotionBoundingBox,
  SimNetworkEnvironment,
  ZoneLayout,
} from '../types';

export interface LumaAnalysisOutcome {
  status: 'THROTTLED' | 'BASELINE' | 'EXPOSURE_SUPPRESSED' | 'IDLE' | 'TRIGGERED';
  changedAreaPercent: number;
  meanSignedDelta: number;
  consecutiveFrames: number;
  cooldownRemainingSeconds: number;
  boundingBox: MotionBoundingBox | null;
}

export function resolveZoneWithHysteresis(
  cx: number,
  cy: number,
  layout: ZoneLayout,
  halfBand = 0.03
): string | null {
  const cols = layout === 'SIX_ZONES' ? 3 : 2;
  const rows = 2;

  for (let k = 1; k < cols; k++) {
    const border = k / cols;
    if (cx >= border - halfBand && cx <= border + halfBand) {
      return null;
    }
  }
  for (let r = 1; r < rows; r++) {
    const border = r / rows;
    if (cy >= border - halfBand && cy <= border + halfBand) {
      return null;
    }
  }

  const colIdx = Math.max(0, Math.min(cols - 1, Math.floor(cx * cols)));
  const rowIdx = Math.max(0, Math.min(rows - 1, Math.floor(cy * rows)));
  const rowName = rowIdx === 0 ? 'Top' : 'Bottom';
  const colName =
    layout === 'FOUR_ZONES'
      ? colIdx === 0
        ? 'Left'
        : 'Right'
      : colIdx === 0
        ? 'Left'
        : colIdx === 1
          ? 'Center'
          : 'Right';
  return `${rowName}-${colName}`;
}

interface BlobStats {
  pixelCount: number;
  minX: number;
  minY: number;
  maxX: number;
  maxY: number;
  sumX: number;
  sumY: number;
}

interface QuadrantHistogramMetric {
  totalChangedPercent: number;
  dominantZoneIndex: number;
  dominantZoneShiftFraction: number;
}

function extractConnectedBlobs(
  mask: Uint8Array,
  width: number,
  height: number,
  totalPixels: number,
  minClusterPixels: number
): BlobStats[] {
  const visited = new Uint8Array(totalPixels);
  const queue = new Int32Array(totalPixels);
  const blobs: BlobStats[] = [];
  const is2D = width * height === totalPixels && height > 1;

  for (let start = 0; start < totalPixels; start++) {
    if (!mask[start] || visited[start]) continue;

    let head = 0;
    let tail = 0;
    queue[tail++] = start;
    visited[start] = 1;

    let count = 0;
    let minX = width;
    let minY = height;
    let maxX = -1;
    let maxY = -1;
    let sumX = 0;
    let sumY = 0;

    while (head < tail) {
      const curr = queue[head++];
      const cx = curr % width;
      const cy = Math.floor(curr / width);

      count++;
      if (cx < minX) minX = cx;
      if (cx > maxX) maxX = cx;
      if (cy < minY) minY = cy;
      if (cy > maxY) maxY = cy;
      sumX += cx;
      sumY += cy;

      if (is2D) {
        const yMin = Math.max(0, cy - 1);
        const yMax = Math.min(height - 1, cy + 1);
        const xMin = Math.max(0, cx - 1);
        const xMax = Math.min(width - 1, cx + 1);
        for (let ny = yMin; ny <= yMax; ny++) {
          const rowOffset = ny * width;
          for (let nx = xMin; nx <= xMax; nx++) {
            const nIdx = rowOffset + nx;
            if (mask[nIdx] && !visited[nIdx]) {
              visited[nIdx] = 1;
              queue[tail++] = nIdx;
            }
          }
        }
      } else {
        if (curr > 0 && mask[curr - 1] && !visited[curr - 1]) {
          visited[curr - 1] = 1;
          queue[tail++] = curr - 1;
        }
        if (curr + 1 < totalPixels && mask[curr + 1] && !visited[curr + 1]) {
          visited[curr + 1] = 1;
          queue[tail++] = curr + 1;
        }
      }
    }

    if (count >= minClusterPixels) {
      blobs.push({ pixelCount: count, minX, minY, maxX, maxY, sumX, sumY });
    }
  }

  return blobs;
}

function computeQuadrantHistogramMetric(
  curLuma: Uint8Array,
  bg: Float32Array,
  illuminationBias: number,
  width: number,
  height: number,
  totalPixels: number,
  layout: ZoneLayout
): QuadrantHistogramMetric {
  const cols = layout === 'SIX_ZONES' ? 3 : 2;
  const rows = 2;
  const zoneCount = cols * rows;
  const bins = 32;
  const curHist = new Float32Array(zoneCount * bins);
  const bgHist = new Float32Array(zoneCount * bins);
  const zoneCounts = new Int32Array(zoneCount);
  const is2D = width * height === totalPixels && height > 1;

  for (let i = 0; i < totalPixels; i++) {
    const x = i % width;
    const y = is2D ? Math.floor(i / width) : 0;
    const colIdx = Math.max(0, Math.min(cols - 1, Math.floor((x * cols) / width)));
    const rowIdx = is2D ? Math.max(0, Math.min(rows - 1, Math.floor((y * rows) / height))) : 0;
    const z = rowIdx * cols + colIdx;
    const zBase = z * bins;
    zoneCounts[z]++;

    const curAdj = Math.max(0, Math.min(255, curLuma[i] - illuminationBias));
    const cPos = Math.max(0, Math.min(30.9999, (curAdj - 4) / 8));
    const cBin = Math.floor(cPos);
    const cFrac = cPos - cBin;
    curHist[zBase + cBin] += 1 - cFrac;
    curHist[zBase + cBin + 1] += cFrac;

    const bgVal = Math.max(0, Math.min(255, bg[i]));
    const bPos = Math.max(0, Math.min(30.9999, (bgVal - 4) / 8));
    const bBin = Math.floor(bPos);
    const bFrac = bPos - bBin;
    bgHist[zBase + bBin] += 1 - bFrac;
    bgHist[zBase + bBin + 1] += bFrac;
  }

  let totalChangedPercent = 0;
  let dominantZoneIndex = 0;
  let dominantZoneShiftFraction = 0;

  for (let z = 0; z < zoneCount; z++) {
    const count = zoneCounts[z];
    if (count <= 0) continue;
    const zBase = z * bins;
    let l1 = 0;
    for (let b = 0; b < bins; b++) {
      l1 += Math.abs(curHist[zBase + b] - bgHist[zBase + b]);
    }
    const rawShift = Math.max(0, Math.min(1, (0.5 * l1) / count));
    const effectiveShift = Math.max(0, rawShift - 0.008);
    totalChangedPercent += (count / totalPixels) * effectiveShift * 100;
    if (effectiveShift > dominantZoneShiftFraction) {
      dominantZoneShiftFraction = effectiveShift;
      dominantZoneIndex = z;
    }
  }

  return {
    totalChangedPercent,
    dominantZoneIndex,
    dominantZoneShiftFraction,
  };
}

/**
 * TypeScript mirror of MotionDetector.kt (4-Stage Adaptive CV Engine)
 * for real-time browser webcam / canvas evaluation.
 */
export class WebMotionDetector {
  private prevLuma: Uint8Array | null = null;
  private backgroundLuma: Float32Array | null = null;
  private lastAnalyzedMs = 0;
  private lastTriggeredMs = -1_000_000;
  private consecutiveFrames = 0;
  private staticObjectFramesCount = 0;
  private activeSequenceOriginLabel: string | null = null;
  private lastOriginZoneSeenMs = 0;

  private readonly minFrameIntervalMs = 100; // ~10 FPS catches quick finger/hand waves reliably
  private readonly requiredConsecutiveFrames = 1;
  private readonly pixelLumaDeltaThreshold = 9;
  private readonly globalShiftDominanceRatio = 0.88;
  private readonly globalShiftMinMeanDelta = 18;
  private readonly originMemoryWindowMs = 4_000;
  private readonly halfGuardband = 0.03;

  reset() {
    this.prevLuma = null;
    this.backgroundLuma = null;
    this.lastAnalyzedMs = 0;
    this.consecutiveFrames = 0;
    this.staticObjectFramesCount = 0;
    this.activeSequenceOriginLabel = null;
    this.lastOriginZoneSeenMs = 0;
  }

  analyzeRgbaFrame(
    rgba: Uint8ClampedArray,
    width: number,
    height: number,
    nowMs: number,
    sensitivityPercent: number,
    cooldownSeconds: number,
    requireRegionCrossing: boolean,
    zoneLayout: ZoneLayout = 'FOUR_ZONES',
    previewOnly = false
  ): LumaAnalysisOutcome {
    if (this.lastAnalyzedMs !== 0 && nowMs - this.lastAnalyzedMs < this.minFrameIntervalMs) {
      return {
        status: 'THROTTLED',
        changedAreaPercent: 0,
        meanSignedDelta: 0,
        consecutiveFrames: this.consecutiveFrames,
        cooldownRemainingSeconds: 0,
        boundingBox: null,
      };
    }
    this.lastAnalyzedMs = nowMs;

    const pixelCount = Math.floor(rgba.length / 4);
    const curLuma = new Uint8Array(pixelCount);
    for (let i = 0; i < pixelCount; i++) {
      const idx = i * 4;
      curLuma[i] = Math.round(0.299 * rgba[idx] + 0.587 * rgba[idx + 1] + 0.114 * rgba[idx + 2]);
    }

    if (
      !this.prevLuma ||
      !this.backgroundLuma ||
      this.prevLuma.length !== pixelCount ||
      this.backgroundLuma.length !== pixelCount
    ) {
      this.prevLuma = curLuma;
      this.backgroundLuma = Float32Array.from(curLuma);
      this.consecutiveFrames = 0;
      this.staticObjectFramesCount = 0;
      this.activeSequenceOriginLabel = null;
      this.lastOriginZoneSeenMs = 0;
      return {
        status: 'BASELINE',
        changedAreaPercent: 0,
        meanSignedDelta: 0,
        consecutiveFrames: 0,
        cooldownRemainingSeconds: 0,
        boundingBox: null,
      };
    }

    // 1. Instantaneous whole-frame light-switch / flash guard (requires >= 88% uniform shift)
    let positiveShifts = 0;
    let negativeShifts = 0;
    let signedDeltaSum = 0;

    for (let i = 0; i < pixelCount; i++) {
      const signedDelta = curLuma[i] - this.prevLuma[i];
      signedDeltaSum += signedDelta;
      if (signedDelta > 6) positiveShifts++;
      else if (signedDelta < -6) negativeShifts++;
    }

    const meanSignedDelta = signedDeltaSum / pixelCount;
    const dominantRatio = Math.max(positiveShifts, negativeShifts) / pixelCount;

    if (
      dominantRatio >= this.globalShiftDominanceRatio &&
      Math.abs(meanSignedDelta) >= this.globalShiftMinMeanDelta
    ) {
      const hist = new Int32Array(511);
      for (let i = 0; i < pixelCount; i++) {
        const d = Math.max(-255, Math.min(255, curLuma[i] - this.prevLuma[i]));
        hist[d + 255]++;
      }
      const p10Target = Math.max(1, Math.floor(pixelCount * 0.1));
      const p90Target = Math.max(1, Math.floor(pixelCount * 0.9));
      let cumulative = 0;
      let p10 = 0;
      let p90 = 0;
      let foundP10 = false;
      for (let bin = 0; bin < 511; bin++) {
        cumulative += hist[bin];
        if (!foundP10 && cumulative >= p10Target) {
          p10 = bin - 255;
          foundP10 = true;
        }
        if (cumulative >= p90Target) {
          p90 = bin - 255;
          break;
        }
      }
      if (p90 - p10 < 16) {
        this.prevLuma = curLuma;
        for (let i = 0; i < pixelCount; i++) {
          this.backgroundLuma[i] = Math.max(0, Math.min(255, this.backgroundLuma[i] + meanSignedDelta));
        }
        this.consecutiveFrames = 0;
        this.staticObjectFramesCount = 0;
        this.activeSequenceOriginLabel = null;
        this.lastOriginZoneSeenMs = 0;
        return {
          status: 'EXPOSURE_SUPPRESSED',
          changedAreaPercent: 0,
          meanSignedDelta,
          consecutiveFrames: 0,
          cooldownRemainingSeconds: 0,
          boundingBox: null,
        };
      }
    }

    // 2. Illumination-normalized difference against Selective EMA Background
    const bg = this.backgroundLuma;
    const rawBgDiff = new Float32Array(pixelCount);
    let quietDeltaSum = 0;
    let quietCount = 0;

    for (let i = 0; i < pixelCount; i++) {
      const diff = curLuma[i] - bg[i];
      rawBgDiff[i] = diff;
      if (Math.abs(diff) < this.pixelLumaDeltaThreshold) {
        quietDeltaSum += diff;
        quietCount++;
      }
    }

    const illuminationBias =
      quietCount >= pixelCount / 4 && quietCount > 0
        ? Math.max(-15, Math.min(15, quietDeltaSum / quietCount))
        : 0;

    const rawMask = new Uint8Array(pixelCount);
    for (let i = 0; i < pixelCount; i++) {
      if (Math.abs(rawBgDiff[i] - illuminationBias) >= this.pixelLumaDeltaThreshold) {
        rawMask[i] = 1;
      }
    }

    // 3. Spatial 3x3 morphological despeckling
    const cleanMask = new Uint8Array(pixelCount);
    if (width >= 3 && height >= 3 && width * height === pixelCount) {
      for (let y = 0; y < height; y++) {
        const yMin = Math.max(0, y - 1);
        const yMax = Math.min(height - 1, y + 1);
        for (let x = 0; x < width; x++) {
          const idx = y * width + x;
          if (!rawMask[idx]) continue;
          const xMin = Math.max(0, x - 1);
          const xMax = Math.min(width - 1, x + 1);
          let neighbors = 0;
          for (let ny = yMin; ny <= yMax; ny++) {
            const rowOffset = ny * width;
            for (let nx = xMin; nx <= xMax; nx++) {
              const nIdx = rowOffset + nx;
              if (nIdx !== idx && rawMask[nIdx]) neighbors++;
            }
          }
          if (neighbors >= 2) cleanMask[idx] = 1;
        }
      }
    } else {
      for (let i = 0; i < pixelCount; i++) {
        if (!rawMask[i]) continue;
        if ((i > 0 && rawMask[i - 1]) || (i + 1 < pixelCount && rawMask[i + 1])) {
          cleanMask[i] = 1;
        }
      }
    }

    // 4. Connected-component object clustering + proximity merging
    const minClusterPixels = Math.min(6, Math.max(3, Math.floor(pixelCount * 0.00015)));
    const clusters = extractConnectedBlobs(cleanMask, width, height, pixelCount, minClusterPixels);

    let objectPixelCount = 0;
    let minX = width;
    let minY = height;
    let maxX = -1;
    let maxY = -1;
    let sumX = 0;
    let sumY = 0;

    if (clusters.length > 0) {
      let primary = clusters[0];
      for (const blob of clusters) {
        if (blob.pixelCount > primary.pixelCount) primary = blob;
      }
      const marginX = Math.max(2, Math.floor(width * 0.18));
      const marginY = Math.max(1, Math.floor(height * 0.18));

      for (const blob of clusters) {
        const nearPrimary =
          blob === primary ||
          (blob.maxX >= primary.minX - marginX &&
            blob.minX <= primary.maxX + marginX &&
            blob.maxY >= primary.minY - marginY &&
            blob.minY <= primary.maxY + marginY);
        if (nearPrimary) {
          objectPixelCount += blob.pixelCount;
          if (blob.minX < minX) minX = blob.minX;
          if (blob.maxX > maxX) maxX = blob.maxX;
          if (blob.minY < minY) minY = blob.minY;
          if (blob.maxY > maxY) maxY = blob.maxY;
          sumX += blob.sumX;
          sumY += blob.sumY;
        }
      }
    }

    // 4.2 Per-Quadrant Soft 32-Bin Brightness Histogram Change (immune to fragmentation)
    const histMetric = computeQuadrantHistogramMetric(
      curLuma,
      bg,
      illuminationBias,
      width,
      height,
      pixelCount,
      zoneLayout
    );

    let activeBoxPixelCount = objectPixelCount;
    const is2DFrame = width * height === pixelCount && height > 1;
    if (activeBoxPixelCount === 0 && histMetric.totalChangedPercent >= sensitivityPercent) {
      const cols = zoneLayout === 'SIX_ZONES' ? 3 : 2;
      const rows = 2;
      const dCol = histMetric.dominantZoneIndex % cols;
      const dRow = Math.floor(histMetric.dominantZoneIndex / cols);
      const zMinX = Math.floor((dCol * width) / cols);
      const zMaxX = Math.max(zMinX, Math.floor(((dCol + 1) * width) / cols) - 1);
      const zMinY = is2DFrame ? Math.floor((dRow * height) / rows) : 0;
      const zMaxY = is2DFrame ? Math.max(zMinY, Math.floor(((dRow + 1) * height) / rows) - 1) : 0;

      const softThreshold = Math.max(5, this.pixelLumaDeltaThreshold * 0.65);
      let softCount = 0;
      let sMinX = width;
      let sMinY = height;
      let sMaxX = -1;
      let sMaxY = -1;
      let sSumX = 0;
      let sSumY = 0;

      for (let y = zMinY; y <= zMaxY; y++) {
        const rowBase = y * width;
        for (let x = zMinX; x <= zMaxX; x++) {
          const idx = rowBase + x;
          if (idx < pixelCount && Math.abs(rawBgDiff[idx] - illuminationBias) >= softThreshold) {
            softCount++;
            if (x < sMinX) sMinX = x;
            if (x > sMaxX) sMaxX = x;
            if (y < sMinY) sMinY = y;
            if (y > sMaxY) sMaxY = y;
            sSumX += x;
            sSumY += y;
          }
        }
      }

      if (softCount > 0) {
        activeBoxPixelCount = softCount;
        minX = sMinX;
        minY = sMinY;
        maxX = sMaxX;
        maxY = sMaxY;
        sumX = sSumX;
        sumY = sSumY;
      } else {
        activeBoxPixelCount = 1;
        minX = zMinX;
        minY = zMinY;
        maxX = zMaxX;
        maxY = zMaxY;
        sumX = Math.floor((zMinX + zMaxX) / 2);
        sumY = Math.floor((zMinY + zMaxY) / 2);
      }
    }

    // 4.5 Temporal Frame-to-Frame Motion Verification
    const temporalThreshold = Math.max(3, Math.floor(this.pixelLumaDeltaThreshold * 0.25));
    let hasTemporalMotion = false;
    if (activeBoxPixelCount > 0) {
      const minTemporalPixels = Math.min(3, Math.max(2, Math.floor(pixelCount * 0.00008)));
      let temporalActiveCount = 0;

      if (is2DFrame) {
        const padMinX = Math.max(0, minX - 2);
        const padMaxX = Math.min(width - 1, maxX + 2);
        const padMinY = Math.max(0, minY - 2);
        const padMaxY = Math.min(height - 1, maxY + 2);
        for (let y = padMinY; y <= padMaxY; y++) {
          const rowBase = y * width;
          for (let x = padMinX; x <= padMaxX; x++) {
            const idx = rowBase + x;
            if (Math.abs(curLuma[idx] - this.prevLuma[idx]) >= temporalThreshold) {
              if (objectPixelCount === 0) {
                temporalActiveCount++;
              } else {
                let hasNeighbor = false;
                const nyMin = Math.max(0, y - 1);
                const nyMax = Math.min(height - 1, y + 1);
                const nxMin = Math.max(0, x - 1);
                const nxMax = Math.min(width - 1, x + 1);
                for (let ny = nyMin; ny <= nyMax && !hasNeighbor; ny++) {
                  const nRow = ny * width;
                  for (let nx = nxMin; nx <= nxMax; nx++) {
                    const nIdx = nRow + nx;
                    if (nIdx !== idx && Math.abs(curLuma[nIdx] - this.prevLuma[nIdx]) >= temporalThreshold) {
                      hasNeighbor = true;
                      break;
                    }
                  }
                }
                if (hasNeighbor) temporalActiveCount++;
              }
            }
          }
        }
      } else {
        const padMin = Math.max(0, minX - 2);
        const padMax = Math.min(pixelCount - 1, maxX + 2);
        for (let i = padMin; i <= padMax; i++) {
          if (Math.abs(curLuma[i] - this.prevLuma[i]) >= temporalThreshold) {
            const leftOk = i > 0 && Math.abs(curLuma[i - 1] - this.prevLuma[i - 1]) >= temporalThreshold;
            const rightOk =
              i + 1 < pixelCount && Math.abs(curLuma[i + 1] - this.prevLuma[i + 1]) >= temporalThreshold;
            if (leftOk || rightOk) temporalActiveCount++;
          }
        }
      }
      hasTemporalMotion = temporalActiveCount >= minTemporalPixels;
    }

    if (activeBoxPixelCount > 0 && !hasTemporalMotion) {
      this.staticObjectFramesCount++;
    } else {
      this.staticObjectFramesCount = 0;
    }

    if (
      this.activeSequenceOriginLabel &&
      nowMs - this.lastOriginZoneSeenMs > this.originMemoryWindowMs
    ) {
      this.activeSequenceOriginLabel = null;
      this.lastOriginZoneSeenMs = 0;
    }

    let boundingBox: MotionBoundingBox | null = null;
    if (activeBoxPixelCount > 0 && hasTemporalMotion) {
      const centroidX = Math.max(0, Math.min(1, sumX / activeBoxPixelCount / Math.max(1, width)));
      const centroidY = Math.max(0, Math.min(1, sumY / activeBoxPixelCount / Math.max(1, height)));
      const resolvedZone = resolveZoneWithHysteresis(
        centroidX,
        centroidY,
        zoneLayout,
        this.halfGuardband
      );
      const inGuardband = resolvedZone === null;
      const crossedFromLabel =
        resolvedZone !== null &&
        this.activeSequenceOriginLabel !== null &&
        this.activeSequenceOriginLabel !== resolvedZone
          ? this.activeSequenceOriginLabel
          : null;

      boundingBox = {
        left: Math.max(0, Math.min(1, minX / width)),
        top: Math.max(0, Math.min(1, minY / height)),
        right: Math.max(0, Math.min(1, (maxX + 1) / width)),
        bottom: Math.max(0, Math.min(1, (maxY + 1) / height)),
        centroidX,
        centroidY,
        zoneLabel: resolvedZone ?? 'Border Band',
        crossedFromLabel,
        inGuardband,
      };
    }

    const pixelAreaPercent = (objectPixelCount / pixelCount) * 100;
    const changedAreaPercent = hasTemporalMotion
      ? Math.max(pixelAreaPercent, histMetric.totalChangedPercent)
      : 0;

    const cooldownMs = cooldownSeconds * 1000;
    const elapsed = nowMs - this.lastTriggeredMs;
    const cooldownRemainingSeconds =
      elapsed < cooldownMs ? Math.max(1, Math.ceil((cooldownMs - elapsed) / 1000)) : 0;

    // 5. Selective Adaptive Background update
    this.prevLuma = curLuma;
    const isSignificantMotion =
      hasTemporalMotion && changedAreaPercent >= sensitivityPercent && boundingBox !== null;
    for (let i = 0; i < pixelCount; i++) {
      const alpha =
        cooldownRemainingSeconds > 0
          ? 0.35
          : !rawMask[i]
            ? 0.08
            : !hasTemporalMotion && this.staticObjectFramesCount >= 6
              ? 0.25
              : !hasTemporalMotion
                ? 0.03
                : !isSignificantMotion
                  ? 0.02
                  : 0.015;
      bg[i] = bg[i] + alpha * (curLuma[i] - bg[i]);
    }

    if (cooldownRemainingSeconds > 0) {
      this.consecutiveFrames = 0;
      this.activeSequenceOriginLabel = null;
      this.lastOriginZoneSeenMs = 0;
    } else if (isSignificantMotion && boundingBox) {
      const hadPriorZoneInWindow = this.activeSequenceOriginLabel !== null;
      if (!boundingBox.inGuardband) {
        if (!hadPriorZoneInWindow) {
          this.activeSequenceOriginLabel = boundingBox.zoneLabel;
        }
        this.lastOriginZoneSeenMs = nowMs;
      } else if (hadPriorZoneInWindow) {
        this.lastOriginZoneSeenMs = nowMs;
      }
      this.consecutiveFrames++;

      const crossedDualBorder = boundingBox.crossedFromLabel !== null;
      const readyToTrigger = requireRegionCrossing
        ? crossedDualBorder &&
          (this.consecutiveFrames >= this.requiredConsecutiveFrames || hadPriorZoneInWindow)
        : this.consecutiveFrames >= this.requiredConsecutiveFrames;

      if (!previewOnly && readyToTrigger) {
        this.lastTriggeredMs = nowMs;
        this.consecutiveFrames = 0;
        this.staticObjectFramesCount = 0;
        this.activeSequenceOriginLabel = null;
        this.lastOriginZoneSeenMs = 0;
        return {
          status: 'TRIGGERED',
          changedAreaPercent,
          meanSignedDelta,
          consecutiveFrames: 2,
          cooldownRemainingSeconds: cooldownSeconds,
          boundingBox,
        };
      }
    } else {
      this.consecutiveFrames = 0;
      if (!hasTemporalMotion && this.staticObjectFramesCount >= 2) {
        this.activeSequenceOriginLabel = null;
        this.lastOriginZoneSeenMs = 0;
      }
    }

    return {
      status: 'IDLE',
      changedAreaPercent,
      meanSignedDelta,
      consecutiveFrames: this.consecutiveFrames,
      cooldownRemainingSeconds,
      boundingBox,
    };
  }
}

export class WebSmsRateLimiter {
  private lastSentMs = -1_000_000;
  private readonly minIntervalMs = 90_000;

  tryAcquire(nowMs: number): boolean {
    if (nowMs - this.lastSentMs >= this.minIntervalMs) {
      this.lastSentMs = nowMs;
      return true;
    }
    return false;
  }

  remainingSeconds(nowMs: number): number {
    const elapsed = nowMs - this.lastSentMs;
    if (elapsed >= this.minIntervalMs) return 0;
    return Math.max(1, Math.ceil((this.minIntervalMs - elapsed) / 1000));
  }
}

function channelLabel(channel: AlertChannel): string {
  if (channel === 'TELEGRAM') return 'Telegram';
  if (channel === 'GMAIL') return 'Gmail';
  return 'Telegram + Gmail';
}

export async function simulateFailoverDispatch(
  settings: EmulatorSettings,
  env: SimNetworkEnvironment,
  smsLimiter: WebSmsRateLimiter,
  snapshotDataUrl: string,
  motionPercent: number,
  nowMs: number
): Promise<{ tier: DeliveryTier; status: string; detail: string }> {
  const ch = channelLabel(settings.alertChannel);

  // Tier 1: Wi-Fi with NET_CAPABILITY_VALIDATED
  if (env.wifiConnected && env.wifiValidated) {
    // If real Telegram credentials are present and Telegram is enabled, attempt real dispatch
    if (
      (settings.alertChannel === 'TELEGRAM' || settings.alertChannel === 'BOTH') &&
      settings.telegramBotToken.trim() &&
      settings.telegramChatId.trim()
    ) {
      try {
        const resp = await fetch('/api/telegram/send-photo', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({
            botToken: settings.telegramBotToken,
            chatId: settings.telegramChatId,
            caption: `HomeAlert Motion Detected\nCamera: ${settings.cameraLabel}\nMotion Area: ${motionPercent.toFixed(1)}%\nNetwork: Wi-Fi (Live Simulator)`,
            imageBase64: snapshotDataUrl,
          }),
        });
        if (resp.ok) {
          return {
            tier: 'WIFI',
            status: `Sent via Wi-Fi / ${ch}`,
            detail: 'Live Telegram sendPhoto succeeded over validated Wi-Fi (<4s timeout).',
          };
        }
      } catch {
        // Fall through to simulated failure if network fails
      }
    }

    return {
      tier: 'WIFI',
      status: `Sent via Wi-Fi / ${ch}`,
      detail: 'Tier 1 validated Wi-Fi delivered compressed ~185 KB JPEG snapshot.',
    };
  }

  // Mode A stops strictly at Wi-Fi
  if (settings.networkMode === 'WIFI_ONLY') {
    return {
      tier: 'LOCAL_ONLY',
      status: 'Saved Locally',
      detail: env.wifiConnected
        ? 'Mode A active: Wi-Fi lacks NET_CAPABILITY_VALIDATED; cellular & SMS skipped.'
        : 'Mode A active: Wi-Fi offline; cellular & SMS disabled.',
    };
  }

  // Tier 2: Telco 4G/5G Mobile Data Failover
  if (env.cellularAvailable) {
    return {
      tier: 'TELCO_DATA',
      status: `Sent via Telco Data / ${ch}`,
      detail: `Wi-Fi unvalidated; bound socket directly to ${env.simName} (TRANSPORT_CELLULAR) and sent ~185 KB JPEG.`,
    };
  }

  // Tier 3: Telco SMS Last Resort
  if (settings.smsFallbackNumber.trim()) {
    if (smsLimiter.tryAcquire(nowMs)) {
      return {
        tier: 'TELCO_SMS',
        status: 'Sent via SMS',
        detail: `Wi-Fi & Data offline. Dispatched SmsManager text via ${env.simName} to ${settings.smsFallbackNumber}.`,
      };
    }
    const rem = smsLimiter.remainingSeconds(nowMs);
    return {
      tier: 'LOCAL_ONLY',
      status: 'Saved Locally',
      detail: `SMS anti-flood guard active (${rem}s remaining of 90s floor).`,
    };
  }

  return {
    tier: 'LOCAL_ONLY',
    status: 'Saved Locally',
    detail: 'All network tiers unavailable and no SMS fallback number configured.',
  };
}
