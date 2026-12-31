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
        val times=listOf("frontUs","halationUs","filmDensityUs","dirUs","grainUs","printUs","scanUs","outputUs","readbackUs","keyUs",
            "planUs","allocateUs","tilesUs","tileSetupUs","tileUploadUs","tileWaitUs","tileReadbackUs","finishUs","publishUs")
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
    @Test fun wideFrameKeepsOriginalSupportSeparateFromTheRenderedTileAndRecordsActualRetention() {
        val mib=1024L*1024
        val plan=JSONObject().put("abi",5).put("cacheReserveBytes",104*mib)
            .put("sourceHalo",312).put("halo",102).put("filmLogWorkBytes",224*mib)
            .put("filmLogUs",420_000).put("tilesUs",702_000).put("name","private")
        val result=JSONObject().put("gpu",JSONObject().put("backend","wgpu")).put("refinedPlan",plan)
            .put("maxPixels",2048*2048).put("previewCache",JSONObject().put("retainedBytes",80*mib))
        val info=GpuRuntimeInfo.fromNativeResult(result)
        val fields=info.typedFields()
        assertEquals(102L,info.gpuHalo)
        assertEquals(312L,fields["previewRefinedSourceHalo"])
        assertEquals(224*mib,fields["previewRefinedFilmLogWorkBytes"])
        assertEquals(420_000L,fields["previewRefinedFilmLogUs"])
        assertEquals(80*mib,info.previewScienceCacheBytes)
        assertFalse(fields.values.contains("private"))
        assertEquals(info,SafeInfo.parse(info.fields()))
        result.put("maxPixels",3072*3072)
        assertNull(GpuRuntimeInfo.fromNativeResult(result).previewScienceCacheBytes)
        plan.put("filmLogWorkBytes",0).remove("filmLogUs")
        val unsplit=GpuRuntimeInfo.fromNativeResult(result).typedFields()
        assertEquals(0L,unsplit["previewRefinedFilmLogWorkBytes"])
        assertFalse(unsplit.containsKey("previewRefinedFilmLogUs"))
        assertNull(RefinedPreviewDiagnostics.fromNative(JSONObject().put("sourceHalo",65_537)
            .put("filmLogWorkBytes",224*mib+1).put("filmLogUs","4")))
        assertNull(RefinedPreviewDiagnostics.parse(mapOf("previewRefinedSourceHalo" to "-1",
            "previewRefinedFilmLogUs" to "-1","previewRefinedFilmLogWorkBytes" to "100")))
    }
    @Test fun refinedPlanDiagnosticsRejectUntrustedFieldsAndDoNotCoerceNativeNumbers() {
        val plan=JSONObject().put("cacheMode","unknown").put("cacheReserveBytes",105L*1024*1024)
            .put("frontUs","100").put("grainUs",1.5).put("dirUs",-1).put("printUs",Long.MAX_VALUE)
        assertNull(RefinedPreviewDiagnostics.fromNative(plan))
        assertNull(RefinedPreviewDiagnostics.parse(mapOf("previewRefinedCacheMode" to "source",
            "previewRefinedKeyUs" to "-1","previewRefinedCacheReserveBytes" to "109051905")))
    }

    @Test fun sourceAcquisitionReportsOnlyBoundedValuesAndDoesNotInventHits() {
        for (hit in listOf(false,true)) {
            val info=SafeInfo(previewRefined=RefinedPreviewDiagnostics.source(516L,hit))
            val parsed=SafeInfo.parse(info.fields())
            assertEquals(info,parsed)
            assertEquals(516L,parsed.typedFields()["previewSourceAcquireMs"])
            assertEquals(hit,parsed.typedFields()["previewSourcePrefetched"])
        }
        assertNull(RefinedPreviewDiagnostics.parse(mapOf("previewSourceAcquireMs" to "-1",
            "previewSourcePrefetched" to "1","previewRefinedTileUploadUs" to "604800000001")))
        assertNull(RefinedPreviewDiagnostics.fromNative(JSONObject().put("tileSetupUs",1.5)
            .put("tileUploadUs","7").put("tilesUs",-1).put("publishUs",Long.MAX_VALUE)))
        assertFalse(SafeInfo.parse(emptyMap()).typedFields().containsKey("previewSourcePrefetched"))
    }

    @Test fun stagedZoomReportsActualRetentionSeparatelyFromItsLargerReservation() {
        val mib=1024L*1024
        val plan=JSONObject().put("abi",3).put("cacheMode","optics").put("cacheReserveBytes",104*mib).put("prepassUs",0)
        val cache=JSONObject().put("retainedBytes",90*mib)
        val result=JSONObject().put("gpu",JSONObject().put("backend","wgpu")).put("refinedPlan",plan)
            .put("maxPixels",2048*2048).put("previewCache",cache).put("previewIo",JSONObject().put("previewCopyUs",0))
        val info=GpuRuntimeInfo.fromNativeResult(result)
        assertEquals(90*mib,info.previewScienceCacheBytes)
        assertEquals(90*mib,GpuRuntimeInfo.withPreviewCache(result,info).previewScienceCacheBytes)
        assertEquals(90*mib,info.typedFields()["previewScienceCacheBytes"])
        assertEquals(104*mib,info.typedFields()["previewRefinedCacheReserveBytes"])
        assertEquals(0L,info.typedFields()["previewCopyUs"])
        assertEquals(0L,info.typedFields()["previewRefinedPrepassUs"])
        assertEquals(info,SafeInfo.parse(info.fields()))
        assertNull(SafeInfo.parse(info.fields()-"previewRefinedCacheReserveBytes").previewScienceCacheBytes)
        assertNull(SafeInfo.parse(info.fields()+("previewScienceCacheBytes" to (104*mib+1).toString())).previewScienceCacheBytes)
        assertFalse(SafeInfo(previewScienceCacheBytes=90*mib).fields().containsKey("previewScienceCacheBytes"))
        for(bad in listOf(104*mib+1,(90*mib).toString(),90.0*mib,-1)) {
            cache.put("retainedBytes",bad)
            assertNull(GpuRuntimeInfo.fromNativeResult(result).previewScienceCacheBytes)
        }
        cache.put("retainedBytes",90*mib)
        plan.put("cacheReserveBytes",89*mib)
        assertNull(GpuRuntimeInfo.fromNativeResult(result).previewScienceCacheBytes)
        plan.put("cacheReserveBytes",104*mib)
        for(edge in listOf(1536,3072)) {
            result.put("maxPixels",edge*edge)
            assertNull(GpuRuntimeInfo.fromNativeResult(result).previewScienceCacheBytes)
        }
        result.put("maxPixels",2048*2048)
        plan.put("abi",2)
        assertNull(GpuRuntimeInfo.fromNativeResult(result).previewScienceCacheBytes)
        result.remove("refinedPlan")
        assertNull(GpuRuntimeInfo.withPreviewCache(result,SafeInfo()).previewScienceCacheBytes)
        cache.put("retainedBytes",64*mib)
        val quick=GpuRuntimeInfo.withPreviewCache(result,SafeInfo())
        assertEquals(64*mib,quick.previewScienceCacheBytes)
        assertEquals(quick,SafeInfo.parse(quick.fields()))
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
