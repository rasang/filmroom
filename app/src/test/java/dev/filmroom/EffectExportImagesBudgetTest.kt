package dev.filmroom.effects

import dev.filmroom.diagnostics.EffectExportStep
import dev.filmroom.livephoto.CoverDecodeException
import dev.filmroom.livephoto.core.SdkLimits
import org.junit.Assert.*
import org.junit.Test

class EffectExportImagesBudgetTest {
    @Test fun largeTakeStartsAtTheCodecLimitForItsAspect() {
        val landscape = EffectExportSize(10202, 6914)
        val portrait = EffectExportSize(6914, 10202)
        val maxEdge = EffectExportResolution.codecLongEdge(landscape, 8192, 4320)
        assertEquals(6374, maxEdge)
        assertEquals(maxEdge, EffectExportResolution.codecLongEdge(portrait, 4320, 8192))
        val candidates = EffectExportResolution.inputCandidates(landscape, maxEdge).toList()
        assertEquals(maxEdge, candidates.first().longEdge)
        assertEquals(240, candidates.last().longEdge)
        assertTrue(candidates.zipWithNext().all { (a, b) -> a.longEdge > b.longEdge })
    }

    @Test fun liveCanvasUsesItsPixelBudgetForWideAndStandardPhotos() {
        val wide = EffectExportSize(10712, 3754)
        val regular = EffectExportSize(10202, 6914)
        val wideCandidate = EffectExportResolution.inputCandidates(wide, maxPixels=SdkLimits.MAX_JPEG_PIXELS).first()
        val regularCandidate = EffectExportResolution.inputCandidates(regular, maxPixels=SdkLimits.MAX_JPEG_PIXELS).first()
        assertEquals(wide.longEdge, wideCandidate.longEdge)
        assertTrue(regularCandidate.longEdge in 8193 until regular.longEdge)
        assertTrue(regularCandidate.pixelCount <= SdkLimits.MAX_JPEG_PIXELS)
        val fallback = requireNotNull(EffectExportResolution.nextSmallerSize(regularCandidate))
        assertTrue(fallback.longEdge in 6145 until regularCandidate.longEdge)
    }

    @Test fun selectedQualityIsAnUpperBound() {
        val requested = EffectExportSize(1300, 1920)
        assertEquals(requested, EffectExportResolution.inputCandidates(requested).first())
    }

    @Test fun wideAndStandardPhotosKeepDetailAt4k() {
        fun estimate(requested: EffectExportSize, original: EffectExportSize, result: EffectExportSize): Long {
            val canvas = EffectExportResolution.fit(requested.width.toDouble() / requested.height, 4096)
            val scale = EffectExportResolution.imageScale(EffectKind.OPTICAL_LEAK, canvas, result, result)
            val edge = EffectExportImages.decodeEdge(result.longEdge, scale, 4096, false)
            assertTrue(edge > 3000)
            return EffectExportMemory.peakBytes(canvas, result.limitedTo(edge), original, null, live=true)
        }
        val wide = estimate(EffectExportSize(10712, 3754), EffectExportSize(2560, 947), EffectExportSize(8154, 2859))
        val standard = estimate(EffectExportSize(10202, 6914), EffectExportSize(2560, 1920), EffectExportSize(8778, 5949))
        assertTrue(wide < standard)
        assertTrue(standard < 384L * 1024 * 1024)
    }

    @Test fun aSmallerProcessedPhotoRetainsAllPixelsEvenWithALargeOriginal() {
        val edited = EffectExportSize(1600, 1066)
        val original = EffectExportSize(8800, 5860)
        val canvas = EffectExportSize(4096, 2730)
        assertEquals(1.0, EffectExportResolution.imageScale(EffectKind.OPTICAL_LEAK, canvas, edited, edited), 0.0)
        assertTrue(EffectExportResolution.imageScale(EffectKind.OPTICAL_LEAK, canvas, edited, original) < 1.0)
    }

    @Test fun liveReservesCoverExtractionHeadroom() {
        val canvas = EffectExportSize(4096, 4096)
        val photo = EffectExportSize(2048, 2048)
        val live = EffectExportMemory.peakBytes(canvas, photo, null, null, live=true)
        val video = EffectExportMemory.peakBytes(canvas, photo, null, null, live=false)
        assertTrue(live > video)
    }

    @Test fun smallerFallbackNeedsLessWorkingMemory() {
        val high = EffectExportSize(4096, 3072)
        val low = EffectExportSize(1920, 1440)
        assertTrue(EffectExportMemory.peakBytes(low, low, low, null, live=true) <
            EffectExportMemory.peakBytes(high, high, high, null, live=true))
    }

    @Test fun retryCanvasMovesDownToTheFinalSupportedTier() {
        val high = EffectExportSize(4096, 2776)
        val fallback = generateSequence(high, EffectExportResolution::nextSmallerSize).toList()
        assertEquals(3840, fallback[1].longEdge)
        assertEquals(240, fallback.last().longEdge)
        assertTrue(fallback.zipWithNext().all { (previous, next) -> next.longEdge < previous.longEdge })
        assertEquals(fallback[1], EffectExportResolution.inputCandidates(high, fallback[1].longEdge).first())
    }

    @Test fun resourceFailureRetriesOnlyBeforePublication() {
        assertTrue(EffectLivePhotoExporter.canRetryCover(CoverDecodeException("test"), EffectExportStep.COVER))
        assertTrue(EffectLivePhotoExporter.canRetryCover(OutOfMemoryError(), EffectExportStep.LIVE_PACKAGE))
        assertFalse(EffectLivePhotoExporter.canRetryCover(OutOfMemoryError(), EffectExportStep.LIVE_PUBLISH))
    }
}
