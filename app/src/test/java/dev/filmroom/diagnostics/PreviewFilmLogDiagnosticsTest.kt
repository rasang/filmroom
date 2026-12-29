package dev.filmroom.diagnostics

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29])
class PreviewFilmLogDiagnosticsTest {
    @Test fun bitmapTimingsSurviveQuickAndRefinedResultsWithoutInventingColdBuilds() {
        for (quick in listOf(true, false)) {
            val io=JSONObject().put("previewRgbaUs",7521).put("previewBitmapAccessUs",14)
            if(quick)io.put("previewCopyUs",175).put("previewLutBuildUs",820)
            else io.put("previewLinearizeUs",2110)
            val result=JSONObject().put("previewIo",io).put("gpu",JSONObject().put("backend","wgpu"))
            val parsed=GpuRuntimeInfo.fromNativeResult(result)
            val info=if(quick)GpuRuntimeInfo.withPreviewCache(result.put("previewCache",JSONObject()),parsed) else parsed
            val fields=info.fields()
            assertEquals("7521",fields["previewRgbaUs"].toString())
            assertEquals(quick,fields.containsKey("previewLutBuildUs"))
            assertEquals(quick,fields.containsKey("previewCopyUs"))
            assertEquals(!quick,fields.containsKey("previewLinearizeUs"))
            assertEquals(info,SafeInfo.parse(fields))
        }
        val invalid=JSONObject("""{"previewIo":{"previewRgbaUs":"123","previewLutBuildUs":-1,"previewCopyUs":1.5,"arbitrary":42}}""")
        assertNull(GpuRuntimeInfo.fromNativeResult(invalid).previewIo)
        assertNull(SafeInfo.parse(mapOf("previewBitmapAccessUs" to "604800000001")).previewIo)
    }
    @Test fun prefixReuseRetainsActualSuffixGpuEvidenceAndRoundTrips() {
        val cache=JSONObject("""{"previewCache":{"hit":false,"filmLogHit":true,"filmLogRetained":true,"retainedBytes":102400,"filmLogPrefixMs":0.0,"filmLogSuffixMs":12.5}}""")
        val actual=GpuRuntimeInfo.withPreviewCache(cache,SafeInfo(gpuActive=true))
        assertEquals(true,actual.gpuActive)
        assertEquals(false,actual.previewScienceCacheHit)
        assertEquals(true,actual.previewFilmLogCacheHit)
        assertEquals(true,actual.previewFilmLogRetained)
        assertEquals(0L,actual.previewFilmLogPrefixMs)
        assertEquals(12L,actual.previewFilmLogSuffixMs)
        assertEquals(actual,SafeInfo.parse(actual.fields()))
    }
    @Test fun cacheTelemetryCannotInventGpuActivityOrCoerceMalformedFields() {
        val cache=JSONObject("""{"previewCache":{"filmLogHit":"true","filmLogRetained":1,"filmLogPrefixMs":-1,"filmLogSuffixMs":"12"}}""")
        val actual=GpuRuntimeInfo.withPreviewCache(cache,SafeInfo())
        assertNull(actual.gpuActive)
        assertNull(actual.previewFilmLogCacheHit)
        assertNull(actual.previewFilmLogRetained)
        assertNull(actual.previewFilmLogPrefixMs)
        assertNull(actual.previewFilmLogSuffixMs)
    }
    @Test fun correctedDensityEvidenceRoundTripsWithoutInventingGpuActivity() {
        for(hit in listOf(false,true))for(retained in listOf(false,true)) {
            val result=JSONObject().put("previewCache",JSONObject()
                .put("correctedDensityHit",hit).put("correctedDensityRetained",retained))
            val actual=GpuRuntimeInfo.withPreviewCache(result,SafeInfo())
            assertEquals(hit,actual.previewCorrectedDensityCacheHit)
            assertEquals(retained,actual.previewCorrectedDensityRetained)
            assertNull(actual.gpuActive)
            assertEquals(actual,SafeInfo.parse(actual.fields()))
        }
    }
    @Test fun absentOrMalformedDensityEvidenceStaysUnknown() {
        for(cache in listOf(JSONObject(),JSONObject().put("correctedDensityHit","true").put("correctedDensityRetained",1))) {
            val actual=GpuRuntimeInfo.withPreviewCache(JSONObject().put("previewCache",cache),SafeInfo())
            assertNull(actual.previewCorrectedDensityCacheHit)
            assertNull(actual.previewCorrectedDensityRetained)
            assertFalse(actual.fields().containsKey("previewCorrectedDensityCacheHit"))
            assertFalse(actual.fields().containsKey("previewCorrectedDensityRetained"))
        }
        val malformed=SafeInfo.parse(mapOf("previewCorrectedDensityCacheHit" to "1", "previewCorrectedDensityRetained" to "TRUE"))
        assertNull(malformed.previewCorrectedDensityCacheHit)
        assertNull(malformed.previewCorrectedDensityRetained)
    }

}
