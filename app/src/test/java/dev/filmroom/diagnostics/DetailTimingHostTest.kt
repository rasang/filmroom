package dev.filmroom.diagnostics

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29])
class DetailTimingHostTest {
    private fun native(gpu:Boolean,reason:String=if(gpu)"approximate_resident_detail" else "gpu_not_built")=JSONObject()
        .put("quality",if(gpu)"ApproximateSameWorkingGrid" else "ExactSameWorkingGrid")
        .put("identity",JSONObject().put("width",1152).put("height",1536))
        .put("backend",JSONObject().put("actualBackend",if(gpu)"wgpu" else "cpu").put("requestedGpu",true).put("cpuFallback",!gpu).put("reason",reason).put("gpuBatches",if(gpu)12 else 0))
    @Test fun wholeFrameFloorRetirementPersistsItsOwnMemorySample() {
        val records=mutableListOf<DetailTimingSnapshot>()
        val frame=DetailTiming(DetailAttemptKind.WHOLE_FRAME,7,record=records::add)
        val sample=DetailMemorySample(1220,72,512,2718,221,0,false)
        frame.admission(sample)
        frame.finish(DetailTimingTerminal.RETIRED,DetailDiagnosticFailure.MEMORY_BUDGET)
        val fields=records.single().fields().mapValues{it.value.toString()}
        assertEquals(sample,DetailTimingSnapshot.parse(fields)?.memory)
    }
    @Test fun originalBatchesSumOnlyCompletedStagesAndKeepTheLongestWait() {
        val records=mutableListOf<DetailTimingSnapshot>()
        fun patch()=DetailTiming(DetailAttemptKind.REGION,7,record=records::add)
        val viewport=patch().viewport(2,0)
        for(i in 1..2) {
            val stats=JSONObject().put("stageCounts",org.json.JSONArray("[0,0,0,1,1,0,0,1]"))
                .put("stageWaitMs",org.json.JSONArray("[0,0,0,1.25,1.5,0,0,1]"))
                .put("boxHitPixels",100).put("boxCacheBytes",i*4096).put("filmLogCacheBytes",512)
                .put("boxEvictions",1).put("filmLogEvictions",2).put("continuationHitPixels",10)
                .put("longestWaitMs",2.5-i).put("cameraFieldHits",1)
            val tile=patch()
            tile.collectAsPatch()
            tile.validatedBackend(native(true).put("detailPerformance",stats))
            viewport.includePatch(tile)
        }
        viewport.drawn()
        val summary=records.single()
        val totals=summary.nativeMetrics
        assertEquals(200.0,totals[DetailNativeMetric.BOX_HIT_PIXELS]!!,0.0)
        assertEquals(20.0,totals[DetailNativeMetric.CONTINUATION_HIT_PIXELS]!!,0.0)
        assertEquals(8192.0,totals[DetailNativeMetric.BOX_CACHE_BYTES]!!,0.0)
        assertEquals(512.0,totals[DetailNativeMetric.FILM_LOG_CACHE_BYTES]!!,0.0)
        assertEquals(2.0,totals[DetailNativeMetric.GRAIN_BATCHES]!!,0.0)
        assertEquals(2.5,totals[DetailNativeMetric.DIR_WAIT_MS]!!,0.0)
        assertEquals(1.5,totals[DetailNativeMetric.LONGEST_WAIT_MS]!!,0.0)
        assertEquals(2.0,totals[DetailNativeMetric.CAMERA_FIELD_HITS]!!,0.0)
        assertEquals(summary,SafeInfo.parse(SafeInfo(detailTiming=summary).fields()).detailTiming)
    }

    @Test fun originalViewportCollectsFirstAndCompleteDrawWithoutPerPatchRecords() {
        var now=100L
        val records=mutableListOf<DetailTimingSnapshot>()
        fun patch()=DetailTiming(DetailAttemptKind.REGION,7,now={now},record=records::add)
        val viewport=patch().viewport(28,4)
        repeat(24) { index->
            now+=10
            val output=patch()
            output.collectAsPatch()
            output.validatedBackend(native(true)
                .put("identity",JSONObject().put("width",8192).put("height",6144))
                .put("detailPerformance",JSONObject().put("tileCacheMisses",1).put("gpuSubmitDelta",6)))
            output.returned()
            viewport.includePatch(output)
            output.drawn()
            if(index==0)viewport.mark(DetailTimingPoint.FIRST_PATCH_DRAW)
        }
        viewport.drawn()
        val summary=records.single()
        assertEquals(DetailAttemptKind.VIEWPORT,summary.kind)
        assertEquals(10L,summary.offsets[DetailTimingPoint.FIRST_PATCH_DRAW])
        assertEquals(240L,summary.offsets[DetailTimingPoint.FIRST_DRAW])
        assertEquals(144.0,summary.nativeMetrics[DetailNativeMetric.GPU_SUBMIT_DELTA]!!,0.0)
        val parsed=DetailTimingSnapshot.parse(summary.fields().mapValues{it.value.toString()})!!
        assertEquals(28,parsed.viewportCells)
        assertEquals(4,parsed.reusedCells)
        assertEquals(8192,parsed.width)
        assertEquals(6144,parsed.height)
        assertEquals(summary.nativeMetrics,parsed.nativeMetrics)
    }
    @Test fun firstViewportIncludesColdSetupOrRemainingWarmWaitExactlyOnce() {
        for(entry in DetailEntry.entries) {
            var now=20L
            val records=mutableListOf<DetailTimingSnapshot>()
            fun timing(kind:DetailAttemptKind,context:Long=7)=DetailTiming(kind,context,now={now},record=records::add)
            val first=when(entry) {
                DetailEntry.DIRECT -> timing(DetailAttemptKind.OPEN).also {
                    now+=520
                    it.mark(DetailTimingPoint.JNI_EXIT)
                }.presentation()
                else -> timing(DetailAttemptKind.FIRST_PRESENTATION).also {
                    it.mark(DetailTimingPoint.valueOf(entry.name))
                }
            }
            if(entry==DetailEntry.WARM_IN_PROGRESS)now+=135
            val wait=now-20L
            val region=DetailAttemptKind.REGION
            timing(region,8).viewport(3,0,first).drawn()
            assertNull(records.last().visibleRequest)
            timing(region).viewport(3,0,first).finish(DetailTimingTerminal.STALE)
            assertFalse("detailRequestToCompleteMs" in records.last().fields())
            timing(region).viewport(3,0,first,now+1).finish(DetailTimingTerminal.STALE)
            assertNull(records.last().visibleRequest?.upWaitMs)
            val view=timing(region).viewport(3,0,first,5L)
            now+=28
            first.drawn()
            view.mark(DetailTimingPoint.CENTER_DRAW)
            now+=433
            view.drawn()
            val summary=records.last()
            assertEquals(DetailVisibleRequest(entry,wait,wait+15),summary.visibleRequest)
            assertEquals(wait+43,summary.fields()["detailUpToCenterMs"])
            assertEquals(wait+476,summary.fields()["detailUpToCompleteMs"])
            assertEquals(461L,summary.offsets[DetailTimingPoint.FIRST_DRAW])
            assertEquals(wait+28,summary.fields()["detailRequestToCenterMs"])
            assertEquals(wait+461,summary.fields()["detailRequestToCompleteMs"])
            assertEquals(summary,SafeInfo.parse(SafeInfo(detailTiming=summary).fields()).detailTiming)
            val corrupt=summary.fields().mapValues{it.value.toString()}+("detailRequestWaitMs" to "-1")
            assertNull(DetailTimingSnapshot.parse(corrupt)!!.visibleRequest)
            timing(region).viewport(3,3,first).drawn()
            assertNull(records.last().visibleRequest)
        }
    }

    @Test fun timestampsSeparateQueueReservationNativeAndDrawAndFinishOnce(){
        var time=100L;val out=mutableListOf<DetailTimingSnapshot>()
        val t=DetailTiming(DetailAttemptKind.REGION,8,now={time},record=out::add)
        time=105;t.mark(DetailTimingPoint.RENDER_QUEUED);time=111;t.mark(DetailTimingPoint.WORKER_STARTED)
        time=120;t.mark(DetailTimingPoint.RESERVATION_REQUESTED);time=160;t.mark(DetailTimingPoint.RESERVATION_ACQUIRED)
        time=162;t.mark(DetailTimingPoint.JNI_ENTER);time=190;t.mark(DetailTimingPoint.JNI_EXIT)
        time=200;t.mark(DetailTimingPoint.CONVERSION_END);time=203;t.mark(DetailTimingPoint.ADOPTED);time=210;t.drawn()
        time=300;t.mark(DetailTimingPoint.JNI_ENTER);t.drawn();t.finish(DetailTimingTerminal.CANCELLED)
        assertEquals(1,out.size);val s=out.single();assertEquals(8L,s.context);assertEquals(62L,s.offsets[DetailTimingPoint.JNI_ENTER]);assertEquals(110L,s.offsets[DetailTimingPoint.FIRST_DRAW]);assertEquals(DetailTimingTerminal.DRAW_CALLBACK,s.terminal)
    }
    @Test fun actualCpuFallbackIsNotInferredAsGpu(){
        val out=mutableListOf<DetailTimingSnapshot>();val t=DetailTiming(DetailAttemptKind.OPEN,record=out::add)
        t.validatedBackend(native(false));t.finish(DetailTimingTerminal.OPEN_READY)
        val s=out.single();assertEquals(DetailActualBackend.CPU,s.backend);assertEquals(DetailActualQuality.EXACT_SAME_WORKING_GRID,s.quality);assertEquals(true,s.requestedGpu);assertEquals(true,s.cpuFallback);assertEquals(0L,s.confirmedSubmits)
    }
    @Test fun actualGpuCarriesApproximateQualityAndCumulativeConfirmedCount(){
        val out=mutableListOf<DetailTimingSnapshot>();val t=DetailTiming(DetailAttemptKind.REGION,record=out::add)
        t.validatedBackend(native(true));t.drawn();val s=out.single()
        assertEquals(DetailActualBackend.WGPU,s.backend);assertEquals(DetailActualQuality.APPROXIMATE_SAME_WORKING_GRID,s.quality);assertEquals(false,s.cpuFallback);assertEquals(12L,s.confirmedSubmits)
    }
    @Test fun unknownReasonAndExceptionTextNeverEnterFields(){
        val out=mutableListOf<DetailTimingSnapshot>();val t=DetailTiming(DetailAttemptKind.OPEN,record=out::add)
        t.validatedBackend(native(false,"/private/photos/person@example.com"));t.failed(IllegalStateException("SECRET filename location"))
        val f=out.single().fields().toString();assertTrue(f.contains("unknown"));assertFalse(f.contains("private"));assertFalse(f.contains("SECRET"));assertFalse(f.contains("@"));assertEquals(DetailDiagnosticFailure.OTHER,out.single().failure)
    }
    @Test fun unobservedBackendIsAbsentRatherThanInventedCpu(){
        val out=mutableListOf<DetailTimingSnapshot>();val t=DetailTiming(DetailAttemptKind.OPEN,record=out::add)
        t.failed(CancellationException("secret"));assertNull(out.single().backend);assertFalse(out.single().fields().containsKey("detailRequestedGpu"));assertEquals(DetailTimingTerminal.CANCELLED,out.single().terminal)
    }
    @Test fun sourceRouteDimensionsAndOpenPhasesRoundTripTyped(){
        var time=0L;val out=mutableListOf<DetailTimingSnapshot>();val t=DetailTiming(DetailAttemptKind.OPEN,now={time},record=out::add)
        time=180;t.mark(DetailTimingPoint.SETTLE_END);t.source(false,1152,1536)
        time=200;t.mark(DetailTimingPoint.DECODE_START);time=400;t.mark(DetailTimingPoint.DECODE_END);t.finish(DetailTimingTerminal.OPEN_READY)
        val restored=SafeInfo.parse(SafeInfo(detailTiming=out.single()).fields()).detailTiming!!
        assertEquals(out.single(),restored);assertEquals(DetailSourceRoute.DECODE_ORIGINAL,restored.sourceRoute)
        assertEquals(180L,restored.offsets[DetailTimingPoint.SETTLE_END])
    }
    @Test fun originalLinearRouteDoesNotClaimDecode(){
        val out=mutableListOf<DetailTimingSnapshot>();val t=DetailTiming(DetailAttemptKind.OPEN,record=out::add)
        t.source(true,8,7);t.finish(DetailTimingTerminal.OPEN_READY)
        assertEquals(DetailSourceRoute.EXISTING_LINEAR,out.single().sourceRoute);assertFalse(out.single().fields().containsKey("detailTimingDECODE_START"))
    }
    @Test fun diskParserDropsUntrustedKeysOutOfRangeAndMalformedTypes(){
        val f=mapOf("detailAttempt" to "1","detailContext" to "1","detailKind" to "REGION","detailTerminal" to "DRAW_CALLBACK","detailTimingJNI_ENTER" to "-1","detailTimingJNI_EXIT" to "604800001","detailGridWidth" to "9000","detailConfirmedSubmits" to "1.5","detailRequestedGpu" to "yes","detailActualBackend" to "secret","detailPhotoPath" to "/private/a","detailTimingUNKNOWN" to "7","detailBackendReason" to "secret")
        val s=DetailTimingSnapshot.parse(f)!!;val fields=s.fields();assertEquals(5,fields.size);assertEquals(DetailBackendReason.UNKNOWN,s.reason);assertTrue(s.offsets.isEmpty());assertNull(s.width);assertNull(s.backend);assertNull(s.requestedGpu);assertNull(s.confirmedSubmits)
    }
    @Test fun parserRequiresKnownKindTerminalAndPositiveLocalTokens(){
        val f=mapOf("detailAttempt" to "1","detailContext" to "2","detailKind" to "OPEN","detailTerminal" to "OPEN_READY")
        assertNotNull(DetailTimingSnapshot.parse(f));for((key,value)in listOf("detailAttempt" to "0","detailContext" to "-1","detailKind" to "PRIVATE","detailTerminal" to "PRIVATE"))assertNull(DetailTimingSnapshot.parse(f+(key to value)))
    }
    @Test fun jsonRoundTripKeepsBooleansAndNumbersTyped(){
        val out=mutableListOf<DetailTimingSnapshot>();val t=DetailTiming(DetailAttemptKind.OPEN,record=out::add);t.validatedBackend(native(true));t.finish(DetailTimingTerminal.OPEN_READY)
        val j=JSONObject(SafeInfo(detailTiming=out.single()).typedFields())
        assertEquals(true,j.get("detailRequestedGpu"));assertEquals(12L,(j.get("detailConfirmedSubmits")as Number).toLong());assertEquals("WGPU",j.getString("detailActualBackend"))
    }
    @Test fun presentationPreservesOriginalClockAndContextButHasDistinctAttempt(){
        var time=100L;val out=mutableListOf<DetailTimingSnapshot>();val t=DetailTiming(DetailAttemptKind.OPEN,now={time},record=out::add)
        time=300;t.mark(DetailTimingPoint.JNI_EXIT);t.validatedBackend(native(true));t.finish(DetailTimingTerminal.OPEN_READY)
        val p=t.presentation();time=450;p.drawn();assertEquals(2,out.size);assertEquals(out[0].context,out[1].context);assertNotEquals(out[0].attempt,out[1].attempt);assertEquals(350L,out[1].offsets[DetailTimingPoint.FIRST_DRAW]);assertEquals(200L,out[1].offsets[DetailTimingPoint.JNI_EXIT]);assertEquals(DetailActualBackend.WGPU,out[1].backend)
    }
    @Test fun phaseMarkIsFirstObservationAndMonotonicClockIsOnlySource(){
        var time=50L;val out=mutableListOf<DetailTimingSnapshot>();val t=DetailTiming(DetailAttemptKind.OPEN,now={time},record=out::add)
        time=45;t.mark(DetailTimingPoint.SOURCE_START);time=70;t.mark(DetailTimingPoint.SOURCE_START);t.finish(DetailTimingTerminal.FAILED)
        assertEquals(0L,out.single().offsets[DetailTimingPoint.SOURCE_START])
    }
    @Test fun fixedFailureMappingOmitsRawNativeErrorCodes(){
        assertEquals(DetailDiagnosticFailure.GPU_UNCERTAIN,detailDiagnosticFailure(dev.filmroom.engine.DetailUnavailable("GPU_COMPLETION_UNCERTAIN")))
        assertEquals(DetailDiagnosticFailure.OTHER,detailDiagnosticFailure(dev.filmroom.engine.DetailUnavailable("secret")))
        assertEquals(DetailDiagnosticFailure.SOURCE_IO,detailDiagnosticFailure(java.io.IOException("secret")))
        assertEquals(DetailDiagnosticFailure.ALLOCATION,detailDiagnosticFailure(OutOfMemoryError("secret")))
    }
    @Test fun reusedRateGateIsBoundedAndReportsSuppressedRecords(){
        val gate=PreviewDiagnosticRateGate();repeat(8){assertNotNull(gate.accept(100))};repeat(12){assertNull(gate.accept(200))};assertEquals(12L,gate.accept(1000))
    }
    @Test fun missedDrawDeadlineDoesNotEraseLaterSlowMainThreadAdoption(){
        var time=0L;val out=mutableListOf<DetailTimingSnapshot>();val t=DetailTiming(DetailAttemptKind.REGION,now={time},record=out::add)
        time=10;t.mark(DetailTimingPoint.RETURNED);time=1010;t.finish(DetailTimingTerminal.DRAW_NOT_OBSERVED);t.finish(DetailTimingTerminal.DRAW_NOT_OBSERVED)
        time=1500;t.mark(DetailTimingPoint.ADOPTED);time=1700;t.drawn();t.drawn()
        assertEquals(2,out.size);assertEquals(DetailTimingTerminal.DRAW_NOT_OBSERVED,out[0].terminal);assertEquals(DetailTimingTerminal.DRAW_CALLBACK,out[1].terminal)
        assertEquals(out[0].attempt,out[1].attempt);assertEquals(1500L,out[1].offsets[DetailTimingPoint.ADOPTED]);assertEquals(1700L,out[1].offsets[DetailTimingPoint.FIRST_DRAW])
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun cancellationBeforeCoroutineBodyStillRecordsTerminalOnce()=runTest {
        val records=mutableListOf<DetailTimingSnapshot>();val timing=DetailTiming(DetailAttemptKind.OPEN,record=records::add);var entered=false
        val job=launch(StandardTestDispatcher(testScheduler)){entered=true}
        timing.monitor(job);job.cancel();runCurrent();timing.failed(CancellationException())
        assertFalse(entered);assertEquals(1,records.size);assertEquals(DetailTimingTerminal.CANCELLED,records.single().terminal)
    }

    @Test fun deadlineDrawRaceNeverLabelsObservedDrawAsUnobserved(){
        val pool=java.util.concurrent.Executors.newFixedThreadPool(2)
        try{repeat(40){
            val records=java.util.concurrent.CopyOnWriteArrayList<DetailTimingSnapshot>();val t=DetailTiming(DetailAttemptKind.REGION,record=records::add)
            val gate=java.util.concurrent.CyclicBarrier(2)
            val a=pool.submit{gate.await();t.finish(DetailTimingTerminal.DRAW_NOT_OBSERVED)}
            val b=pool.submit{gate.await();t.drawn()};a.get();b.get()
            assertEquals(1,records.count{it.terminal==DetailTimingTerminal.DRAW_CALLBACK})
            assertTrue(records.filter{it.terminal==DetailTimingTerminal.DRAW_NOT_OBSERVED}.all{!it.offsets.containsKey(DetailTimingPoint.FIRST_DRAW)})
        }}finally{pool.shutdownNow()}
    }
    @Test fun realNativeSetupPanicReasonRemainsRecognizable(){
        assertEquals(DetailBackendReason.SETUP_PANICKED,DetailBackendReason.fromId("gpu_setup_panicked"))
    }

    @Test fun nativeOperationMetricsAreTypedWhitelistedAndRoundTrip(){
        val out=mutableListOf<DetailTimingSnapshot>();val t=DetailTiming(DetailAttemptKind.REGION,record=out::add)
        val response=native(true).put("detailPerformance",JSONObject().put("tileCacheHits",2).put("tileCacheMisses",19).put("gpuSubmitDelta",399).put("sourceReadMs",1.25).put("chainMs",1400.5).put("resultCopyMs",6.75).put("sourcePath","PRIVATE"))
        t.validatedBackend(response);t.sourceCache(true);t.retiring(DetailRetirementReason.SCIENCE_CHANGED);t.drawn()
        val snapshot=out.single();assertEquals(snapshot,SafeInfo.parse(SafeInfo(detailTiming=snapshot).fields()).detailTiming)
        assertEquals(399.0,snapshot.nativeMetrics[DetailNativeMetric.GPU_SUBMIT_DELTA]!!,0.0)
        assertTrue(snapshot.fields()["detailNativeGPU_SUBMIT_DELTA"] is Long)
        assertEquals(true,snapshot.sourceCacheHit);assertEquals(DetailRetirementReason.SCIENCE_CHANGED,snapshot.retirementReason)
        assertFalse(snapshot.fields().toString().contains("PRIVATE"));assertFalse(snapshot.fields().toString().contains("sourcePath"))
    }
    @Test fun malformedNativeMetricsCannotBecomeCountersOrPrivateFields(){
        val out=mutableListOf<DetailTimingSnapshot>();val t=DetailTiming(DetailAttemptKind.REGION,record=out::add)
        t.validatedBackend(native(true).put("detailPerformance",JSONObject().put("tileCacheHits",-1).put("tileCacheMisses",1.5).put("gpuSubmitDelta","399").put("sourceReadMs",604800001).put("chainMs","/private/file")))
        t.drawn();assertTrue(out.single().nativeMetrics.isEmpty())
        val fields=out.single().fields().mapValues{it.value.toString()}+mapOf("detailNativeCHAIN_MS" to "NaN","detailNativeGPU_SUBMIT_DELTA" to "2.5","detailRetirementReason" to "PRIVATE","detailSourceCacheHit" to "maybe")
        val restored=DetailTimingSnapshot.parse(fields)!!;assertTrue(restored.nativeMetrics.isEmpty());assertNull(restored.retirementReason);assertNull(restored.sourceCacheHit)
    }
    @Test fun firstDrawUsesActualRegionCounterAndMapsRegionClockToOpenStart(){
        var time=100L;val out=mutableListOf<DetailTimingSnapshot>()
        val open=DetailTiming(DetailAttemptKind.OPEN,now={time},record=out::add)
        val opened=native(true).also{it.getJSONObject("backend").put("gpuBatches",105)}
        time=1100;open.validatedBackend(opened);open.mark(DetailTimingPoint.JNI_EXIT);open.finish(DetailTimingTerminal.OPEN_READY)
        val presentation=open.presentation()
        time=1200;val region=DetailTiming(DetailAttemptKind.REGION,open.context,now={time},record=out::add)
        region.mark(DetailTimingPoint.RENDER_QUEUED);time=1210;region.mark(DetailTimingPoint.JNI_ENTER)
        time=2600;region.mark(DetailTimingPoint.JNI_EXIT);region.validatedBackend(native(true).also{it.getJSONObject("backend").put("gpuBatches",504)}.put("detailPerformance",JSONObject().put("gpuSubmitDelta",399)))
        time=2610;region.mark(DetailTimingPoint.ADOPTED);time=2620;region.drawn();presentation.drawnOutput(region);presentation.drawn()
        val drawn=out.last();assertEquals(504L,drawn.confirmedSubmits);assertEquals(399.0,drawn.nativeMetrics[DetailNativeMetric.GPU_SUBMIT_DELTA]!!,0.0)
        assertEquals(1110L,drawn.offsets[DetailTimingPoint.FIRST_REGION_JNI_ENTER]);assertEquals(2500L,drawn.offsets[DetailTimingPoint.FIRST_REGION_JNI_EXIT]);assertEquals(2520L,drawn.offsets[DetailTimingPoint.FIRST_DRAW])
        assertEquals(1000L,drawn.offsets[DetailTimingPoint.JNI_EXIT])
    }
    @Test fun returningToAnAlreadyDrawnPatchDoesNotBillOldWorkTwice() {
        val records=mutableListOf<DetailTimingSnapshot>()
        val tile=DetailTiming(DetailAttemptKind.REGION,77,now={100},record=records::add)
        tile.mark(DetailTimingPoint.JNI_ENTER)
        tile.validatedBackend(native(true).put("detailPerformance",JSONObject()
            .put("gpuSubmitDelta",7).put("tileCacheMisses",1)))
        tile.collectAsPatch()
        tile.drawn()
        val reused=DetailTiming(DetailAttemptKind.FIRST_PRESENTATION,77,now={100},record=records::add)
        reused.mark(DetailTimingPoint.WARM_READY)
        reused.drawnOutput(tile)
        reused.drawn()
        val snapshot=records.single()
        assertEquals(1152,snapshot.width)
        assertEquals(1536,snapshot.height)
        assertEquals(DetailActualBackend.WGPU,snapshot.backend)
        assertTrue(snapshot.nativeMetrics.isEmpty())
        assertFalse(snapshot.offsets.containsKey(DetailTimingPoint.FIRST_REGION_JNI_ENTER))
        assertEquals(snapshot,SafeInfo.parse(SafeInfo(detailTiming=snapshot).fields()).detailTiming)
    }
    @Test fun differentContextCannotOverwriteFirstPresentationMetrics(){
        val out=mutableListOf<DetailTimingSnapshot>();val open=DetailTiming(DetailAttemptKind.OPEN,record=out::add)
        open.validatedBackend(native(true));val p=open.presentation()
        val other=DetailTiming(DetailAttemptKind.REGION,open.context+1,record=out::add)
        other.validatedBackend(native(false));other.mark(DetailTimingPoint.JNI_ENTER);p.drawnOutput(other);p.drawn()
        assertEquals(DetailActualBackend.WGPU,out.last().backend);assertEquals(12L,out.last().confirmedSubmits);assertFalse(out.last().offsets.containsKey(DetailTimingPoint.FIRST_REGION_JNI_ENTER))
    }

    @Test fun detailRecipesUseOnlySafeSharedExportLabels() {
        val original=dev.filmroom.model.EditorState(filmStock="cinestill_800t",diffusionFilter="black_pro_mist")
        val fields=DetailDiagnostics.recipe(original).fields()
        assertEquals("cinestill_800t",fields["film"])
        assertEquals("kodak_portra_endura",fields["paper"])
        assertEquals("black_pro_mist",fields["diffusionFilter"])
        assertEquals("print",fields["outputRoute"])
        assertEquals("0.5",fields["diffusionStrength"])
        assertEquals("35.0",fields["filmFormatMm"])
        assertEquals(fields,SafeInfo.parse(fields).fields())
        val path="/storage/SECRET.dng"
        val untrusted=DetailDiagnostics.recipe(original.copy(filmStock=path,paperStock=path,diffusionFilter=path,
            outputRoute=path,diffusionStrength=Float.NaN)).fields()
        assertFalse(untrusted.toString().contains(path))
        assertFalse("film" in untrusted || "paper" in untrusted || "diffusionStrength" in untrusted)
    }

    @Test fun completeDiagnosticRecordRemainsWithinStorageLimitAndRoundTrips() {
        val detail=DetailTimingSnapshot(
            Long.MAX_VALUE,Long.MAX_VALUE,DetailAttemptKind.FIRST_PRESENTATION,
            DetailTimingPoint.entries.associateWith{604_800_000L},DetailTimingTerminal.DRAW_NOT_OBSERVED,
            DetailActualBackend.WGPU,DetailActualQuality.APPROXIMATE_SAME_WORKING_GRID,
            DetailBackendReason.FIELD_CAPACITY,false,false,1_800_000_000L,
            DetailSourceRoute.DECODE_ORIGINAL,1536,1536,DetailDiagnosticFailure.MEMORY_ADMISSION,1_000_000L,
            false,DetailRetirementReason.EXTERNAL_INVALIDATION,
            DetailNativeMetric.entries.associateWith{if(it.count)1_800_000_000.0 else 604_799_999.1234567},
        )
        val event=DiagnosticEvent(253402300799999L,Long.MAX_VALUE,"f".repeat(32),Long.MAX_VALUE,Long.MAX_VALUE,
            Operation.PREVIEW_PRESENTATION,Stage.END,Outcome.FAILED,info=SafeInfo(detailTiming=detail))
        val line=event.line()
        assertTrue("Complete bounded detail record must fit storage: ${line.toByteArray().size}",line.toByteArray().size<=4096)
        assertEquals(event,DiagnosticEvent.parse(line))
        val recipe=DetailDiagnostics.recipe(dev.filmroom.model.EditorState(
            filmStock="fujifilm_superia_xtra_800",paperStock="fujifilm_crystal_archive_typeii",
            diffusionFilter="black_pro_mist",diffusionStrength=0.91f,diffusionSize=0.81f))
        val withRecipe=event.copy(info=recipe.copy(detailTiming=detail,
            runtime=DiagnosticRuntime.parse(mapOf("gitSha" to "01234567","thermalStatus" to "5"))))
        val encoded=withRecipe.line()
        assertTrue("Detailed recipe must fit storage: ${encoded.toByteArray().size}",encoded.toByteArray().size<=4096)
        assertEquals(withRecipe,DiagnosticEvent.parse(encoded))
    }


    @Test fun originalCountersAreTypedBoundedAndIndependentOfDetailDiskQueue() {
        val observed=mutableListOf<DetailTimingSnapshot>()
        val stats=JSONObject().put("filmLogBlocks",2).put("filmLogPixels",1200)
            .put("filmLogHitPixels",700).put("scatterPixels",32).put("boxPixels",320)
            .put("reusedRows",5).put("maximumHits",1)
        val viewport=DetailTiming(DetailAttemptKind.REGION,9,record=observed::add).viewport(2,0)
        repeat(2) {
            val patch=DetailTiming(DetailAttemptKind.REGION,9,record=observed::add)
            patch.collectAsPatch()
            patch.validatedBackend(native(true).put("detailPerformance",stats))
            viewport.includePatch(patch)
        }
        viewport.drawn()
        val record=observed.single()
        assertEquals(4L,record.fields()["detailNativeFILM_LOG_BLOCKS"])
        assertEquals(2400L,record.fields()["detailNativeFILM_LOG_PIXELS"])
        assertEquals(1400L,record.fields()["detailNativeFILM_LOG_HIT_PIXELS"])
        assertEquals(64L,record.fields()["detailNativeSCATTER_PIXELS"])
        assertEquals(640L,record.fields()["detailNativeBOX_PIXELS"])
        assertEquals(10L,record.fields()["detailNativeREUSED_ROWS"])
        assertEquals(2L,record.fields()["detailNativeMAXIMUM_HITS"])
        assertEquals(record,SafeInfo.parse(SafeInfo(detailTiming=record).fields()).detailTiming)
        val bad=record.fields().mapValues{it.value.toString()}+mapOf(
            "detailNativeFILM_LOG_BLOCKS" to "-1","detailNativeREUSED_ROWS" to "2.1",
            "detailNativeBOX_PIXELS" to "1800000001","dnSCATTER_PIXELS" to "999")
        val parsed=DetailTimingSnapshot.parse(bad)!!.nativeMetrics
        assertNull(parsed[DetailNativeMetric.FILM_LOG_BLOCKS])
        assertNull(parsed[DetailNativeMetric.REUSED_ROWS])
        assertNull(parsed[DetailNativeMetric.BOX_PIXELS])
        assertEquals(64.0,parsed.getValue(DetailNativeMetric.SCATTER_PIXELS),0.0)
    }
    @Test fun laterPanHasOnlyItsOwnUpClockAndNoSyntheticFirstOpen() {
        var t=500L
        val records=mutableListOf<DetailTimingSnapshot>()
        fun start()=DetailTiming(DetailAttemptKind.REGION,2,now={t},record=records::add)
        val pan=start().viewport(4,2,up=470L,revision=3)
        t+=12
        pan.mark(DetailTimingPoint.CENTER_DRAW)
        t+=40
        pan.drawn()
        val event=records.single()
        assertNull(event.visibleRequest)
        assertEquals(3L,event.viewportRevision)
        assertEquals(42L,event.fields()["detailUpToCenterMs"])
        assertEquals(82L,event.fields()["detailUpToCompleteMs"])
        assertFalse("detailRequestToCompleteMs" in event.fields())
        assertFalse("detailEntry" in event.fields())
        assertEquals(event,SafeInfo.parse(SafeInfo(detailTiming=event).fields()).detailTiming)
        start().viewport(3,1,up=t+1,revision=4).drawn()
        assertNull(records.last().panUpWaitMs)
        start().viewport(3,1,up=t,revision=5).finish(DetailTimingTerminal.STALE)
        assertFalse("detailUpToCompleteMs" in records.last().fields())
        val old=DetailTiming(DetailAttemptKind.FIRST_PRESENTATION,9,now={t},record=records::add)
        start().viewport(3,1,first=old,up=t,revision=6).drawn()
        assertNull(records.last().panUpWaitMs)
        assertNull(records.last().visibleRequest)
    }
    @Test fun maximumViewportStorageRetainsBothClocksAndOnlyCoarsePlacement() {
        val sample=DetailTimingSnapshot(
            Long.MAX_VALUE,Long.MAX_VALUE,DetailAttemptKind.VIEWPORT,
            DetailTimingPoint.entries.associateWith{504_800_000L},DetailTimingTerminal.DRAW_CALLBACK,
            DetailActualBackend.WGPU,DetailActualQuality.APPROXIMATE_SAME_WORKING_GRID,
            DetailBackendReason.FIELD_CAPACITY,false,false,1_800_000_000L,
            DetailSourceRoute.DECODE_ORIGINAL,1536,1536,DetailDiagnosticFailure.MEMORY_ADMISSION,1_000_000L,
            false,DetailRetirementReason.EXTERNAL_INVALIDATION,
            DetailNativeMetric.entries.associateWith{if(it.count)1_800_000_000.0 else 604_799_999.1234567},
            128,128,visibleRequest=DetailVisibleRequest(DetailEntry.WARM_IN_PROGRESS,100_000_000,100_000_000),
            viewportRevision=Long.MAX_VALUE,placement=DetailPlacementSample(65535,65535,1000))
        val event=DiagnosticEvent(253402300799999L,Long.MAX_VALUE,"f".repeat(32),Long.MAX_VALUE,Long.MAX_VALUE,
            Operation.PREVIEW_PRESENTATION,Stage.END,Outcome.FAILED,info=SafeInfo(detailTiming=sample))
        assertEquals(604_800_000L,sample.fields()["detailRequestToCompleteMs"])
        assertEquals(604_800_000L,sample.fields()["detailUpToCompleteMs"])
        val line=event.line()
        assertEquals(DetailTimingPoint.entries.size,DetailTimingPoint.entries.map{it.diskId}.distinct().size)
        assertTrue("Oversized viewport diagnostics ${line.length}",line.length<=4096)
        assertEquals(event,DiagnosticEvent.parse(line))
    }
}
