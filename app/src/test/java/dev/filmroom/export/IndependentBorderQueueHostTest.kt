package dev.filmroom.export

import android.app.Application
import dev.filmroom.border.BorderSnapshot
import dev.filmroom.border.MediumFormat
import dev.filmroom.border.IndependentBorderSelection
import dev.filmroom.border.IndependentBorderTemplate
import dev.filmroom.imprint.ImprintSettings
import dev.filmroom.io.ExportFormat
import dev.filmroom.model.EditorState
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class,manifest=Config.NONE)
class IndependentBorderQueueHostTest {
    private fun encode(job:ExportJob)=ExportJobStore.Companion.javaClass.getDeclaredMethod("encode",ExportJob::class.java)
        .apply{isAccessible=true}.invoke(ExportJobStore.Companion,job) as String
    private fun decode(raw:String)=ExportJobStore.Companion.javaClass.getDeclaredMethod("decode",String::class.java)
        .apply{isAccessible=true}.invoke(ExportJobStore.Companion,raw) as ExportJob

    @Test fun negativeScanKeepsItsFrozenBaseAcrossStillAndLiveRetries() {
        val template = IndependentBorderSelection.Template(IndependentBorderTemplate.BARCODE_135, modelMark = "TEST")
        val state = EditorState(outputRoute = "direct").selectIndependentBorder(template)
        val scan = ExportGeometry.freeze(state, 720, 480, 720, 480).border!!
        assertNotNull(scan.independentNegativeBase)
        for (effect in listOf(null, "LIGHT_TABLE", "OPTICAL_LEAK")) {
            val job = ExportJob(ExportJobStore.newId(), 1, state, 720, 480, ExportFormat.JPEG, 95,
                border = scan, liveEffect = effect)
            assertEquals(scan, decode(encode(job)).border)
            assertTrue(runCatching { job.copy(parameters = state.selectOutputRoute("print")) }.isFailure)
            // A previous profile's swatch and a pre-fix positive job both remain reproducible.
            for (base in listOf(0xcb8855, null)) {
                val old = scan.copy(independentNegativeBase = base)
                assertEquals(old, decode(encode(job.copy(border = old))).border)
            }
        }
    }

    @Test fun independentStillAndLiveQueueKeepFrozenMarksAnd120Date() {
        for(effect in listOf(null,"LIGHT_TABLE")){
            val frame=IndependentBorderSelection.Template(IndependentBorderTemplate.SINGLE_RAIL_120,frame=27,modelMark="TEST 400")
            val recipe=EditorState(imprint=ImprintSettings(dateEnabled=true,datePlacement="edge",manualDateTime="2026-12-21 17:35:00"))
                .selectIndependentBorder(frame)
            val b=BorderSnapshot.independent(frame,1400,1120,2800,2240,recipe.crop.effectiveTransform(2800,2240))
            val job=ExportJob(ExportJobStore.newId(),1,recipe,1400,1120,ExportFormat.JPEG,95,sourceWidth=2800,sourceHeight=2240,
                border=b,liveEffect=effect)
            val json=encode(job)
            assertEquals(9,JSONObject(json).getInt("version"))
            val other=recipe.selectIndependentBorder(IndependentBorderSelection.Off)
            assertNotEquals(recipe,other)
            val result=decode(json)
            assertEquals(b,result.border)
            assertEquals(frame,result.parameters.independentBorder)
            assertEquals("edge",result.parameters.imprint.datePlacement)
            assertEquals(effect,result.liveEffect)
        }
    }

    @Test fun legacyJobVersionStillDoesNotWriteIndependentSettings() {
        val data=encode(ExportJob(ExportJobStore.newId(),1,EditorState(),1440,960,ExportFormat.JPEG,95))
        assertEquals(1,JSONObject(data).getInt("version"))
        assertNull(decode(data).parameters.independentBorder)
    }
    @Test fun retiredFramesStopBeforeRenderingAndLeaveHistoryAndUnframedJobsAlone() {
        val dir = java.nio.file.Files.createTempDirectory("retired-frames").toFile()
        try {
            val store = ExportJobStore(dir)
            val legacy = listOf(
                EditorState(filmStock="kodak_portra_400", filmBorder=true),
                EditorState(filmStock="kodak_portra_400", filmBorder=true, mediumFormat=MediumFormat.MF67),
                EditorState(filmStock="kodak_vision2_500t", filmBorder=true, filmBorderStage=1, outputRoute="direct"),
                EditorState(filmStock="kodak_ektachrome_100d_7294", filmBorder=true, outputRoute="direct")
            ).mapIndexed { i, params ->
                val frozen = requireNotNull(ExportGeometry.freeze(params,1440,960,1440,960).border)
                val job = ExportJob(ExportJobStore.newId(),1,params,1440,960,ExportFormat.JPEG,95,
                    state=listOf(ExportJobState.PENDING,ExportJobState.PAUSED,ExportJobState.RETRY,ExportJobState.FAILED)[i],
                    border=frozen,liveEffect=if (i==2) "LIGHT_TABLE" else null)
                store.update(job)
                job
            }
            assertEquals(5,legacy[1].border?.geometryVersion)
            val published = legacy.first().copy(id=ExportJobStore.newId(),state=ExportJobState.COMPLETED,
                mediaUri="content://media/external/images/media/42")
            val interrupted = published.copy(id=ExportJobStore.newId(),state=ExportJobState.RUNNING)
            val plain = ExportJob(ExportJobStore.newId(),1,EditorState(),1440,960,ExportFormat.JPEG,95,state=ExportJobState.PAUSED)
            val selection = IndependentBorderSelection.Template(IndependentBorderTemplate.SINGLE_RAIL_120)
            val current = EditorState().selectIndependentBorder(selection)
            val framed = plain.copy(id=ExportJobStore.newId(),parameters=current,
                border=ExportGeometry.freeze(current,1440,960,1440,960).border)
            listOf(published,interrupted,plain,framed).forEach(store::update)
            val restored = ExportJobStore(dir)
            for (before in legacy) {
                val job = requireNotNull(restored.get(before.id))
                assertEquals(before.border,job.border)
                assertEquals(ExportJobState.FAILED,job.state)
                assertEquals("queue_retired_border",job.messageUi?.key)
                assertFalse(job.localizedMessage.isNullOrBlank())
                assertFalse(job.canRetry)
                assertFalse(job.terminal)
            }
            assertEquals(ExportJobState.COMPLETED,restored.get(published.id)?.state)
            assertEquals(published.mediaUri,restored.get(published.id)?.mediaUri)
            for (before in listOf(plain,framed,interrupted)) assertTrue(requireNotNull(restored.get(before.id)).canRetry)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun edited120DateUsesOnlyTheExistingSafeLowerRail() {
        val s=IndependentBorderSelection.Template(IndependentBorderTemplate.SINGLE_RAIL_120,frame=27)
        val border=BorderSnapshot.independent(s,1400,1120,1400,1120,dev.filmroom.model.CompositionTransform())
        val manual=ImprintSettings(dateEnabled=true,datePlacement="edge",manualDateTime="2026-12-21 17:35:00")
        val data=dev.filmroom.io.PhotoMetadata.unavailable()
        val plan=dev.filmroom.imprint.ImprintPlan.create(manual,data,border.outputWidth,border.outputHeight,border)
        assertTrue(plan.stamps.isNotEmpty())
        assertTrue(plan.stamps.all{it.top>=kotlin.math.floor(border.apertureTop+border.photoHeight).toInt()})
        assertTrue(plan.stamps.all{it.bottom<=border.outputHeight})
        val inside=dev.filmroom.imprint.ImprintPlan.create(manual.copy(datePlacement="photo"),data,border.outputWidth,border.outputHeight,border)
        assertTrue(inside.stamps.isNotEmpty())
        assertTrue(inside.stamps.all{it.bottom<=kotlin.math.ceil(border.apertureTop+border.photoHeight).toInt()})
    }
}
