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
    @Test fun refinedStagesRoundTripAsNumbersWithoutExposingSourceOrInventingGpuWork() {
        val plan=JSONObject().put("cacheMode","brightness").put("cacheReserveBytes",21233664)
            .put("sourceRevision","private").put("coreWidth",1152).put("coreHeight",768).put("expandedHeight",862)
            .put("halo",94).put("estimatedPeakBytes",505245848)
        val times=listOf("frontUs","halationUs","filmDensityUs","dirUs","grainUs","printUs","scanUs","outputUs","readbackUs","keyUs")
        times.forEachIndexed { index,key -> plan.put(key,index*7) }
        val gpu=JSONObject().put("backend","wgpu").put("requested",true).put("active",false).put("gpuBatches",0)
        gpu.put("acceleratedStage","refined-linear-cache").put("reason","refined_linear_cache")
        val info=GpuRuntimeInfo.fromNativeResult(JSONObject().put("gpu",gpu).put("refinedPlan",plan)
            .put("previewCache",JSONObject().put("retainedBytes",21233664)))
        val fields=info.typedFields()
        assertEquals("brightness",fields["previewRefinedCacheMode"])
        assertEquals(21233664L,fields["previewRefinedCacheReserveBytes"])
        times.forEachIndexed { index,key ->
            assertEquals(index*7L,fields["previewRefined"+key.replaceFirstChar(Char::uppercaseChar)])
        }
        assertEquals(false,info.gpuActive)
        assertEquals(GpuStage.REFINED_LINEAR_CACHE,info.gpuStage)
        assertEquals(GpuReason.REFINED_LINEAR_CACHE,info.gpuReason)
        assertEquals(21233664L,info.previewScienceCacheBytes)
        assertEquals(862L,info.gpuTileExpandedHeight)
        assertEquals(94L,info.gpuHalo)
        assertFalse(fields.values.contains("private"))
        assertEquals(info,SafeInfo.parse(info.fields()))
    }
    @Test fun refinedPlanDiagnosticsRejectUntrustedFieldsAndDoNotCoerceNativeNumbers() {
        val plan=JSONObject().put("cacheMode","unknown").put("cacheReserveBytes",28L*1024*1024)
            .put("frontUs","100").put("grainUs",1.5).put("dirUs",-1).put("printUs",Long.MAX_VALUE)
        assertNull(RefinedPreviewDiagnostics.fromNative(plan))
        assertNull(RefinedPreviewDiagnostics.parse(mapOf("previewRefinedCacheMode" to "source",
            "previewRefinedKeyUs" to "-1","previewRefinedCacheReserveBytes" to "28311553")))
    }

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
