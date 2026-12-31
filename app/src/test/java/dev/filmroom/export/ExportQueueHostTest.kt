package dev.filmroom.export

import android.app.Application
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import dev.filmroom.io.*
import dev.filmroom.model.EditorState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import dev.filmroom.engine.*
import dev.filmroom.DownloadsExportHostTest
import android.provider.MediaStore
import org.robolectric.shadows.ShadowContentResolver
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],application=Application::class)
class ExportQueueHostTest {
    private fun job(order:Long)=ExportJob(ExportJobStore.newId(),order,EditorState(),2,2,ExportFormat.PNG,95)
    private fun temp(block:(File)->Unit) {val dir=Files.createTempDirectory("queue-host").toFile();try{block(dir)}finally{dir.deleteRecursively()}}
    @Test fun gpuCompletedBatchDisplaySurvivesQueueRestartWithoutChangingJobGeometry()=temp {dir->
        val work=GpuWorkProgress(phase=dev.filmroom.diagnostics.GpuWorkPhase.GRAIN,
            tileIndex=3,tileTotal=20,batchIndex=7,batchElapsedMs=42.5,completedSubmits=61)
        val a=job(1).copy(state=ExportJobState.RUNNING,progress=ExportDisplayProgress(6,3,20,work,ExportVisualProgress(3,60)))
        ExportJobStore(dir).update(a)
        val recovered=checkNotNull(ExportJobStore(dir).get(a.id))
        assertEquals(ExportJobState.PAUSED,recovered.state)
        assertEquals(a.progress,recovered.progress)
        assertEquals(a.width,recovered.width);assertEquals(a.height,recovered.height)
        assertEquals(a.parameters,recovered.parameters)
    }
    @Test fun fifoAndRetryOrderAreDurable()=temp {dir->
        val store=ExportJobStore(dir);val b=job(2);val a=job(1)
        store.update(b);store.update(a)
        assertEquals(a.id,store.next()!!.id)
        store.change(a.id){it.copy(state=ExportJobState.COMPLETED)}
        assertEquals(b.id,store.next()!!.id)
        val restarted=ExportJobStore(dir)
        assertEquals(ExportJobState.COMPLETED,restarted.get(a.id)!!.state)
        assertEquals(ExportJobState.PAUSED,restarted.get(b.id)!!.state)
        assertNull(restarted.next())
        restarted.change(b.id){it.copy(state=ExportJobState.RETRY)}
        assertEquals(b.id,restarted.next()!!.id)
    }
    @Test fun metadataAndExportInstantSurviveRestartAndLegacyJobsRemainReadable()=temp {dir->
        val store=ExportJobStore(dir)
        val metadata=PhotoMetadata.fromAttributes(mapOf("Make" to "Original Camera","LensModel" to "Original Lens","DateTimeOriginal" to "2001:02:03 04:05:06","OffsetTimeOriginal" to "+05:30")).toJson()
        val a=job(1).copy(photoMetadata=metadata,exportMillis=1780000000123L,metadataWarning="部分元信息未能保留")
        store.update(a)
        val b=job(2);store.update(b)
        val restart=ExportJobStore(dir)
        assertEquals(metadata,restart.get(a.id)!!.photoMetadata)
        assertEquals(1780000000123L,restart.get(a.id)!!.exportMillis)
        assertEquals(a.metadataWarning,restart.get(a.id)!!.metadataWarning)
        assertNull(restart.get(b.id)!!.photoMetadata)
        assertNull(restart.get(b.id)!!.exportMillis)
    }
    @Test fun processRestartNeverAutoRunsInterruptedJobs()=temp {dir->
        val store=ExportJobStore(dir)
        val a=job(1).copy(state=ExportJobState.RUNNING);store.update(a)
        File(store.directory(a.id),"checkpoint").mkdir()
        File(store.directory(a.id),"checkpoint/plane").writeText("durable")
        val restarted=ExportJobStore(dir)
        assertEquals(ExportJobState.PAUSED,restarted.get(a.id)!!.state)
        assertEquals("durable",File(restarted.directory(a.id),"checkpoint/plane").readText())
        assertNull(restarted.next())
    }
    @Test fun failedJournalWriteDoesNotPublishInMemoryState()=temp {dir->
        val store=ExportJobStore(dir);val a=job(1);store.update(a)
        val manifest=File(store.directory(a.id),"manifest.json");assertTrue(manifest.delete());assertTrue(manifest.mkdir())
        File(manifest,"block").writeText("block")
        assertThrows(Exception::class.java){store.update(a.copy(state=ExportJobState.COMPLETED))}
        assertEquals(ExportJobState.PENDING,store.get(a.id)!!.state)
    }
    @Test fun rawInputSnapshotOutlivesEditorDeletionAndParameters()=runBlocking {
        val context=ApplicationProvider.getApplicationContext<Application>()
        File(context.filesDir,"export-jobs").deleteRecursively()
        ShadowStatFs.registerStats(context.filesDir.path,4096,1_000_000,1_000_000)
        val encoded=File(context.cacheDir,"capture-source.image").apply{writeText("source")}
        val raw=File(context.cacheDir,"capture-raw.rgb").apply{writeBytes(ByteArray(48){it.toByte()})}
        val source=PhotoSource(encoded,"private","image/dng",2,2,6,linearFile=raw)
        val queue=ExportQueue(context)
        val original=EditorState().copy(filmExposure=1.25f)
        val captured=queue.enqueue(source,original,ExportFormat.PNG,null,93)
        encoded.delete();raw.delete()
        assertArrayEquals(ByteArray(48){it.toByte()},File(queue.store.directory(captured.id),"input.rgb").readBytes())
        assertEquals(original,captured.parameters);assertEquals(93,captured.quality)
        queue.cancel(captured.id)
        assertEquals(ExportJobState.CANCELLED,queue.store.get(captured.id)!!.state)
        assertFalse(File(queue.store.directory(captured.id),"input.rgb").exists())
    }
    @Test fun foregroundTypeMatchesPlatformWithoutWorkManagerQuota() {
        listOf(29,30,31,32,33,34).forEach{assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,ExportService.foregroundType(it))}
        listOf(35,36,37).forEach{assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,ExportService.foregroundType(it))}
    }
    private class Processor(private val nonCooperative:Boolean=false,private val afterRender:(File)->Unit={}):ExportProcessing {
        val started=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();val order=mutableListOf<Float>();var active=0;var peak=0
        val trims=mutableListOf<Long>()
        override fun trimCacheForReserve(bytes:Long){trims+=bytes}
        @Volatile var cancelCalls=0
        override fun cancel(){cancelCalls++;release.complete(Unit)}
        override suspend fun plan(width:Int,height:Int,parameters:EditorState)=NativeExportPlan(width,height,width.toLong()*height*12,width.toLong()*height*12,0,width.toLong()*height*24)
        override suspend fun render(input:File,width:Int,height:Int,parameters:EditorState,workspace:File,onProgress:(EngineProgress)->Unit):File {
            active++;peak=maxOf(peak,active);order+=parameters.filmExposure;started.complete(Unit)
            try {if(nonCooperative)withContext(NonCancellable){release.await()}else release.await();currentCoroutineContext().ensureActive();return File(workspace,"test-output.rgb").apply{input.copyTo(this,overwrite=true);afterRender(workspace)}}finally{active--}
        }
    }
    private fun preparedContext():Application {
        val app=ApplicationProvider.getApplicationContext<Application>();File(app.filesDir,"export-jobs").deleteRecursively()
        ShadowStatFs.registerStats(app.filesDir.path,4096,1_000_000,1_000_000)
        val provider=DownloadsExportHostTest.Provider();provider.attachInfo(app,android.content.pm.ProviderInfo().apply{authority=MediaStore.AUTHORITY;exported=false})
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY,provider)
        app.getSharedPreferences("filmroom-pending-exports",0).edit().clear().commit()
        return app
    }
    private fun source(app:Application):PhotoSource {
        val original=File(app.cacheDir,"queue-source.image").apply{writeText("source")}
        val raw=File(app.cacheDir,"queue-source.rgb").apply{writeBytes(ByteArray(48))}
        return PhotoSource(original,"private","image/dng",2,2,6,linearFile=raw)
    }
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun directLiveFreezesIntentPersistsCleanAndNeverPublishesAnOrdinaryPhoto()=runBlocking {
        val app=preparedContext();val processor=Processor().apply{release.complete(Unit)}
        var published=0
        val fake=object:DirectLiveProcessing {
            override suspend fun recover(context:android.content.Context) {}
            override suspend fun saveClean(context:android.content.Context,dir:File,job:ExportJob,linear:File,onProgress:(Long,Long)->Unit)=DirectLiveExport.saveClean(context,dir,job,linear,onProgress)
            override suspend fun publish(context:android.content.Context,job:ExportJob,onProgress:(Float)->Unit,onPrepared:(List<android.net.Uri>,List<String>)->Unit,onCommitted:(dev.filmroom.livephoto.ConversionResult,dev.filmroom.effects.EffectExportSize)->Unit) {
                assertEquals("LIGHT_TABLE",job.liveEffect)
                assertEquals(1.25f,job.parameters.filmExposure)
                assertEquals(dev.filmroom.effects.EffectExportQuality.P1920,job.liveExportQuality)
                assertNotNull(CleanResultStore.resolve(context,job))
                // No ordinary output existed before entering the Live publisher.
                assertNull(job.mediaUri)
                published++
                onPrepared(listOf(android.net.Uri.parse("content://media/external/images/media/501")),listOf("Filmroom_01234567890123456789012345678901_MP.jpg"))
                onProgress(1f)
            }
        }
        val queue=ExportQueue(app,processor,liveProcessing=fake)
        val item=queue.enqueue(source(app),EditorState().copy(filmExposure=1.25f),ExportFormat.PNG,null,100,
            liveEffect=dev.filmroom.effects.EffectKind.LIGHT_TABLE,liveExportQuality=dev.filmroom.effects.EffectExportQuality.P1920)
        val reloaded=ExportJobStore(File(app.filesDir,"export-jobs")).get(item.id)!!
        assertEquals("LIGHT_TABLE",reloaded.liveEffect)
        assertEquals(dev.filmroom.effects.EffectExportQuality.P1920,reloaded.liveExportQuality)
        queue.runPending{}
        val done=queue.store.get(item.id)!!
        assertEquals(ExportJobState.COMPLETED,done.state);assertEquals(1,published)
        assertEquals("content://media/external/images/media/501",done.mediaUri)
        assertNotNull(CleanResultStore.resolve(app,done))
        assertNotNull(CleanResultStore.resolve(app,ExportJobStore(File(app.filesDir,"export-jobs")).get(item.id)!!))
        queue.retry(item.id);queue.runPending{};assertEquals(1,published)
    }
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun directLivePublicationFailureDoesNotReportSavedPhoto()=runBlocking {
        val app=preparedContext();val processor=Processor().apply{release.complete(Unit)}
        val fake=object:DirectLiveProcessing {
            override suspend fun recover(context:android.content.Context) {}
            override suspend fun saveClean(context:android.content.Context,dir:File,job:ExportJob,linear:File,onProgress:(Long,Long)->Unit)=DirectLiveExport.saveClean(context,dir,job,linear,onProgress)
            override suspend fun publish(context:android.content.Context,job:ExportJob,onProgress:(Float)->Unit,onPrepared:(List<android.net.Uri>,List<String>)->Unit,onCommitted:(dev.filmroom.livephoto.ConversionResult,dev.filmroom.effects.EffectExportSize)->Unit) { error("codec failed") }
        }
        val queue=ExportQueue(app,processor,liveProcessing=fake)
        val item=queue.enqueue(source(app),EditorState(),ExportFormat.PNG,null,100,liveEffect=dev.filmroom.effects.EffectKind.OPTICAL_LEAK)
        queue.runPending{}
        val failed=queue.store.get(item.id)!!
        assertEquals(ExportJobState.FAILED,failed.state);assertNull(failed.mediaUri)
        assertNotNull(CleanResultStore.resolve(app,failed))
        queue.cancel(item.id)
        assertNull(CleanResultStore.resolve(app,queue.store.get(item.id)!!))
    }
    private class CancelledLivePublisher(private val partial:Boolean,private val cancelAfterPublish:Boolean=true):DirectLiveProcessing {
        var calls=0
        var beforeCancel:()->Unit={}
        override suspend fun recover(context:android.content.Context) {}
        override suspend fun saveClean(context:android.content.Context,dir:File,job:ExportJob,linear:File,onProgress:(Long,Long)->Unit)=DirectLiveExport.saveClean(context,dir,job,linear,onProgress)
        override suspend fun publish(context:android.content.Context,job:ExportJob,onProgress:(Float)->Unit,onPrepared:(List<android.net.Uri>,List<String>)->Unit,onCommitted:(dev.filmroom.livephoto.ConversionResult,dev.filmroom.effects.EffectExportSize)->Unit) {
            calls++
            val names=listOf("Filmroom_01234567890123456789012345678901_MP.jpg","Filmroom_01234567890123456789012345678901_MP.mp4")
            val uris=names.mapIndexed { index,name ->
                requireNotNull(context.contentResolver.insert(if(index==0)MediaStore.Images.Media.EXTERNAL_CONTENT_URI else MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    android.content.ContentValues().apply{put(MediaStore.MediaColumns.IS_PENDING,0);put(MediaStore.MediaColumns.DISPLAY_NAME,name)}))
            }
            onPrepared(uris,names)
            if(partial)context.contentResolver.delete(uris.last(),null,null)
            beforeCancel()
            if(cancelAfterPublish)throw CancellationException("after publication")
        }
    }
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun cancellationAfterDurableLivePairKeepsSuccessAndCleanStill()=runBlocking {
        val app=preparedContext();val fake=CancelledLivePublisher(false)
        val queue=ExportQueue(app,Processor().apply{release.complete(Unit)},liveProcessing=fake)
        val item=queue.enqueue(source(app),EditorState(),ExportFormat.PNG,null,100,liveEffect=dev.filmroom.effects.EffectKind.LIGHT_TABLE)
        fake.beforeCancel={queue.store.change(item.id){it.copy(state=ExportJobState.CANCELLED)}}
        queue.runPending{}
        val done=queue.store.get(item.id)!!
        assertEquals(ExportJobState.COMPLETED,done.state);assertEquals(2,done.livePublishedUris.size)
        assertNotNull(CleanResultStore.resolve(app,done));queue.retry(item.id);queue.runPending{};assertEquals(1,fake.calls)
    }
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun partialLivePairIsNotSuccessAndCannotRetryIntoDuplicate()=runBlocking {
        val app=preparedContext();val fake=CancelledLivePublisher(true)
        val queue=ExportQueue(app,Processor().apply{release.complete(Unit)},liveProcessing=fake)
        val item=queue.enqueue(source(app),EditorState(),ExportFormat.PNG,null,100,liveEffect=dev.filmroom.effects.EffectKind.LIGHT_TABLE)
        queue.runPending{}
        val stopped=queue.store.get(item.id)!!
        assertEquals(ExportJobState.PAUSED,stopped.state);assertEquals(ExportJobFailure.RECOVERY_INVALID,stopped.failure)
        assertFalse(stopped.canRetry);assertNotNull(CleanResultStore.resolve(app,stopped))
        queue.retry(item.id);queue.runPending{};assertEquals(1,fake.calls)
    }
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun cancellationDuringFinalThumbnailCannotDeleteCommittedLiveCleanStill()=runBlocking {
        val app=preparedContext();val fake=CancelledLivePublisher(false,false)
        lateinit var queue:ExportQueue
        var thumbnailCalls=0
        var stateAtThumbnail:ExportJobState?=null
        var cancelReturned=false
        queue=ExportQueue(app,Processor().apply{release.complete(Unit)},liveProcessing=fake,finalThumbnailWriter={_,dir->
            thumbnailCalls++
            stateAtThumbnail=queue.store.get(dir.name)!!.state
            runBlocking{queue.cancel(dir.name)}
            cancelReturned=true
        })
        val item=queue.enqueue(source(app),EditorState(),ExportFormat.PNG,null,100,liveEffect=dev.filmroom.effects.EffectKind.LIGHT_TABLE)
        queue.runPending{}
        assertEquals(1,thumbnailCalls)
        assertEquals(ExportJobState.COMPLETED,stateAtThumbnail)
        assertTrue(cancelReturned)
        val done=queue.store.get(item.id)!!
        assertEquals(ExportJobState.COMPLETED,done.state)
        assertNotNull(CleanResultStore.resolve(app,done))
        assertNotNull(CleanResultStore.resolve(app,ExportJobStore(File(app.filesDir,"export-jobs")).get(item.id)!!))
    }
    @Test fun linearSourceMetadataSurvivesDeletionRestartAndRetry()=runBlocking {
        val app=preparedContext();val original=source(app)
        val metadata=PhotoMetadata.fromAttributes(mapOf("Make" to "RAW camera","LensModel" to "Lens","DateTimeOriginal" to "2001:02:03 04:05:06","OffsetTimeOriginal" to "+05:30","GPSLatitude" to "30/1,20/1,1/2"))
        val photo=PhotoSource(original.localFile,"private","image/dng",2,2,6,linearFile=original.linearFile,photoMetadata=metadata)
        val queue=ExportQueue(app,Processor());val item=queue.enqueue(photo,EditorState(),ExportFormat.PNG,null,95)
        photo.localFile.delete();photo.linearFile!!.delete()
        queue.store.change(item.id){it.copy(state=ExportJobState.FAILED,exportMillis=1780000000123L,metadataWarning="previous injection failed")}
        val processor=Processor().apply{release.complete(Unit)}
        val restarted=ExportQueue(app,processor)
        assertEquals(metadata.toJson(),restarted.store.get(item.id)!!.photoMetadata)
        val retryStart=System.currentTimeMillis()
        restarted.retry(item.id);restarted.runPending{}
        val done=restarted.store.get(item.id)!!
        assertEquals(ExportJobState.COMPLETED,done.state)
        assertEquals(metadata.toJson(),done.photoMetadata)
        assertTrue(checkNotNull(done.exportMillis) in retryStart..System.currentTimeMillis())
        assertNull(done.metadataWarning)
        val uri=done.mediaUri
        restarted.retry(item.id);restarted.runPending{}
        assertEquals(uri,restarted.store.get(item.id)!!.mediaUri)
        assertEquals(1,processor.order.size)
    }
    @Test fun metadataWarningAndProgressObserverFailureCannotAbortValidExport()=runBlocking {
        val app=preparedContext();val processor=Processor().apply{release.complete(Unit)}
        val queue=ExportQueue(app,processor);val item=queue.enqueue(source(app),EditorState(),ExportFormat.PNG,null,95)
        queue.runPending{throw IllegalStateException("synthetic observer failure")}
        val done=queue.store.get(item.id)!!
        assertEquals(ExportJobState.COMPLETED,done.state)
        assertNotNull(done.metadataWarning)
        assertTrue(done.message!!.contains(done.metadataWarning!!))
    }
    @Test fun addingWhileProcessingDoesNotBlockAndJobsRunExactlyOneAtATime()=runBlocking {
        val app=preparedContext();val processor=Processor();val queue=ExportQueue(app,processor);val source=source(app)
        val first=queue.enqueue(source,EditorState().copy(filmExposure=1f),ExportFormat.PNG,null,95)
        val running=launch(Dispatchers.Default){queue.runPending{}}
        withTimeout(5000){processor.started.await()}
        val second=withTimeout(5000){queue.enqueue(source,EditorState().copy(filmExposure=2f),ExportFormat.PNG,null,95)}
        assertEquals(ExportJobState.PENDING,queue.store.get(second.id)!!.state)
        processor.release.complete(Unit);withTimeout(5000){running.join()}
        assertEquals(listOf(1f,2f),processor.order);assertEquals(1,processor.peak)
        assertEquals(ExportJobState.COMPLETED,queue.store.get(first.id)!!.state)
        assertEquals(ExportJobState.COMPLETED,queue.store.get(second.id)!!.state)
        assertFalse(File(queue.store.directory(first.id),"input.rgb").exists())
    }
    @Test fun cancellingRunningJobWaitsForExitAndContinuesNextJob()=runBlocking {
        val app=preparedContext();val processor=Processor();val queue=ExportQueue(app,processor);val source=source(app)
        val first=queue.enqueue(source,EditorState().copy(filmExposure=1f),ExportFormat.PNG,null,95)
        val second=queue.enqueue(source,EditorState().copy(filmExposure=2f),ExportFormat.PNG,null,95)
        val running=launch(Dispatchers.Default){queue.runPending{}}
        withTimeout(5000){processor.started.await()}
        queue.cancel(first.id);withTimeout(5000){running.join()}
        assertEquals(ExportJobState.CANCELLED,queue.store.get(first.id)!!.state)
        assertEquals(ExportJobState.COMPLETED,queue.store.get(second.id)!!.state)
        assertEquals(1,processor.peak)
    }

    @Test fun cancelDuringCaptureStopsWriterBeforeCleanupAndNeverResurrects()=runBlocking {
        val app=preparedContext();val accepted=CompletableDeferred<ExportJob>()
        val queue=ExportQueue(app,Processor(),beforeCapture={accepted.complete(it);awaitCancellation()})
        val caller=launch{queue.enqueue(source(app),EditorState(),ExportFormat.PNG,null,95)}
        val draft=withTimeout(5000){accepted.await()}
        withTimeout(5000){queue.cancel(draft.id);caller.join()}
        assertEquals(ExportJobState.CANCELLED,queue.store.get(draft.id)!!.state)
        assertFalse(File(queue.store.directory(draft.id),"input.rgb").exists())
        assertNull(queue.store.next())
    }
    @Test fun destroyedEditorAwaitDoesNotCancelOwnedCaptureOrOpenedSource()=runBlocking {
        val app=preparedContext();val accepted=CompletableDeferred<ExportJob>();val release=CompletableDeferred<Unit>()
        val queue=ExportQueue(app,Processor(),beforeCapture={accepted.complete(it);release.await()})
        val photo=source(app)
        val caller=launch{queue.enqueue(photo,EditorState(),ExportFormat.PNG,null,95)}
        val draft=withTimeout(5000){accepted.await()};caller.cancelAndJoin()
        photo.localFile.delete();photo.linearFile!!.delete()
        release.complete(Unit)
        val ready=withTimeout(5000){queue.jobs.first{list->list.any{it.id==draft.id && it.inputReady}}}.first{it.id==draft.id}
        assertEquals(ExportJobState.PENDING,ready.state)
        assertArrayEquals(ByteArray(48),File(queue.store.directory(draft.id),"input.rgb").readBytes())
        queue.cancel(draft.id)
    }
    @Test fun hardLinkedSnapshotDoesNotReserveSpaceForAnExtraCopy()=runBlocking {
        val app=preparedContext()
        val photo=source(app)
        val processor=Processor()
        val queue=ExportQueue(app,processor)
        val item=queue.enqueue(photo,EditorState(),ExportFormat.PNG,null,95)
        val snapshot=File(queue.store.directory(item.id),"input.rgb")
        assertTrue(Files.isSameFile(snapshot.toPath(),checkNotNull(photo.linearFile).toPath()))
        assertEquals(listOf(64L*1024*1024),processor.trims)
        queue.cancel(item.id)
    }
    @Test fun sameSizePathReplacementFallsBackToTheOpenedDescriptor()=runBlocking {
        val app=preparedContext()
        val photo=source(app)
        val file=checkNotNull(photo.linearFile)
        val original=ByteArray(48){it.toByte()}
        file.writeBytes(original)
        val processor=Processor()
        val queue=ExportQueue(app,processor,beforeCapture={
            check(file.delete())
            file.writeBytes(ByteArray(48){42})
        })
        val job=queue.enqueue(photo,EditorState(),ExportFormat.PNG,null,95)
        val snapshot=File(queue.store.directory(job.id),"input.rgb")
        assertEquals(listOf(64L*1024*1024+original.size),processor.trims)
        assertArrayEquals(original,snapshot.readBytes())
        assertArrayEquals(ByteArray(48){42},file.readBytes())
        queue.cancel(job.id)
        assertTrue(file.isFile)
    }
    @Test fun captureCannotHoldTheDiskLockWhileWaitingForItsSource()=runBlocking {
        val app=preparedContext()
        val gate=CompletableDeferred<Unit>()
        val secondReached=CompletableDeferred<Unit>()
        val queue=ExportQueue(app,Processor(),beforeCapture={job->
            if(job.parameters.filmExposure==1f){secondReached.complete(Unit);gate.await()}
        })
        val photo=source(app)
        val first=queue.enqueue(photo,EditorState(filmExposure=0f),ExportFormat.PNG,null,95)
        val second=async{queue.enqueue(photo,EditorState(filmExposure=1f),ExportFormat.PNG,null,95)}
        try {
            withTimeout(5000){secondReached.await();queue.cancel(first.id)}
            assertEquals(ExportJobState.CANCELLED,queue.store.get(first.id)?.state)
        } finally {gate.complete(Unit)}
        queue.cancel(second.await().id)
    }
    @Test fun pauseDuringCapturePublishesPausedAndUnrelatedRunCannotStartIt()=runBlocking {
        val app=preparedContext();val accepted=CompletableDeferred<ExportJob>();val release=CompletableDeferred<Unit>();val processor=Processor()
        val queue=ExportQueue(app,processor,beforeCapture={accepted.complete(it);release.await()})
        val caller=async{queue.enqueue(source(app),EditorState(),ExportFormat.PNG,null,95)}
        withTimeout(5000){accepted.await()}
        val request=queue.requestPause();queue.applyPause(request);release.complete(Unit)
        val ready=withTimeout(5000){caller.await()}
        assertEquals(ExportJobState.PAUSED,ready.state)
        queue.runPending{}
        assertTrue(processor.order.isEmpty())
        queue.cancel(ready.id)
    }
    @Test fun twoFailedJournalWritesLeaveRetryableMemoryStateNotRunningOrphan()=runBlocking {
        val app=preparedContext();var failOnce=true
        val processor=Processor{dir->if(failOnce){failOnce=false;File(dir,"manifest.json.new").mkdir();File(dir,"manifest.json.new/block").writeText("full")}}
        processor.release.complete(Unit)
        val queue=ExportQueue(app,processor);val item=queue.enqueue(source(app),EditorState(),ExportFormat.PNG,null,95)
        try{queue.runPending{};fail("journal failure expected")}catch(_:java.io.IOException){}catch(_:IllegalStateException){}
        assertEquals(ExportJobState.PAUSED,queue.store.get(item.id)!!.state)
        File(queue.store.directory(item.id),"manifest.json.new").deleteRecursively()
        queue.retry(item.id);queue.runPending{}
        assertEquals(ExportJobState.COMPLETED,queue.store.get(item.id)!!.state)
    }
    @Test fun cancellingServiceScopeSignalsNativeBeforeWaitingAndRetainsResumeInput()=runBlocking {
        val app=preparedContext();val processor=Processor(nonCooperative=true);val queue=ExportQueue(app,processor)
        val item=queue.enqueue(source(app),EditorState(),ExportFormat.PNG,null,95)
        val service=launch(Dispatchers.Default){queue.runPending{}}
        withTimeout(5000){processor.started.await()};withTimeout(5000){service.cancelAndJoin()}
        assertTrue(processor.cancelCalls>0)
        assertEquals(ExportJobState.PAUSED,queue.store.get(item.id)!!.state)
        assertTrue(File(queue.store.directory(item.id),"input.rgb").isFile)
        queue.cancel(item.id)
    }

    @Test fun restartAfterMediaPublicationNeverRendersOrInsertsAgain()=runBlocking {
        val app=preparedContext();val provider=DownloadsExportHostTest.Provider()
        provider.attachInfo(app,android.content.pm.ProviderInfo().apply{authority=MediaStore.AUTHORITY;exported=false})
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY,provider)
        val processor=Processor();val first=ExportQueue(app,processor)
        val item=first.enqueue(source(app),EditorState(),ExportFormat.PNG,null,95)
        val published=provider.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),android.content.ContentValues().apply{
            put(MediaStore.MediaColumns.IS_PENDING,0);put(MediaStore.MediaColumns.DISPLAY_NAME,"saved.png");put(MediaStore.MediaColumns.MIME_TYPE,"image/png")
        })
        first.store.update(item.copy(state=ExportJobState.RUNNING,mediaUri=published.toString()))
        File(first.store.directory(item.id),"checkpoint").mkdir();File(first.store.directory(item.id),"checkpoint/plane").writeText("old")
        val restarted=ExportQueue(app,processor)
        assertEquals(ExportJobState.PAUSED,restarted.store.get(item.id)!!.state)
        restarted.retry(item.id);restarted.runPending{}
        assertTrue(processor.order.isEmpty());assertEquals(1,provider.rows.size);assertEquals(1,provider.next)
        assertEquals(ExportJobState.COMPLETED,restarted.store.get(item.id)!!.state)
        assertFalse(File(restarted.store.directory(item.id),"checkpoint").exists())
        assertFalse(File(restarted.store.directory(item.id),"input.rgb").exists())
    }
    @Test fun mismatchedManifestIdCannotAliasAnotherJobsDirectory()=temp {dir->
        val store=ExportJobStore(dir);val a=job(1);val b=job(2);store.update(a);store.update(b)
        val manifest=File(store.directory(b.id),"manifest.json");manifest.writeText(manifest.readText().replace(b.id,a.id))
        val restarted=ExportJobStore(dir)
        assertEquals(setOf(a.id,b.id),restarted.jobs.value.map{it.id}.toSet())
        assertFalse(restarted.get(b.id)!!.inputReady)
        assertEquals(ExportJobState.FAILED,restarted.get(b.id)!!.state)
    }

}
