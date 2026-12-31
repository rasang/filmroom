package dev.filmroom.export

import dev.filmroom.diagnostics.ExportStageTime
import dev.filmroom.diagnostics.SafeInfo
import dev.filmroom.engine.ExportDisplayProgress
import dev.filmroom.io.ExportFormat
import dev.filmroom.model.EditorState
import dev.filmroom.model.CompositionTransform
import dev.filmroom.border.FinalImageRows
import dev.filmroom.border.FinalImageSampling
import dev.filmroom.io.UltraHdrJpeg
import dev.filmroom.io.OutputColorSpace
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
        assertTrue(ExportAttemptTiming(0L){t}.finish(false).exportStageTimes.isEmpty())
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
}
