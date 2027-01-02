package dev.filmroom.io

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.filmroom.codec.PhotoCodecs
import dev.filmroom.engine.NativeMemorySnapshot
import dev.filmroom.export.ExportJobState
import dev.filmroom.export.ExportQueue
import dev.filmroom.model.EditorState
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowStatFs

/** Real container + production lifecycle/queue, explicit substitute HEVC pixels. No device claim. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HeicRepositoryHostTest {
    private val app=ApplicationProvider.getApplicationContext<Application>()
    private val memory={NativeMemorySnapshot(8L*1024*1024*1024,128L*1024*1024,false)}
    private fun fixture(name:String="corners-sdr8.heic")=listOf(File("src/androidTest/assets/heic/$name"),File("app/src/androidTest/assets/heic/$name")).first{it.isFile}.readBytes()
    private class Backend:HeicBackend {
        var calls=0;var closed=false;var fail=false
        var seenFile:File?=null;var seenBytes:ByteArray?=null;var seenInfo:HeicContainer.Info?=null
        override fun supported()=true
        override fun decode(file:File,info:HeicContainer.Info,job:CoroutineContext):HeicPixels {
            calls++;seenFile=file;seenBytes=file.readBytes();seenInfo=info
            return object:HeicPixels{
                override val width=info.displayWidth;override val height=info.displayHeight
                override fun readRow(y:Int,argb:IntArray){if(fail)throw IOException("injected failure");for(x in argb.indices)argb[x]=0xff000000.toInt() or ((x*2) shl 16) or (y*3)}
                override fun close(){closed=true}
            }
        }
    }
    private fun setup(backend:Backend,bytes:ByteArray=fixture()):Pair<PhotoRepository,Uri>{
        val uri=Uri.parse("content://dev.filmroom.heic-test/${System.nanoTime()}")
        shadowOf(app.contentResolver).registerInputStream(uri,ByteArrayInputStream(bytes))
        val repo=PhotoRepository(app,PhotoCodecs(app.cacheDir),HeicImport(memory,backend))
        return repo to uri
    }
    @Test fun verifiedHeicSessionRebuildsMissingAndTruncatedSpoolsWithoutOverwritingTheOldFile()=runBlocking {
        for (missing in listOf(true,false)) {
            val backend=Backend();val(repo,uri)=setup(backend)
            val loaded=repo.import(uri)
            val source=loaded.source
            val old=checkNotNull(source.linearFile)
            val baseline=old.readBytes()
            val keys=mapOf("source" to source.cacheKey,"rawSource" to old.name)
            val snapshot=dev.filmroom.BatchSessionStore.Snapshot(keys,source.cacheKey,"test")
            try {
                if (missing) assertTrue(old.delete()) else old.writeBytes(byteArrayOf(1,2,3))
                val restored=repo.reopenSession(snapshot,snapshot.photos.single(),128)
                try {
                    assertEquals(2,backend.calls)
                    assertTrue(source.localFile.isFile)
                    assertNotEquals(old,restored.source.linearFile)
                    assertArrayEquals(baseline,requireNotNull(restored.source.linearFile).readBytes())
                    if (missing) assertFalse(old.exists()) else assertArrayEquals(byteArrayOf(1,2,3),old.readBytes())
                } finally {restored.preview.recycle();repo.discard(restored.source)}
            } finally {loaded.preview.recycle();repo.discard(source)}
        }
    }
    @Test fun sourceColorMustBeSrgbBeforeRequestingSrgbOutput(){
        HeicColorPolicy.requireSource(android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB))
        for(color in listOf(null,
            android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.DISPLAY_P3),
            android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.BT2020),
            android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.EXTENDED_SRGB))){
            try{HeicColorPolicy.requireSource(color);fail("Unverified input color must not be relabeled by output request")}
            catch(e:PhotoException){assertEquals(PhotoException.Reason.UNSUPPORTED,e.reason)}
        }
    }
    @Test fun verifiedP3SourceMustMatchProfileBeforeActualSrgbConversion(){
        val p3=android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.DISPLAY_P3)
        val srgb=android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)
        HeicColorPolicy.requireSource(p3,HeicIccProfile.ColorIdentity.DISPLAY_P3)
        HeicColorPolicy.requireSource(srgb,HeicIccProfile.ColorIdentity.SRGB)
        for((source,expected) in listOf(p3 to HeicIccProfile.ColorIdentity.SRGB,srgb to HeicIccProfile.ColorIdentity.DISPLAY_P3)){
            try{HeicColorPolicy.requireSource(source,expected);fail("Wrong source profile must not pass via target sRGB")}
            catch(e:PhotoException){assertEquals(PhotoException.Reason.UNSUPPORTED,e.reason)}
        }
        val converted=android.graphics.ColorSpace.connect(p3,srgb).transform(floatArrayOf(.75f,.25f,.3f))
        assertTrue("P3 must be numerically converted, not relabeled",kotlin.math.abs(converted[0]-.75f)>.01f)
    }
    @Test fun p3ToSrgbConnectorMatchesIndependentLittleCmsReference(){
        val root=listOf(File("src/androidTest/assets/heic"),File("app/src/androidTest/assets/heic")).first{it.isDirectory}
        val reference=org.json.JSONObject(File(root,"icc-p3-srgb-reference.json").readText())
        val p3=android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.DISPLAY_P3)
        val srgb=android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)
        val connector=android.graphics.ColorSpace.connect(p3,srgb,android.graphics.ColorSpace.RenderIntent.RELATIVE)
        val samples=reference.getJSONArray("samples")
        repeat(samples.length()){i->
            val sample=samples.getJSONObject(i);val input=sample.getJSONArray("p3_encoded");val expected=sample.getJSONArray("srgb_encoded")
            val actual=connector.transform(FloatArray(3){input.getDouble(it).toFloat()})
            repeat(3){c->assertEquals("Independent LCMS sample $i channel $c",expected.getDouble(c),actual[c].toDouble(),reference.getDouble("float_tolerance"))}
        }
    }
    @Test fun importRestoreAndOriginalSpoolShareOneFullSizeSdrSourceWithoutRawMislabel()=runBlocking {
        val backend=Backend();val(repo,uri)=setup(backend)
        val loaded=repo.import(uri,48)
        val output=File(app.cacheDir,"heic-original-${System.nanoTime()}.rgb")
        val sized=File(app.cacheDir,"heic-sized-${System.nanoTime()}.rgb")
        try{
            assertEquals("image/heif",loaded.source.mimeType)
            assertEquals(96,loaded.source.originalWidth);assertEquals(64,loaded.source.originalHeight)
            assertEquals(48,loaded.preview.width);assertEquals(32,loaded.preview.height)
            assertTrue(loaded.source.rawCacheKey!!.startsWith("heic-source-"))
            assertArrayEquals(fixture(),loaded.source.localFile.readBytes())
            val canonical=checkNotNull(loaded.source.linearFile)
            assertEquals(96L*64*12,canonical.length());assertTrue(backend.closed)
            val restored=repo.reopen(loaded.source.cacheKey,previewMaxEdge=48,rawCacheKey=loaded.source.rawCacheKey)
            try{
                assertEquals("image/heif",restored.source.mimeType)
                assertEquals(loaded.source.developmentWarning,restored.source.developmentWarning)
                assertTrue(loaded.preview.sameAs(restored.preview));assertEquals(1,backend.calls)
            }finally{restored.preview.recycle()}
            val dimensions=repo.spoolOriginal(loaded.source,output)
            assertEquals(PhotoLimits.Dimensions(96,64),dimensions)
            assertArrayEquals(canonical.readBytes(),output.readBytes())
            repo.spoolSized(loaded.source,sized,48)
            val sizedPreview=LinearSpool.preview(sized,48,32,48,coroutineContext)
            try{assertTrue(loaded.preview.sameAs(sizedPreview))}finally{sizedPreview.recycle()}
            assertEquals(1,backend.calls)
        }finally{output.delete();sized.delete();loaded.preview.recycle();repo.discard(loaded.source)}
    }
    @Test fun p3IccImportAndRestoreKeepExplicitColorConversionNotice()=runBlocking {
        val backend=Backend();val(repo,uri)=setup(backend,fixture("corners-grid-icc-p3-tiles.heic"));val loaded=repo.import(uri)
        try{
            assertEquals("image/heif",loaded.source.mimeType)
            assertTrue(loaded.source.developmentWarning!!.contains("Display P3"))
            assertTrue(loaded.source.developmentWarning!!.contains("转换"))
            val restored=repo.reopen(loaded.source.cacheKey,rawCacheKey=loaded.source.rawCacheKey)
            try{assertEquals(loaded.source.developmentWarning,restored.source.developmentWarning);assertEquals(1,backend.calls)}
            finally{restored.preview.recycle()}
        }finally{loaded.preview.recycle();repo.discard(loaded.source)}
    }
    @Test fun failedDecodeCleansBothCopiedOriginalAndPartialSource()=runBlocking {
        val dir=File(app.cacheDir,"photo-sources");val before=dir.listFiles().orEmpty().map{it.name}.toSet()
        val backend=Backend().apply{fail=true};val(repo,uri)=setup(backend)
        try{repo.import(uri);fail()}catch(_:PhotoException){}
        assertTrue(backend.closed);assertEquals(before,dir.listFiles().orEmpty().map{it.name}.toSet())
    }
    @Test fun unsupportedVariantsNeverReachPixelBackendOrLeaveWorkFiles()=runBlocking {
        val dir=File(app.cacheDir,"photo-sources");val before=dir.listFiles().orEmpty().map{it.name}.toSet()
        for(name in listOf("corners-main10.heic","corners-mirror.heic")){
            val backend=Backend();val(repo,uri)=setup(backend,fixture(name))
            try{repo.import(uri);fail()}catch(e:PhotoException){assertEquals(PhotoException.Reason.UNSUPPORTED,e.reason)}
            assertEquals(0,backend.calls)
        }
        assertEquals(before,dir.listFiles().orEmpty().map{it.name}.toSet())
    }
    @Test fun missingRestoreSpoolDoesNotSilentlyDecodeAgainOrDeleteOriginal()=runBlocking {
        val backend=Backend();val(repo,uri)=setup(backend);val photo=repo.import(uri)
        try{
            photo.source.linearFile!!.delete()
            try{repo.reopen(photo.source.cacheKey,rawCacheKey=photo.source.rawCacheKey);fail()}catch(_:PhotoException){}
            assertEquals(1,backend.calls);assertTrue(photo.source.localFile.isFile)
        }finally{photo.preview.recycle();repo.discard(photo.source)}
    }
    @Test fun queueSnapshotsHeicLinearSourceForOriginalAndSizedExports()=runBlocking {
        File(app.filesDir,"export-jobs").deleteRecursively()
        ShadowStatFs.registerStats(app.filesDir.path,4096,1_000_000,1_000_000)
        val backend=Backend();val(repo,uri)=setup(backend);val photo=repo.import(uri)
        val canonical=photo.source.linearFile!!.readBytes();val queue=ExportQueue(app)
        val original=queue.enqueue(photo.source,EditorState(),ExportFormat.PNG,null,95)
        val sized=queue.enqueue(photo.source,EditorState(),ExportFormat.JPEG,48,95)
        photo.preview.recycle();repo.discard(photo.source)
        try{
            assertEquals("LINEAR",original.inputKind);assertEquals("LINEAR_SOURCE",sized.inputKind)
            assertArrayEquals(canonical,File(queue.store.directory(original.id),"input.rgb").readBytes())
            assertArrayEquals(canonical,File(queue.store.directory(sized.id),"source.rgb").readBytes())
            assertEquals(96,original.width);assertEquals(48,sized.width)
            assertEquals(1,backend.calls)
        }finally{queue.cancel(original.id);queue.cancel(sized.id)}
        assertEquals(ExportJobState.CANCELLED,queue.store.get(original.id)!!.state)
    }
    @Test fun toneMapImportUsesSdrViewAndRestoreUsesRetainedSpool()=runBlocking {
        val bytes=HeicPrimaryInputTest().sample(grid=true,method=1)
        val backend=Backend();val(repo,uri)=setup(backend,bytes);val photo=repo.import(uri,48)
        try {
            assertEquals(96,photo.source.originalWidth);assertEquals(64,photo.source.originalHeight)
            assertArrayEquals(bytes,photo.source.localFile.readBytes())
            val view=checkNotNull(backend.seenFile);assertNotEquals(photo.source.localFile,view)
            assertTrue(view.name.startsWith("heic-primary-"));assertFalse(view.exists())
            assertFalse(checkNotNull(backend.seenBytes).toString(Charsets.ISO_8859_1).contains("tmap"))
            val restored=repo.reopen(photo.source.cacheKey,previewMaxEdge=48,rawCacheKey=photo.source.rawCacheKey)
            try {assertEquals(1,backend.calls);assertEquals(48,restored.preview.width)}finally{restored.preview.recycle()}
            assertTrue(photo.source.localFile.parentFile!!.listFiles()!!.none{it.name.startsWith("heic-primary-")})
        }finally{photo.preview.recycle();repo.discard(photo.source)}
    }
    @Test fun failedToneMapDecodeRemovesTemporaryViewAndPartialSpool()=runBlocking {
        val backend=Backend().apply{fail=true};val(repo,uri)=setup(backend,HeicPrimaryInputTest().sample())
        try {repo.import(uri);fail("Injected pixel failure")}catch(_:PhotoException){}
        assertEquals(1,backend.calls);assertTrue(backend.closed);assertFalse(checkNotNull(backend.seenFile).exists())
        assertTrue(File(app.cacheDir,"photo-sources").listFiles()!!.none{it.name.startsWith("heic-primary-")})
    }

    /** Production import lifecycle with explicitly substituted pixels, not an Android HEVC test. */
    @Test fun appleGainmapImportPassesRotatedAuxFreeViewAndRestoresRetainedSpool()=runBlocking {
        val bytes=HeicPrimaryInputTest().appleSample(grid=true,method=1)
        val backend=Backend();val(repo,uri)=setup(backend,bytes);val photo=repo.import(uri,48)
        try {
            assertEquals("image/heif",photo.source.mimeType)
            assertEquals(64,photo.source.originalWidth);assertEquals(192,photo.source.originalHeight)
            assertEquals(16,photo.preview.width);assertEquals(48,photo.preview.height)
            assertArrayEquals("Retain the original gainmap-bearing file",bytes,photo.source.localFile.readBytes())
            val info=checkNotNull(backend.seenInfo)
            assertEquals(90,info.rotationDegreesClockwise)
            assertEquals(192,info.encodedWidth);assertEquals(64,info.encodedHeight)
            val view=checkNotNull(backend.seenFile);assertNotEquals(photo.source.localFile,view)
            assertTrue(view.name.startsWith("heic-primary-"));assertFalse("Temporary view must be closed after decode",view.exists())
            val viewText=checkNotNull(backend.seenBytes).toString(Charsets.ISO_8859_1)
            assertFalse(viewText.contains("auxC"));assertFalse(viewText.contains("auxl"))
            assertFalse(viewText.contains("hdrgainmap"));assertTrue(viewText.contains("irot"))
            val spool=checkNotNull(photo.source.linearFile)
            assertEquals(64L*192*12,spool.length());val originalSpool=spool.readBytes()
            val restored=repo.reopen(photo.source.cacheKey,previewMaxEdge=48,rawCacheKey=photo.source.rawCacheKey)
            try {
                assertEquals("Restore must not decode an original or view again",1,backend.calls)
                assertTrue(photo.preview.sameAs(restored.preview))
                assertArrayEquals(originalSpool,checkNotNull(restored.source.linearFile).readBytes())
                assertEquals(photo.source.developmentWarning,restored.source.developmentWarning)
            }finally{restored.preview.recycle()}
            assertArrayEquals(bytes,photo.source.localFile.readBytes())
            assertTrue(photo.source.localFile.parentFile!!.listFiles()!!.none{it.name.startsWith("heic-primary-")})
            assertTrue(backend.closed)
        }finally{photo.preview.recycle();repo.discard(photo.source)}
    }
    @Test fun failedAppleGainmapSubstituteDecodeRemovesViewOriginalAndPartialSpool()=runBlocking {
        val dir=File(app.cacheDir,"photo-sources");val before=dir.listFiles().orEmpty().map{it.name}.toSet()
        val backend=Backend().apply{fail=true}
        val(repo,uri)=setup(backend,HeicPrimaryInputTest().appleSample())
        try{repo.import(uri);fail("Injected substitute pixel failure")}catch(_:PhotoException){}
        assertEquals(1,backend.calls);assertTrue(backend.closed)
        assertFalse(checkNotNull(backend.seenFile).exists())
        assertFalse(checkNotNull(backend.seenBytes).toString(Charsets.ISO_8859_1).contains("auxl"))
        assertEquals("No copied original, temporary view or partial spool leaks",before,dir.listFiles().orEmpty().map{it.name}.toSet())
    }

}
