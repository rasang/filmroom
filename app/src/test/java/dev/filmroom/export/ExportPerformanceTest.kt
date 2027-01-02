package dev.filmroom.export

import dev.filmroom.diagnostics.ExportStageTime
import dev.filmroom.diagnostics.ExportDiagnosticContext
import dev.filmroom.diagnostics.ExportExecutionInfo
import dev.filmroom.diagnostics.SafeInfo
import dev.filmroom.engine.ExportDisplayProgress
import dev.filmroom.io.ExportFormat
import dev.filmroom.model.EditorState
import dev.filmroom.model.CompositionTransform
import dev.filmroom.border.FinalImageRows
import dev.filmroom.border.FinalImageSampling
import dev.filmroom.io.UltraHdrJpeg
import dev.filmroom.io.OutputColorSpace
import dev.filmroom.io.LinearRgb
import dev.filmroom.io.LinearRgbPng
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.util.zip.InflaterInputStream
import kotlin.math.pow
import kotlin.math.roundToInt
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.EmptyCoroutineContext
import java.io.File
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29])
class ExportPerformanceTest {
    @Test fun timingsRoundTripAndNativeCannotForgeAppTimes() {
        val rows=JSONArray()
        val native=ExportStageTime.entries.filterNot{it.stage.startsWith("app_")}
        native.forEach { rows.put(JSONObject().put("stage",it.stage).put("elapsedMs",1.5)) }
        for((stage,ms) in listOf("in_direct_gamut" to -1,"in_direct_write" to "12",
            "in_physical" to 604_800_001,"untrusted" to 4,"app_user_commit" to 3)) {
            rows.put(JSONObject().put("stage",stage).put("elapsedMs",ms))
        }
        val fields=ExportStageTime.fromNative(JSONObject().put("stages",rows))
        assertEquals(native.associateWith{1.5},fields)
        val all=ExportStageTime.entries.associateWith{2.5}
        assertEquals(all,SafeInfo.parse(SafeInfo(exportStageTimes=all).fields()).exportStageTimes)
    }

    @Test fun historicalSourceOverlapCountsOnlyTheSharedInterval() {
        val timing=ExportAttemptTiming()
        fun span(stage:ExportStageTime,start:Long,end:Long)=timing.elapsed(stage,start*1_000_000,end*1_000_000)
        span(ExportStageTime.RENDER,10,90)
        span(ExportStageTime.SAVE,95,125)
        span(ExportStageTime.REMAINING_PREVIEW,65,100)
        val times=timing.finish(true).exportStageTimes
        assertEquals(25.0,times.getValue(ExportStageTime.HISTORY_RENDER),0.0)
        assertEquals(5.0,times.getValue(ExportStageTime.HISTORY_SAVE),0.0)
        assertEquals(35.0,times.getValue(ExportStageTime.REMAINING_PREVIEW),0.0)
        span(ExportStageTime.REMAINING_PREVIEW,130,150)
        assertEquals(0.0,timing.finish(true).exportStageTimes.getValue(ExportStageTime.HISTORY_SAVE),0.0)
        assertFalse(ExportStageTime.HISTORY_RENDER in ExportAttemptTiming().finish(true).exportStageTimes)
    }

    @Test fun clickToMediaIncludesIntakeAndWaitButRecoveredAttemptsHaveNoClick() {
        var t=100_000_000L
        val attempt=ExportAttemptTiming(0L){t}
        t+=10_000_000L
        attempt.captured()
        t+=20_000_000L
        attempt.start()
        t+=20_000_000L
        attempt.prepared()
        t+=10_000_000L
        attempt.committed()
        t+=40_000_000L
        val fields=attempt.finish(true).exportStageTimes
        assertEquals(10.0,fields.getValue(ExportStageTime.CAPTURE),0.0)
        assertEquals(20.0,fields.getValue(ExportStageTime.QUEUE_WAIT),0.0)
        assertEquals(30.0,fields.getValue(ExportStageTime.WORKER_COMMIT),0.0)
        assertEquals(10.0,fields.getValue(ExportStageTime.MEDIA_PUBLISH),0.0)
        assertEquals(160.0,fields.getValue(ExportStageTime.USER_COMMIT),0.0)
        assertEquals(200.0,fields.getValue(ExportStageTime.USER_DONE),0.0)
        val retry=ExportAttemptTiming(now={t})
        retry.start()
        retry.committed()
        assertEquals(setOf(ExportStageTime.WORKER_COMMIT),retry.finish(true).exportStageTimes.keys)
        assertEquals(mapOf(ExportStageTime.USER_STOP to 200.0), ExportAttemptTiming(0L){t}.finish(false).exportStageTimes)
    }

    @Test fun nativeStageTimesSurviveMissingPoolStatisticsAndZeroCostRouteFlags() {
        val stages = JSONArray()
        for (stage in listOf("in_front_streamed", "gpu_film_log_cache_hit_only",
            "gpu_film_log_cache_rejected_grid", "in_print_from_log")) {
            stages.put(JSONObject().put("stage",stage).put("elapsedMs",if(stage.startsWith("in_")) 72.5 else 0.0))
        }
        val result = JSONObject().put("metrics",JSONObject().put("stages",stages))
        val times = ExportExecutionInfo.fromNativeResult(result).exportStageTimes
        assertEquals(4,times.size)
        assertEquals(72.5,times.getValue(ExportStageTime.FRONT_STREAMED),0.0)
        assertEquals(72.5,times.getValue(ExportStageTime.PRINT_FROM_LOG),0.0)
        assertEquals(0.0,times.getValue(ExportStageTime.CACHE_HIT_ONLY),0.0)
        assertEquals(0.0,times.getValue(ExportStageTime.CACHE_REJECTED_GRID),0.0)
    }

    @Test fun physicalWorkUsesIndependentAxesFusedPassAndAccumulationWithoutDoubleCounting() {
        val stages=JSONArray()
        for((stage,ms) in listOf("in_physical" to 97,"in_physical_h" to 3,"in_physical_v" to 13,
            "in_physical_hv" to 51,"in_physical_accumulate" to 8)) {
            stages.put(JSONObject().put("stage",stage).put("elapsedMs",ms))
        }
        val values=ExportStageTime.fromNative(JSONObject().put("stages",stages))
        assertEquals(mapOf(ExportStageTime.PHYSICAL to 97.0, ExportStageTime.PHYSICAL_H to 3.0,
            ExportStageTime.PHYSICAL_V to 13.0,ExportStageTime.PHYSICAL_HV to 51.0,
            ExportStageTime.PHYSICAL_ACCUMULATE to 8.0),values)
    }

    @Test fun diagnosticsLinkOnlyThePhasesOfOneAttempt() {
        val first=ExportDiagnosticContext()
        val next=ExportDiagnosticContext()
        val info=first.enrich(SafeInfo(width=23,height=17))
        assertEquals(first.attempt,SafeInfo.parse(info.fields()).exportAttempt)
        assertEquals(next.attempt,next.enrich(info).exportAttempt)
        assertNotEquals(first.attempt,next.attempt)
        assertNull(SafeInfo.parse(mapOf("exportAttempt" to "-1")).exportAttempt)
        assertFalse(SafeInfo(exportAttempt=0L).fields().containsKey("exportAttempt"))
    }

    @Test fun exactBinaryMetadataHashAndLengthPrefixesRemainStable() {
        val bytes=ByteArray(256){it.toByte()}
        fun digest(input:ByteArray)=java.security.MessageDigest.getInstance("SHA-256")
            .digest(input).joinToString(""){"%02x".format(it)}
        assertEquals(digest(bytes),EncodedPayloadCache.digestBytes(bytes))
        val original=listOf(null,"","📷","a|b")
        val raw=ByteArrayOutputStream()
        java.io.DataOutputStream(raw).use { output ->
            original.forEach { value ->
                val utf8=value?.toByteArray(Charsets.UTF_8)
                output.writeInt(utf8?.size ?: -1)
                if(utf8!=null)output.write(utf8)
            }
        }
        assertEquals(digest(raw.toByteArray()),EncodedPayloadCache.key(*original.toTypedArray()).digest)
    }

    @Test fun failureDuringRenderKeepsItsTimeAndDoesNotInventCompletionOrSave() {
        var now=0L
        val timing=ExportAttemptTiming(0L){now}
        timing.start()
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            timing.measure(ExportStageTime.RENDER) {
                now+=13_000_000L
                throw java.util.concurrent.CancellationException()
            }
        }
        assertEquals(mapOf(ExportStageTime.RENDER to 13.0, ExportStageTime.USER_STOP to 13.0),
            timing.finish(false).exportStageTimes)
    }

    @Test fun workerCompletionIsSeparateFromCosmeticThumbnailAndCleanup() {
        var now=0L
        val timing=ExportAttemptTiming(0L){now}
        timing.start()
        now+=11_000_000L
        timing.committed()
        now+=1_000_000L
        timing.completed()
        timing.measure(ExportStageTime.FINAL_THUMBNAIL){now+=7_000_000L}
        val fields=timing.finish(true).exportStageTimes
        assertEquals(11.0,fields.getValue(ExportStageTime.USER_COMMIT),0.0)
        assertEquals(12.0,fields.getValue(ExportStageTime.USER_COMPLETED),0.0)
        assertEquals(19.0,fields.getValue(ExportStageTime.USER_DONE),0.0)
        assertFalse(ExportStageTime.USER_STOP in fields)
    }

    @Test fun progressSamplesAvoidDiskAndCannotReviveCancelledWork() {
        val root=Files.createTempDirectory("progress").toFile()
        try {
            val store=ExportJobStore(root)
            val j=ExportJob(ExportJobStore.newId(),1000L,EditorState(),400,300,ExportFormat.PNG,95,ExportJobState.RUNNING)
            store.update(j)
            val file=File(store.directory(j.id),"manifest.json")
            val before=file.readText()
            val sample=ExportDisplayProgress(1,1,10)
            assertEquals(sample,store.publishProgress(j.id,sample)?.progress)
            assertEquals(sample,store.get(j.id)?.progress)
            assertNull(store.publishProgress(j.id,sample))
            assertEquals(before,file.readText())
            store.publishProgress(j.id,sample.copy(measured=true))
            assertTrue(JSONObject(file.readText()).getBoolean("measuredProgress"))
            assertNull(store.publishProgress(j.id,sample,fromNative=true))
            store.publishProgress(j.id,ExportDisplayProgress(3,4,10))
            assertEquals(3,JSONObject(file.readText()).getInt("stage"))
            store.change(j.id){it.copy(state=ExportJobState.CANCELLED)}
            assertNull(store.publishProgress(j.id,ExportDisplayProgress(4,6,10)))
            assertEquals(ExportJobState.CANCELLED,store.get(j.id)?.state)
        } finally {root.deleteRecursively()}
    }

    @Test fun measuredRowsAreExactEvenAtLongLimitAndNeverCertifyCleanup() {
        for(total in listOf(10_000L,Long.MAX_VALUE)) {
            var t=0L
            val points=mutableListOf<ExportDisplayProgress>()
            val work=MeasuredStageWork(1,listOf("spool"),{t}){points+=it}
            work.report("spool",total/2,total)
            assertEquals(if(total==Long.MAX_VALUE)4999L else 5000L,points.last().done)
            t+=101_000_000L
            work.report("spool",total,total)
            work.finish("spool")
            assertEquals(9999L,points.last().done)
        }
    }

    @Test fun abandonedPngTeeNoLongerRequestsAnExpensiveSourceDigest() {
        val dir=Files.createTempDirectory("cache").toFile()
        try {
            val key=EncodedPayloadCache.key("png")
            val cache=EncodedPayloadCache.get(dir)
            assertTrue(cache.enabled)
            var admit=true
            val tee=requireNotNull(cache.beginStream(key,"receipt"){_,write->
                if(admit)write()
                admit
            })
            assertFalse(tee.canFinish())
            tee.write(byteArrayOf(1,2,3))
            assertTrue(tee.canFinish())
            admit=false
            tee.write(byteArrayOf(4))
            assertFalse(tee.canFinish())
            assertNull(tee.finish{})
            assertNull(cache.acquire(key))
        } finally {dir.deleteRecursively()}
    }

    @Test fun copyingMultiChunkPayloadPreservesTheShortLastChunk() {
        val dir=Files.createTempDirectory("copy").toFile()
        try {
            val cache=EncodedPayloadCache.get(dir)
            val key=EncodedPayloadCache.key("test")
            val input=File(dir,"input").apply{writeBytes(ByteArray(131_073){it.toByte()})}
            val output=File(dir,"output")
            val ticket=requireNotNull(cache.stage(key,input,"receipt",0L,{Long.MAX_VALUE}){})
            ticket.commit{}
            requireNotNull(cache.acquire(key)).use{it.copyTo(output){}}
            assertArrayEquals(input.readBytes(),output.readBytes())
        } finally {dir.deleteRecursively()}
    }

    @Test fun sizeCapsOnlyRequestASecondLinearSpoolWhenPixelsActuallyChange() {
        assertEquals("LINEAR",frozenInputKind(true,401,399,401,399))
        assertEquals("LINEAR_SOURCE",frozenInputKind(true,401,399,401,398))
        assertEquals("LINEAR_SOURCE",frozenInputKind(true,401,399,400,399))
        assertEquals("ENCODED",frozenInputKind(false,401,399,401,399))
    }

    @Test fun retriesReclaimPrivateScratchButKeepVerifiedInputsAndSavedImages() {
        val dir=Files.createTempDirectory("cleanup").toFile()
        try {
            val id=ExportJobStore.newId()
            val scratch=listOf("codec-reused-$id.png","codec-output-$id.tif","hdr-gain-$id.jpg",
                "prepared-input.part","pre-imaging-input.rgb.part","clean-encode.part")
            val retained=listOf("codec-reused-a.png","input.rgb","source.rgb","clean-result.image","source.image")
            (scratch+retained).forEach{File(dir,it).writeText("pixels")}
            ExportAttemptFiles.clear(dir)
            assertEquals(retained.toSet(),dir.list().orEmpty().toSet())
        } finally {dir.deleteRecursively()}
    }

    @Test fun plainCropUsesTheSameLinearSamplesAcrossRowSkipsAndOddWidths() {
        val dir=Files.createTempDirectory("crop").toFile()
        try {
            val source=File(dir,"linear")
            val target=File(dir,"result")
            val map=FinalImageSampling(7,11,7,CompositionTransform.Rect(0.0,0.0,1.0,1.0),0.0,0.0,7,3,allRows=true)
            val bytes=ByteBuffer.allocate(7*11*12).order(ByteOrder.LITTLE_ENDIAN)
            repeat(7*11*3){bytes.putFloat(it.toFloat())}
            source.writeBytes(bytes.array())
            FinalImageRows.file(source,target,7,11,7,3,map,{}){_,first,_,_,out->first.copyInto(out)}
            val result=ByteBuffer.wrap(target.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            repeat(3){y->
                val start=map.row(y).first*7*3
                repeat(7*3){assertEquals((start+it).toFloat(),result.getFloat(),0f)}
            }
            assertFalse(result.hasRemaining())
        } finally {dir.deleteRecursively()}
    }

    @Test fun hdrSingleAndDualInputAgreeAcrossAnOddMaskedTail() {
        val dir=Files.createTempDirectory("hdr").toFile()
        try {
            val raw=ByteBuffer.allocate(13*7*12).order(ByteOrder.LITTLE_ENDIAN)
            repeat(13*7*3){raw.putFloat((it%19-2)/11f)}
            val sdr=File(dir,"sdr").also{it.writeBytes(raw.array())}
            val hdr=File(dir,"hdr").also{it.writeBytes(raw.array())}
            val mask=BooleanArray(13*7){it%5!=1}
            val single=File(dir,"one.jpg")
            val dual=File(dir,"two.jpg")
            for(color in OutputColorSpace.entries) {
                val rows=mutableListOf<Int>()
                val a=UltraHdrJpeg.encodeGainMap(sdr,sdr,13,7,color,single,{},.75f,false,mask){rows.add(it)}
                val b=UltraHdrJpeg.encodeGainMap(sdr,hdr,13,7,color,dual,{},.75f,false,mask){}
                assertEquals((1..7).toList(),rows)
                assertEquals(a,b)
                assertArrayEquals(single.readBytes(),dual.readBytes())
            }
        } finally {dir.deleteRecursively()}
    }

    @Test fun liveStagingOnFailedEncodeKeepsPreviousCleanAssetAndRemovesScratch() {
        val dir=Files.createTempDirectory("live").toFile()
        try {
            val job=ExportJob(ExportJobStore.newId(),1L,EditorState(),20,10,ExportFormat.PNG,95,liveEffect="LIGHT_TABLE")
            val old=File(dir,"clean-result.image").also{it.writeText("old")}
            val attempt=runCatching {
                CleanResultStore.encodePng(dir,job,EmptyCoroutineContext){out->
                    out.write(ByteArray(8193))
                    throw java.io.IOException("injected")
                }
            }
            assertTrue(attempt.exceptionOrNull() is java.io.IOException)
            assertFalse(File(dir,"clean-encode.part").exists())
            assertEquals("old",old.readText())
        } finally {dir.deleteRecursively()}
    }

    @Test fun removeInterruptedGpuWritesPreservingCompletedAndFutureVersions() {
        val dir=Files.createTempDirectory("checkpoint").toFile()
        try {
            for(version in 7..11) {
                val gpu=File(dir,"checkpoint/gpu-v41-approx-filmlog-ae-v$version")
                val files=listOf("staging-output.tmp","pending/0.bin","stage-6/0.bin").map{File(gpu,it)}
                files.forEach{it.parentFile!!.mkdirs();it.writeText("plane")}
                if(version in 9..10)File(gpu,"manifest.json").writeText("{}")
                ExportAttemptFiles.clear(dir)
                assertEquals(version==11,files[0].exists())
                assertEquals(version==11,files[1].exists())
                assertEquals(version>=9,files[2].exists())
            }
        } finally {dir.deleteRecursively()}
    }

    private fun referenceCode(color: OutputColorSpace, value: Float): Int {
        val v = value.toDouble().coerceIn(0.0,1.0)
        val encoded = if(color==OutputColorSpace.ADOBE_RGB) v.pow(256.0/563.0)
            else if(v<=0.0031308) 12.92*v else 1.055*v.pow(1.0/2.4)-0.055
        return (encoded*255.0).roundToInt().coerceIn(0,255)
    }

    @Test fun displayAndPngTransfersMatchIndependentScalarAtEveryByteBoundary() {
        for(color in OutputColorSpace.entries) {
            fun compare(v: Float) {
                val expected=referenceCode(color,v)
                assertEquals(expected,color.encode8(v))
                if(color!=OutputColorSpace.ADOBE_RGB) assertEquals(expected,LinearRgb.toSrgb8(v))
            }
            // Find transition inputs independently by binary searching f32 bits.
            for(level in 1..255) {
                var low=0
                var high=1f.toRawBits()
                while(low+1<high) {
                    val mid=low+(high-low)/2
                    if(referenceCode(color,Float.fromBits(mid))>=level)high=mid else low=mid
                }
                for(bits in low-2..high+2) compare(Float.fromBits(bits))
            }
            for (bits in (103 shl 23)..1f.toRawBits() step (1 shl 15)) {
                compare(Float.fromBits(bits-1));compare(Float.fromBits(bits))
            }
            for(v in listOf(Float.MIN_VALUE, -0f,0f,-3f,0.0031308f,1f,5f,Float.MAX_VALUE)) compare(v)
            for(v in listOf(Float.NaN,Float.NEGATIVE_INFINITY,Float.POSITIVE_INFINITY))
                assertThrows(java.io.IOException::class.java){color.encode8(v)}
        }
    }

    @Test fun pngOddRowsCrossBulkTransferBoundaryWithoutChangingAnyPixel() {
        val width=687
        val height=5
        val floats=FloatArray(width*height*3) { ((it*1907)%1201-103)/1000f }
        val raw=ByteBuffer.allocate(floats.size*4).order(ByteOrder.LITTLE_ENDIAN)
        raw.asFloatBuffer().put(floats)
        val encoded=ByteArrayOutputStream()
        LinearRgbPng.encode(raw.array().inputStream(),width,height,encoded)
        val input=DataInputStream(encoded.toByteArray().inputStream())
        input.readLong()
        val compressed=ByteArrayOutputStream()
        while(input.available()>0) {
            val count=input.readInt()
            val name=input.readInt()
            val bytes=ByteArray(count).also{input.readFully(it)}
            if(name==0x49444154)compressed.write(bytes)
            input.readInt()
        }
        InflaterInputStream(compressed.toByteArray().inputStream()).use { decoded ->
            repeat(height) { y->
                assertEquals(0,decoded.read())
                repeat(width*3){x->
                    assertEquals(referenceCode(OutputColorSpace.SRGB,floats[y*width*3+x]),decoded.read())
                }
            }
            assertEquals(-1,decoded.read())
        }
    }

    @Test fun onlyAnExactActiveCacheKeyMayAcquireEarlierResults() {
        val dir=Files.createTempDirectory("presentation-hint").toFile()
        try {
            val base=ExportJob(ExportJobStore.newId(),1L,EditorState(),20,10,ExportFormat.PNG,95)
            val metadata=dev.filmroom.io.PhotoMetadata.unavailable()
            fun tag(job:ExportJob)=EncodedExportIdentity.presentation(job,metadata)
            val presentation=tag(base)
            val key=presentation.bind("pixels","current")
            val input=File(dir,"pixels").also{it.writeText("payload")}
            val cache=EncodedPayloadCache.get(dir)
            requireNotNull(cache.stage(key,input,"receipt",0L,{Long.MAX_VALUE}){}).commit{}
            assertTrue(cache.mayMatch(tag(base.copy(createdAt=9999L))))
            assertFalse(cache.mayMatch(tag(base.copy(format=ExportFormat.JPEG))))
            assertFalse(cache.mayMatch(tag(base.copy(parameters=EditorState(filmExposure=0.75f)))))
            assertNull(cache.acquire(presentation.bind("changed","current")))
            assertNull(cache.acquire(presentation.bind("pixels","previous")))
            requireNotNull(cache.acquire(key)).close()
        } finally { dir.deleteRecursively() }
    }
}
