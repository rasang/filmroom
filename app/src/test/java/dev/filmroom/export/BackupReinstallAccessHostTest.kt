package dev.filmroom.export

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.filmroom.io.ExportFormat
import dev.filmroom.diagnostics.*
import dev.filmroom.effects.EffectExportSize
import dev.filmroom.effects.EffectPhotoAccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import dev.filmroom.model.EditorState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],application=Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackupReinstallAccessHostTest {
    private val app get()=ApplicationProvider.getApplicationContext<Application>()
    private val media=Uri.parse("content://media/external_primary/images/media/123")
    private val document=Uri.parse("content://docs/document/picked-photo")
    private fun job()=ExportJob(ExportJobStore.newId(),123,EditorState(),32,24,ExportFormat.JPEG,95,ExportJobState.COMPLETED,
        mediaUri=media.toString(),outputName="Filmroom-123.jpg",originalUri="content://picker/photo/3")
    private fun png(width:Int=32,height:Int=24)=ByteArrayOutputStream().also{out->Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888).let{b->b.compress(Bitmap.CompressFormat.PNG,100,out);b.recycle()}}.toByteArray()
    private class Provider:ContentProvider() {
        var permitted=true;var present=true;var name="Filmroom-123.jpg";var owner:String?=null;var path="Pictures/暗房/"
        override fun onCreate()=true
        override fun query(uri:Uri,projection:Array<out String>?,s:String?,args:Array<out String>?,sort:String?):android.database.Cursor {
            if(!permitted)throw SecurityException()
            val columns=projection ?: emptyArray()
            return MatrixCursor(columns).apply { if(present)addRow(columns.map { when(it){"_display_name"->name;"relative_path"->path;"owner_package_name"->owner;else->null} }.toTypedArray()) }
        }
        override fun getType(uri:Uri)="image/png"
        override fun insert(uri:Uri,v:ContentValues?):Uri?=error("no mutation")
        override fun update(uri:Uri,v:ContentValues?,s:String?,a:Array<out String>?)=error("no mutation")
        override fun delete(uri:Uri,s:String?,a:Array<out String>?)=error("no mutation")
    }
    private fun provider(authority:String,uri:Uri):Provider=Provider().also {
        it.attachInfo(app,android.content.pm.ProviderInfo().apply{this.authority=authority})
        ShadowContentResolver.registerProviderInternal(authority,it)
        val bytes=png();shadowOf(app.contentResolver).registerInputStreamSupplier(uri){bytes.inputStream()}
    }
    @Test fun reinstallOwnerCanBeMissingButAccessMustBeGrantedAndIdentityMustMatch() {
        val p=provider("media",media);p.permitted=false
        assertEquals(BackupMediaLink.Status.NO_PERMISSION,BackupMediaLink.inspect(app,job()))
        p.permitted=true;assertTrue(BackupMediaLink.readable(app,job()))
        p.path="Pictures/Other/";assertEquals(BackupMediaLink.Status.IDENTITY_MISMATCH,BackupMediaLink.inspect(app,job()))
        app.contentResolver.takePersistableUriPermission(media,Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertTrue(BackupMediaLink.selectedMatches(app,job(),media));assertTrue(BackupMediaLink.readable(app,job()))
        app.contentResolver.releasePersistableUriPermission(media,Intent.FLAG_GRANT_READ_URI_PERMISSION)
        p.path="Pictures/暗房/"
        p.name="different.png";assertFalse(BackupMediaLink.readable(app,job()));p.name="Filmroom-123.jpg"
        val wrong=png(40,30);shadowOf(app.contentResolver).registerInputStreamSupplier(media){wrong.inputStream()}
        assertEquals(BackupMediaLink.Status.IDENTITY_MISMATCH,BackupMediaLink.inspect(app,job()))
        p.present=false;assertEquals(BackupMediaLink.Status.MISSING,BackupMediaLink.inspect(app,job()))
    }
    @Test fun arbitraryProviderRequiresExactPersistedGrantAndExplicitPickerMatch() {
        val p=provider("docs",document);val row=job().copy(mediaUri=document.toString())
        assertEquals(BackupMediaLink.Status.NO_PERMISSION,BackupMediaLink.inspect(app,row))
        assertFalse(BackupMediaLink.selectedMatches(app,row,document))
        app.contentResolver.takePersistableUriPermission(document,Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertTrue(BackupMediaLink.readable(app,row));assertTrue(BackupMediaLink.selectedMatches(app,row,document))
        p.name="other.jpg";assertFalse(BackupMediaLink.selectedMatches(app,row,document))
        assertTrue("legacy record may be explicitly confirmed without an old filename",BackupMediaLink.selectedMatches(app,row.copy(outputName=null),document))
        app.contentResolver.releasePersistableUriPermission(document,Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertFalse(BackupMediaLink.readable(app,row))
    }
    @Test fun pickerFailuresReachSharedReportWithoutNamesOrUris() = runBlocking {
        Diagnostics.initialize(app)
        val p = provider("docs", document)
        val row = job()
        val store = ExportJobStore(File(app.cacheDir, "picker-${System.nanoTime()}"))
        store.update(row)
        val secret = "PRIVATE-PICKER-NAME.jpg"
        val attempts = linkedMapOf<Long, RelinkReason>()
        suspend fun pick(reason: RelinkReason, uri: Uri = document,
                         grant: OriginalPhotoGrant = OriginalPhotoGrant.PERSISTED) {
            val flow = 7000L + attempts.size
            attempts[flow] = reason
            val status = try {
                EffectPhotoAccess.select(uri, original = false, viewfinder = true, correlationId = flow,
                    decode = { onSize ->
                        if (reason == RelinkReason.DECODE_FAILED) throw java.io.IOException(secret)
                        if (reason == RelinkReason.CANCELLED) throw CancellationException(secret)
                        onSize(EffectExportSize(32, 24))
                    },
                    remember = { info ->
                        EffectPhotoAccess.remember(app, store, row.id, row.mediaUri, uri, info, retain = { grant })
                    })
            } catch (e: CancellationException) {
                assertEquals(RelinkReason.CANCELLED, reason)
                return
            }
            val expected = when (reason) {
                RelinkReason.DECODE_FAILED -> EffectPhotoAccess.Status.DECODE_FAILED
                RelinkReason.PERMISSION_NOT_RETAINED -> EffectPhotoAccess.Status.TEMPORARY_PERMISSION
                RelinkReason.SAVED -> EffectPhotoAccess.Status.SAVED
                else -> EffectPhotoAccess.Status.INVALID_RESULT
            }
            assertEquals(reason.name, expected, status)
            if (reason != RelinkReason.SAVED) assertEquals(row, store.get(row.id))
        }

        pick(RelinkReason.DECODE_FAILED)
        pick(RelinkReason.CANCELLED)
        pick(RelinkReason.INVALID_URI, Uri.parse("content://media/external/images/media"))
        pick(RelinkReason.PERMISSION_NOT_RETAINED, grant = OriginalPhotoGrant.TEMPORARY_ONLY)
        pick(RelinkReason.PERMISSION_LOST)
        app.contentResolver.takePersistableUriPermission(document, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            p.permitted = false
            pick(RelinkReason.NAME_UNAVAILABLE)
            p.permitted = true
            p.name = secret
            pick(RelinkReason.NAME_MISMATCH)
            p.name = row.outputName!!
            shadowOf(app.contentResolver).registerInputStreamSupplier(document) { byteArrayOf(1, 2).inputStream() }
            pick(RelinkReason.SIZE_UNAVAILABLE)
            val wrong = png(40, 30)
            shadowOf(app.contentResolver).registerInputStreamSupplier(document) { wrong.inputStream() }
            pick(RelinkReason.SIZE_MISMATCH)
            val right = png()
            shadowOf(app.contentResolver).registerInputStreamSupplier(document) { right.inputStream() }
            pick(RelinkReason.SAVED)
            assertEquals(document.toString(), store.get(row.id)!!.mediaUri)
        } finally {
            app.contentResolver.releasePersistableUriPermission(document, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val log = Diagnostics.prepareShare(5).file.readText()
        assertFalse(log.contains(secret))
        assertFalse(log.contains(document.toString()))
        assertFalse(log.contains(row.outputName!!))
        val events = JSONObject(log.substringAfter("=== BEGIN DIAGNOSTICS JSON V1 ===")
            .substringBefore("=== END DIAGNOSTICS JSON V1 ===")).getJSONArray("events")
        val ends = (0 until events.length()).map { events.getJSONObject(it) }.filter {
            it.getString("stage") == "END" && it.getJSONObject("info").has("relinkCorrelationId")
        }
        for ((flow, reason) in attempts) {
            val event = ends.single { it.getJSONObject("info").getLong("relinkCorrelationId") == flow }
            val info = event.getJSONObject("info")
            assertEquals(reason.name, info.getString("relinkReason"))
            assertEquals("OUTPUT", info.getString("relinkTarget"))
            assertTrue(info.getBoolean("relinkViewfinder"))
            when (reason) {
                RelinkReason.INVALID_URI -> assertFalse(info.getBoolean("relinkUriValid"))
                RelinkReason.PERMISSION_NOT_RETAINED -> assertEquals("TEMPORARY_ONLY", info.getString("relinkGrant"))
                RelinkReason.PERMISSION_LOST -> assertFalse(info.getBoolean("relinkPersistedRead"))
                RelinkReason.NAME_MISMATCH -> assertFalse(info.getBoolean("relinkNameMatches"))
                RelinkReason.SIZE_UNAVAILABLE -> {
                    assertEquals(32, info.getInt("relinkDecodedWidth"))
                    assertFalse(info.has("relinkActualWidth"))
                }
                RelinkReason.SIZE_MISMATCH -> {
                    assertTrue(info.getBoolean("relinkNameMatches"))
                    assertEquals(32, info.getInt("relinkExpectedWidth"))
                    assertEquals(24, info.getInt("relinkExpectedHeight"))
                    assertEquals(40, info.getInt("relinkActualWidth"))
                    assertEquals(30, info.getInt("relinkActualHeight"))
                }
                RelinkReason.CANCELLED -> assertEquals("CANCELLED", event.getString("outcome"))
                RelinkReason.SAVED -> assertEquals("SUCCESS", event.getString("outcome"))
                else -> assertEquals("FAILED", event.getString("outcome"))
            }
        }
    }
    @Test fun relinkIsAtomicArchiveOnlyPreservesSourceAndRejectsStaleCallback() {
        val source=job();val root=File(app.cacheDir,"relink-${System.nanoTime()}");val store=ExportJobStore(root)
        store.mergeBackupHistory(ExportHistoryBackup.exportRows(listOf(source)))
        assertTrue(store.relinkArchivedPhoto(source.id,source.mediaUri,document.toString(),source.outputName!!))
        val restored=ExportJobStore(root).get(source.id)!!
        assertEquals(document.toString(),restored.mediaUri);assertEquals(source.originalUri,restored.originalUri);assertFalse(restored.canRetry)
        assertFalse(store.relinkArchivedPhoto(source.id,source.mediaUri,document.toString(),source.outputName!!))
        val live=source.copy(id=ExportJobStore.newId());store.update(live)
        assertFalse(store.relinkArchivedPhoto(live.id,live.mediaUri,document.toString(),live.outputName!!))
    }
}
