package dev.filmroom
import dev.filmroom.diagnostics.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29])
class ExportExecutionInfoHostTest {
    private fun result(execution: JSONObject) = JSONObject().put("elapsedMs", 125.0).put("metrics",
        JSONObject().put("exportExecution", execution).put("gpu", JSONObject().put("requested",false).put("active",false).put("backend","cpu")))
    @Test fun denseJournalKeysAreUniqueAndLegacyRowsSurviveUpgrade() {
        val all=ExportStageTime.entries
        assertEquals(all.size,all.map{it.diskKey}.distinct().size)
        val max=all.associateWith{604799999.1234567}
        val old=all.associate{it.legacyDiskKey to "604799999.1234567"}
        assertEquals(max,SafeInfo.parse(old).exportStageTimes)
        val counters="1800000000"
        val row="post_halation_raw,1,"+List(4){"4294967296"}.joinToString(",")+","+counters+","+
            List(4){"604800000000"}.joinToString(",")
        val fields=GpuExportCounters.read(JSONObject().put("exportCounters",org.json.JSONArray(List(10){1_800_000_000L})))!!
            .fields().mapValues{it.value.toString()}+("gpuWritePassesUs" to List(4){row}.joinToString("/"))
        val info=SafeInfo.parse(fields).copy(exportStageTimes=max)
        assertNotNull(info.typedFields()["gpuWritePassesUs"])
        val event=DiagnosticEvent(253402300799999L,Long.MAX_VALUE,"f".repeat(32),Long.MAX_VALUE,Long.MAX_VALUE,
            Operation.EXPORT_RENDER,Stage.NATIVE_EXIT,info=info)
        assertTrue(event.line().toByteArray().size<=4096)
        assertEquals(info.typedFields(),DiagnosticEvent.parse(event.line())!!.info.typedFields())
    }

    @Test fun exactTypedTelemetryAndGpuSurviveRoundTrip() {
        val info=ExportExecutionInfo.fromNativeResult(result(JSONObject().put("poolStatus","private_bounded")
            .put("workerCap",6).put("admissionWaitMs",2.25).put("interactiveWaits",3).put("interactiveSerialChunks",5).put("activePoolWorkers",6).put("parallelParticleChunks",288).put("serialParticleChunks",5).put("interactiveWaitMs",123.5)
            .put("policy","/private/photo.jpg")))
        assertEquals(6L,info.exportWorkerCap);assertEquals(2.25,info.exportAdmissionWaitMs)
        assertEquals(3L,info.exportInteractiveWaits);assertEquals(5L,info.exportInteractiveSerialChunks)
        assertEquals(6L,info.exportWorkers);assertEquals(288L,info.exportParallelChunks)
        assertEquals(5L,info.exportSerialChunks);assertEquals(123.5,info.exportInteractiveWaitMs)
        assertEquals(ExportPoolStatus.PRIVATE_BOUNDED,info.exportPoolStatus)
        assertEquals(false,info.gpuActive);assertEquals(GpuBackend.CPU,info.gpuBackend)
        assertEquals(info.typedFields(),SafeInfo.parse(info.fields()).typedFields())
        assertFalse(info.fields().toString().contains("private/photo"))
    }
    @Test fun malformedValuesAreNotCoercedOrRetained() {
        val info=ExportExecutionInfo.fromNativeResult(result(JSONObject().put("poolStatus","/private/path")
            .put("activePoolWorkers",7).put("parallelParticleChunks","288").put("serialParticleChunks",-1).put("interactiveWaitMs","123")))
        assertNull(info.exportWorkers);assertNull(info.exportParallelChunks);assertNull(info.exportSerialChunks)
        assertNull(info.exportInteractiveWaitMs);assertNull(info.exportPoolStatus)
        assertEquals(false,info.gpuActive)
        val disk=SafeInfo.parse(mapOf("exportWorkers" to "99", "exportInteractiveWaitMs" to "NaN", "exportPoolStatus" to "secret"))
        assertTrue(disk.typedFields().isEmpty())
    }
    @Test fun hugeNegativeAndNonFinitePersistedTelemetryIsFiltered() {
        val info=ExportExecutionInfo.fromNativeResult(result(JSONObject().put("activePoolWorkers",4.0)
            .put("workerCap",-1).put("parallelParticleChunks",Long.MAX_VALUE).put("admissionWaitMs",604_800_001.0)))
        assertNull(info.exportWorkers);assertNull(info.exportWorkerCap);assertNull(info.exportParallelChunks);assertNull(info.exportAdmissionWaitMs)
        for (value in listOf("NaN","Infinity","-Infinity","-1","1e300")) {
            assertTrue(SafeInfo.parse(mapOf("exportAdmissionWaitMs" to value)).typedFields().isEmpty())
        }
    }
    @Test fun stageTimingsAreNumericBoundedAndAllowlisted() {
        val native = result(JSONObject())
        val rows = org.json.JSONArray()
        fun stage(name: String, value: Any) {
            rows.put(JSONObject().put("stage", name).put("elapsedMs", value))
        }
        stage("gpu_film_log", 452.5)
        stage("gpu_from_film_log", 1225)
        stage("in_backup_worker", 134.0)
        stage("gpu_film_log_cache_miss", 0)
        stage("in_wait_read", 45.5)
        stage("in_wait_final", 12)
        stage("/private/path", 9)
        stage("in_upload_worker", "42")
        stage("in_io_tail", -1)
        stage("gpu_output_commit", 604800001)
        native.getJSONObject("metrics").put("stages", rows)
        val info = ExportExecutionInfo.fromNativeResult(native)
        assertEquals(6, info.exportStageTimes.size)
        assertEquals(45.5, info.typedFields()["exportWaitReadMs"])
        assertEquals(12.0, info.typedFields()["exportWaitFinalMs"])
        assertEquals(452.5, info.typedFields()["exportFilmLogMs"])
        assertEquals(1225.0, info.typedFields()["exportFromFilmLogMs"])
        assertEquals(0.0, info.typedFields()["exportFilmLogMissMs"])
        assertFalse(info.fields().toString().contains("/private/path"))
        assertEquals(info.typedFields(), SafeInfo.parse(info.fields()).typedFields())
        assertTrue(SafeInfo.parse(mapOf("exportReadMs" to "Infinity")).typedFields().isEmpty())
    }
    @Test fun bindGroupRateIncludesUncacheableRequestsAndRejectsMalformedEvidence() {
        fun read(values:String):SafeInfo {
            val packet=result(JSONObject())
            packet.getJSONObject("metrics").getJSONObject("gpu").put("bindGroups",org.json.JSONArray(values))
            return ExportExecutionInfo.fromNativeResult(packet)
        }
        val info=read("[1000,100,816]")
        val typed=info.typedFields()
        assertEquals(1000L,typed["gpuBindRequests"])
        assertEquals(100L,typed["gpuBindUncacheable"])
        assertEquals(816L,typed["gpuBindHits"])
        assertEquals(84L,typed["gpuBindMisses"])
        assertEquals(81.6,typed["gpuBindHitPct"])
        assertEquals(typed,SafeInfo.parse(info.fields()).typedFields())
        assertNull(read("[0,0,0]").typedFields()["gpuBindHitPct"])
        for(invalid in listOf("[1,1,1]","[-1,0,0]","[2,1]","[2,0,1,2]","[2,0,1.5]","[2,0,\"1\"]","[1800000001,0,0]")) {
            assertNull(invalid,read(invalid).gpuBindGroups)
        }
        assertNull(ExportExecutionInfo.fromNativeResult(result(JSONObject())).gpuBindGroups)
        assertNull(SafeInfo.parse(mapOf("gpuBindHitPct" to "100.0")).gpuBindGroups)
    }
    @Test fun asynchronousStageAndSubmissionBreakdownKeepsUnitsAndFitsPersistedExport() {
        val stages=linkedMapOf("in_map_acquire" to "exportMapAcquireMs", "in_map_fill" to "exportMapFillMs",
            "in_source_io" to "exportSourceIoMs","in_readback_wait" to "exportReadbackWaitMs",
            "in_readback_copy" to "exportReadbackCopyMs","in_queue_capacity" to "exportQueueCapacityMs")
        val counters=listOf("gpuPrepassSubmits","gpuPrefixSubmits","gpuSuffixSubmits","gpuCameraJoined",
            "gpuCameraBudgetRejected","gpuCameraOtherRejected","gpuUploadAllocated","gpuUploadReused",
            "gpuDeferredTiles","gpuQueueStalls")
        val native=result(JSONObject().put("poolStatus","private_bounded").put("activePoolWorkers",6)
            .put("admissionWaitMs",432.0).put("interactiveWaitMs",52.12))
        val metrics=native.getJSONObject("metrics")
        metrics.getJSONObject("gpu").put("exportCounters",org.json.JSONArray((1..10).toList()))
            .put("bindGroups",org.json.JSONArray("[3264,139,2717]")).put("gpuBatches",496)
        val pass=JSONObject().put("phase","from_film_log").put("mapped",false)
            .put("planBytes",671088640).put("writerBytes",33554432).put("extraBytes",8388608)
            .put("peakBytes",33445566).put("stalls",5).put("queueWaitMs",0.125)
            .put("uploadWaitMs",1.25).put("writeWorkerMs",234.5).put("drainMs",10)
        metrics.getJSONObject("gpu").put("writePasses",org.json.JSONArray(List(4){pass}))
        val rows=org.json.JSONArray()
        for((i,name) in stages.keys.withIndex())rows.put(JSONObject().put("stage",name).put("elapsedMs",i+0.375))
        for(stage in ExportStageTime.entries.filter { !it.stage.startsWith("app_") && it.stage !in stages })
            rows.put(JSONObject().put("stage",stage.stage).put("elapsedMs",1372.1234567891234))
        metrics.put("stages",rows)
        val info=ExportExecutionInfo.fromNativeResult(native)
        val typed=info.typedFields()
        for((i,name) in counters.withIndex())assertEquals(name,i+1L,typed[name])
        val packed="from_film_log,0,671088640,33554432,8388608,33445566,5,125,1250,234500,10000"
        assertEquals(List(4){packed}.joinToString("/"),typed["gpuWritePassesUs"])
        assertNull(GpuWritePasses.parse(packed.replace("from_film_log","private_path")))
        assertNotNull(GpuWritePasses.parse(packed.replace("33445566","334455660")))
        assertNull(GpuWritePasses.parse(packed.replace("33445566","734455660")))
        pass.put("phase","private_path")
        assertNull(ExportExecutionInfo.fromNativeResult(native).typedFields()["gpuWritePassesUs"])
        for((i,name) in stages.values.withIndex())assertEquals(name,i+0.375,typed[name])
        val event=DiagnosticEvent(254327677676,12345,"e".repeat(32),124,617,Operation.EXPORT_RENDER,Stage.NATIVE_EXIT,info=info)
        assertTrue("line size ${event.line().length}",event.line().toByteArray().size<=4096)
        assertEquals(typed,DiagnosticEvent.parse(event.line())!!.info.typedFields())
    }
    @Test fun gpuCounterTupleIsOptionalAndAllOrNothing() {
        val native=result(JSONObject())
        val gpu=native.getJSONObject("metrics").getJSONObject("gpu")
        assertNull(ExportExecutionInfo.fromNativeResult(native).gpuExportCounters)
        for(bad in listOf("","1,2","\"1\"","1.0","null","-1","1800000001","true")) {
            gpu.put("exportCounters",org.json.JSONArray("[$bad"+(if(bad.isEmpty())"" else ",")+"0,1,2,3,4,5,6,7,8]"))
            assertNull(bad,ExportExecutionInfo.fromNativeResult(native).gpuExportCounters)
        }
        assertNull(SafeInfo.parse(mapOf("gpuUploadAllocated" to "1")).gpuExportCounters)
    }
    @Test fun missingExecutionNeverInventsParallelUse() {
        val info=ExportExecutionInfo.fromNativeResult(JSONObject().put("gpu",JSONObject().put("active",false)))
        assertNull(info.exportPoolStatus);assertNull(info.exportWorkers);assertEquals(false,info.gpuActive)
    }
}
