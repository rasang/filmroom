package dev.filmroom.engine

import dev.filmroom.PreviewExperiment
import dev.filmroom.TrialArm
import dev.filmroom.TrialStats
import dev.filmroom.io.PhotoSource
import dev.filmroom.io.DetailSourceFactory
import dev.filmroom.diagnostics.DetailAttemptKind
import dev.filmroom.diagnostics.DetailNativeMetric
import dev.filmroom.diagnostics.DetailTiming
import dev.filmroom.diagnostics.DetailTimingSnapshot
import dev.filmroom.model.EditorState
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/** Opt-in isolated JVM: actual Kotlin adapter -> actual owned JNI -> original scientific pipeline. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],manifest=Config.NONE)
class RealOwnedDetailHostTest {
    @Test fun actualOriginalGridJniBuildViewportAndRetirement()=runBlocking {
        assumeTrue(System.getenv("FILMROOM_HOST_JNI_DIR")!=null && System.getenv("FILMROOM_REQUIRE_DETAIL_GPU")=="1")
        val data=System.getenv("FILMROOM_DETAIL_DATA") ?: error("FILMROOM_DETAIL_DATA required")
        val root=Files.createTempDirectory("real-original-detail").toFile().canonicalFile
        try {
            val dataDir=File(root,"files/engine-data")
            File(data).copyRecursively(dataDir)
            File(dataDir,".prepared-v2").writeText("test-assets")
            val files=File(root,"cache/photo-sources").apply{mkdirs()}
            val original=File(files,"original.dng").apply{writeText("immutable original marker")}
            val linear=File(files,"raw-source-${java.util.UUID.randomUUID()}.rgb")
            val w=4032
            val h=3024
            // A sparse 12MP input, with a non-uniform patch crossing both tile axes.
            java.io.RandomAccessFile(linear,"rw").use {file->
                file.setLength(w.toLong()*h*12)
                val row=ByteBuffer.allocate(128*12).order(ByteOrder.LITTLE_ENDIAN)
                repeat(128){i->row.putFloat(.1f+i/256f);row.putFloat(.18f);row.putFloat(.4f)}
                for(y in 960 until 1088){
                    file.seek((y.toLong()*w+960)*12)
                    file.write(row.array())
                }
            }
            val photo=PhotoSource(original,"source.dng","image/x-adobe-dng",w,h,original.length(),linearFile=linear)
            val memory={NativeMemorySnapshot(6L*1024*1024*1024,0,false,8L*1024*1024*1024)}
            val provider=OwnedDetailProvider(root,NativeDetailBridge,memory)
            val parameters=EditorState(autoExposure=true,brightness=.25f)
            PreviewMetering.resolve(photo,root,parameters.metering,memory)
            val core=DetailRect(982,987,91,81)
            val session=provider.open(photo,parameters,preferRegion=true,initialRegion=core,originalGrid=true)
            try {
                assertEquals(w,session.key.width)
                assertEquals(h,session.key.height)
                assertTrue(File(root,"cache/detail-preview/sources").listFiles().orEmpty().isEmpty())
                val tile=session.region(core){false}
                assertEquals("wgpu",tile.actualBackend)
                assertFalse(tile.cpuFallback)
                assertEquals(DetailRect(981,986,93,83),tile.sample)
                assertEquals(93,tile.bitmap.width)
                assertEquals(83,tile.bitmap.height)
                tile.bitmap.recycle()
            } finally {session.close();session.awaitRetired()}
            assertTrue(linear.isFile)
            assertTrue(original.isFile)
        } finally {root.deleteRecursively()}
        Unit
    }

    @Test fun actualOriginalReuseSurvivesSessionAndRetiresWithPhoto()=runBlocking {
        assumeTrue(System.getenv("FILMROOM_HOST_JNI_DIR")!=null && System.getenv("FILMROOM_REQUIRE_DETAIL_GPU")=="1")
        val data=System.getenv("FILMROOM_DETAIL_DATA") ?: error("FILMROOM_DETAIL_DATA required")
        val root=Files.createTempDirectory("real-original-reuse").toFile().canonicalFile
        try {
            val dataDir=File(root,"files/engine-data")
            File(data).copyRecursively(dataDir)
            val lut="luts/spectral_upsampling/irradiance_xy_tc.npy"
            val file=File(dataDir,lut)
            val digest=DetailSourceFactory.sha256(file,currentCoroutineContext())
            File(dataDir,".prepared-v2").writeText("assets-v2:original-jni\n$lut\t${file.length()}\t$digest\n")
            val files=File(root,"cache/photo-sources").apply{mkdirs()}
            val original=File(files,"original.dng").apply{writeText("immutable original marker")}
            val linear=File(files,"raw-source-${java.util.UUID.randomUUID()}.rgb")
            val w=1601
            val h=259
            val row=ByteBuffer.allocate(w*12).order(ByteOrder.LITTLE_ENDIAN)
            repeat(w){x->row.putFloat(if(x%18==0)2.4f else .08f);row.putFloat(.2f);row.putFloat(.14f)}
            linear.outputStream().use{out->repeat(h){out.write(row.array())}}
            val photo=PhotoSource(original,"source.dng","image/x-adobe-dng",w,h,original.length(),linearFile=linear)
            val memory={NativeMemorySnapshot(6L*1024*1024*1024,0,false,8L*1024*1024*1024)}
            val provider=OwnedDetailProvider(root,NativeDetailBridge,memory)
            val params=EditorState(autoExposure=false,diffusionFilter="black_pro_mist")
            val core=DetailRect(1232,0,369,h)
            val records=mutableListOf<DetailTimingSnapshot>()
            suspend fun render(strength:Float):IntArray {
                val timing=DetailTiming(DetailAttemptKind.OPEN,record={records.add(it)})
                val session=withContext(timing) {
                    provider.open(photo,params.copy(diffusionStrength=strength),preferRegion=true,
                        initialRegion=core,originalGrid=true,preferPatches=true)
                }
                try {
                    val tile=session.region(core){false}
                    try {
                        assertEquals("wgpu",tile.actualBackend)
                        val b=tile.bitmap
                        return IntArray(b.width*b.height).also{b.getPixels(it,0,b.width,0,0,b.width,b.height)}
                    } finally {tile.bitmap.recycle()}
                } finally {session.close();session.awaitRetired()}
            }
            try {
                val cold=render(.54f)
                val hot=render(1.42f)
                assertFalse(cold.contentEquals(hot))
                photo.originalReuse.retire()
                assertArrayEquals(hot,render(1.42f))
                for(metric in listOf(DetailNativeMetric.CAMERA_FIELD_HITS,DetailNativeMetric.SPECTRAL_HITS))
                    assertEquals(listOf(0.0,1.0,0.0),records.map{it.nativeMetrics[metric]})
                if(PreviewExperiment.available) {
                    PreviewExperiment.begin()
                    try {
                        for(arm in TrialArm.entries) {
                            photo.originalReuse.retire()
                            PreviewExperiment.select(arm)
                            assertEquals(arm.bits and 16!=0,PreviewExperiment.scheduling())
                            val pixels=render(.54f)
                            assertEquals(cold.size,pixels.size)
                            assertTrue(pixels.indices.all{(pixels[it] ushr 24)==255 &&
                                TrialStats.delta(pixels[it],cold[it])<=1})
                            val result=records.last()
                            assertEquals(w,result.width)
                            assertEquals(h,result.height)
                            assertEquals(false,result.cpuFallback)
                            assertTrue((result.confirmedSubmits ?: 0L)>0L)
                        }
                    } finally {
                        try {photo.originalReuse.retire()} finally {PreviewExperiment.end()}
                    }
                    assertFalse(PreviewExperiment.running)
                    assertTrue(PreviewExperiment.scheduling())
                }
            } finally {photo.clearLinearPreview()}
        } finally {root.deleteRecursively()}
        Unit
    }

    @Test fun actualOwnedJniBuildTileIdentityAndRetirement()=runBlocking {
        assumeTrue(System.getenv("FILMROOM_HOST_JNI_DIR")!=null)
        val data=System.getenv("FILMROOM_DETAIL_DATA") ?: error("FILMROOM_DETAIL_DATA required")
        val root=Files.createTempDirectory("real-owned-detail").toFile().canonicalFile
        try {
            File(data).copyRecursively(File(root,"files/engine-data"))
            val original=File(root,"original.dng").apply{writeText("immutable original marker")}
            val linear=File(root,"source.f32le")
            val b=ByteBuffer.allocate(32*24*12).order(ByteOrder.LITTLE_ENDIAN)
            repeat(32*24){i->b.putFloat(if(i==0)-0.05f else 0.1f+(i%32)/64f);b.putFloat(0.3f);b.putFloat(if(i==1)2f else 0.2f)}
            linear.writeBytes(b.array())
            val photo=PhotoSource(original,"source.dng","image/x-adobe-dng",32,24,original.length(),linearFile=linear)
            val provider=OwnedDetailProvider(root,NativeDetailBridge,{NativeMemorySnapshot(8L*1024*1024*1024,0,false)})
            val parameters=EditorState(grain=0f,halation=0f,scatterAmount=0f,dirAmount=0f,grainBlur=0f,grainDyeCloud=0f)
            val session=provider.open(photo,parameters,preferRegion=true)
            try {
                val tile=session.tile(0,0)
                assertEquals(DetailRect(0,0,32,24),tile.core);assertEquals(tile.core,tile.sample)
                assertEquals(session.key,tile.key)
                if(System.getenv("FILMROOM_REQUIRE_DETAIL_GPU")=="1") {
                    assertEquals("wgpu",tile.actualBackend);assertFalse(tile.cpuFallback)
                    assertEquals("ApproximateSameWorkingGrid",tile.quality)
                } else {
                    assertTrue(tile.actualBackend in setOf("cpu","wgpu"))
                    assertEquals(tile.actualBackend=="cpu",tile.cpuFallback)
                }
                assertTrue(tile.backendReason.isNotBlank())
                assertEquals(32,tile.bitmap.width);assertEquals(24,tile.bitmap.height)
                val region=session.region(DetailRect(5,6,10,8)){false}
                assertEquals(DetailRect(4,5,12,10),region.sample)
                for(y in 0 until region.sample.height)for(x in 0 until region.sample.width)
                    assertEquals(tile.bitmap.getPixel(x+4,y+5),region.bitmap.getPixel(x,y))
                region.bitmap.recycle();tile.bitmap.recycle()
            } finally {
                session.close()
                // A successful working grid is retained by the photo, not the session.
                // Retire both owners before asserting that no leased file survives.
                photo.clearLinearPreview()
                withTimeout(5000){session.awaitRetired();photo.detailGridCache.awaitRetirements()}
            }
            assertTrue(File(root,"cache/detail-preview/sources").listFiles().orEmpty().isEmpty())
            assertTrue(original.exists());assertTrue(linear.exists())
            assertTrue(File(root,"cache/detail-preview/sessions").listFiles().orEmpty().isEmpty())
        }finally{root.deleteRecursively()}
    }
}
