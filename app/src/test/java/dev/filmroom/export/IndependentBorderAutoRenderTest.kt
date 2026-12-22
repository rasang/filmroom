package dev.filmroom.export

import dev.filmroom.border.BorderSnapshot
import dev.filmroom.border.IndependentBorderSelection
import dev.filmroom.border.IndependentBorderTemplate
import dev.filmroom.border.MediumFormat
import dev.filmroom.imprint.ImprintPlan
import dev.filmroom.imprint.ImprintSettings
import dev.filmroom.io.ExportFormat
import dev.filmroom.io.PhotoMetadata
import dev.filmroom.model.EditorState
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk=[29], application=android.app.Application::class)
class IndependentBorderAutoRenderTest {
    private val square = IndependentBorderSelection.Template(IndependentBorderTemplate.SOLID_SQUARES_135)
    private fun selected(stock: String, frame: IndependentBorderSelection.Template = square) =
        EditorState(filmStock=stock).selectIndependentBorder(frame)

    @Test fun currentStockSuppliesAutomaticInkWhileTemplateAndManualInkStayPut() {
        val before=selected("kodak_gold_200")
        assertEquals("KODAK GB 200-7",before.resolvedIndependentBorder?.modelMark)
        val after=before.selectFilm("fujifilm_superia_200","kodak_portra_endura","print",null)
        assertEquals(square,after.activeIndependentBorder)
        assertEquals("S-200",after.resolvedIndependentBorder?.modelMark)
        assertNull(after.activeIndependentBorder?.modelMark)
        assertEquals("USER 400",selected("fujifilm_superia_200",square.copy(modelMark="USER 400")).resolvedIndependentBorder?.modelMark)
        assertEquals("",selected("fujifilm_superia_200",square.copy(modelMark="")).resolvedIndependentBorder?.modelMark)
        assertEquals("",selected("unverified_sample").resolvedIndependentBorder?.modelMark)
    }

    @Test fun onlyTheMainInscriptionFollowsTheStockOnEveryTemplateAndSize() {
        for (style in IndependentBorderTemplate.entries) {
            val formats = if (style.isMedium) MediumFormat.entries else listOf(null)
            for (format in formats) for (portrait in listOf(false, true)) {
                val template = IndependentBorderSelection.Template(style, frame = 28, portrait = portrait, mediumFormat = format)
                val editor = selected("fujifilm_pro_400h", template)
                val resolved = checkNotNull(editor.resolvedIndependentBorder)
                assertEquals("PRO400H", resolved.modelMark)
                assertEquals(if (style.hasShortMark) "" else null, resolved.shortMark)
                assertEquals(28, resolved.frame)
                val frozen = ExportGeometry.freeze(editor, 900, 600, 1800, 1200).border!!
                assertEquals(resolved, BorderSnapshot.fromJson(frozen.json()).independentSelection)
                for (text in listOf("", "CUSTOM 400")) {
                    val custom = selected(editor.filmStock, template.copy(modelMark = text)).resolvedIndependentBorder!!
                    assertEquals(text, custom.modelMark)
                    assertEquals(resolved.shortMark, custom.shortMark)
                }
            }
        }
    }

    @Test fun frozenQueueKeepsResolvedInkWithoutRequiringCurrentCatalogAndRejectsDifferentManualInk() {
        val raw=selected("kodak_gold_200")
        val b=ExportGeometry.freeze(raw,1200,800,2400,1600).border!!
        assertEquals("KODAK GB 200-7",b.independentSelection?.modelMark)
        val switched=raw.selectFilm("fujifilm_superia_200","kodak_portra_endura","print",null)
        assertEquals("S-200",ExportGeometry.freeze(switched,1200,800,2400,1600).border?.independentSelection?.modelMark)
        val reopened=BorderSnapshot.fromJson(b.json())
        val thumbnail=BorderSnapshot.independent(requireNotNull(reopened.independentSelection),480,320,2400,1600,reopened.composition)
        assertEquals("KODAK GB 200-7",reopened.independentSelection?.modelMark)
        assertEquals(reopened.independentSelection,thumbnail.independentSelection)
        val oldInk=requireNotNull(b.independentSelection).copy(modelMark="PREVIOUS 200")
        val older=BorderSnapshot.independent(oldInk,1200,800,2400,1600,raw.crop.transform)
        fun job(state:EditorState, frame:BorderSnapshot)=ExportJob(
            ExportJobStore.newId(),1,state,1200,800,ExportFormat.JPEG,95,sourceWidth=2400,sourceHeight=1600,border=frame,
        )
        assertEquals("PREVIOUS 200",job(raw,older).border?.independentSelection?.modelMark)
        assertTrue(runCatching{job(selected("kodak_gold_200",square.copy(modelMark="NEW 200")),older)}.isFailure)
        assertTrue(runCatching{job(selected("kodak_gold_200",square.copy(portrait=true)),older)}.isFailure)
    }

    @Test fun monochromeIsFrozenForTheJobButNeverStoredAsAUserTemplateChoice() {
        val custom = square.copy(modelMark = "CUSTOM")
        val color = selected("kodak_portra_400", custom)
        val bw = color.copy(filmStock = "ilford_hp5_plus_400")
        fun freeze(p: EditorState) = ExportGeometry.freeze(p, 1200, 800, 1200, 800).border!!
        val frame = freeze(bw)
        val other = freeze(color)
        assertTrue(frame.monochrome)
        assertFalse(other.monochrome)
        assertEquals(other.independentSelection, frame.independentSelection)
        assertNotEquals(dev.filmroom.border.InteractiveBorderPreview.key(frame),
            dev.filmroom.border.InteractiveBorderPreview.key(other))
        assertFalse(bw.matchesIndependentSnapshot(other))
        val loaded = BorderSnapshot.fromJson(frame.json())
        assertEquals(frame, loaded)
        assertTrue(bw.matchesIndependentSnapshot(loaded))
        fun queued(editor: EditorState, snapshot: BorderSnapshot) =
            ExportJob(ExportJobStore.newId(), 1, editor, 1200, 800, ExportFormat.PNG, 95, border = snapshot)
        assertTrue(queued(bw, loaded).border!!.monochrome)
        assertTrue(runCatching { queued(color, loaded) }.isFailure)
        // Prior independent jobs have no extra field, even for black-and-white profiles.
        assertFalse(other.json().contains("independentMonochrome"))
        assertFalse(queued(bw, BorderSnapshot.fromJson(other.json())).border!!.monochrome)
        assertFalse(bw.json().toString().contains("independentMonochrome"))
        for (stock in dev.filmroom.model.FilmProfileCapabilities.monochromeFilms)
            assertTrue(stock, freeze(bw.copy(filmStock = stock)).monochrome)
        assertFalse(freeze(color.copy(paperStock = "kodak_2302")).monochrome)
    }

    @Test fun oldEditable135GetsFullGeometryWhileFrozenQueueStaysExact() {
        for (version in 1..4) {
            val legacy = square.copy(artworkVersion = version)
            val editor = selected("kodak_gold_200", legacy)
            val restored = EditorState.fromJson(editor.json())
            assertEquals(legacy, restored.activeIndependentBorder)
            val old = BorderSnapshot.independent(legacy.copy(modelMark = "OLD 200"),1440,960,1440,960,editor.crop.transform)
            val oldJson = old.json()
            assertEquals(oldJson, BorderSnapshot.fromJson(oldJson).json())
            assertEquals(if(version==2) 1440 to 1264 else 1520 to 1400, old.outputWidth to old.outputHeight)
            val fresh = ExportGeometry.freeze(restored,1440,960,1440,960).border!!
            assertEquals(1520 to 1400, fresh.outputWidth to fresh.outputHeight)
            assertEquals(5, fresh.independentSelection?.artworkVersion)
            assertTrue(legacy.allowsFrozenInk(fresh.independentSelection!!))
            val continued = ExportJob(ExportJobStore.newId(),1,restored,1440,960,ExportFormat.JPEG,95,
                sourceWidth=1440,sourceHeight=960,border=old)
            assertEquals(old,continued.border)
            assertFalse(square.allowsFrozenInk(old.independentSelection!!))
        }
    }

    @Test fun every120SizeKeepsSameStockInkAndAFrozenEdgeDate() {
        for (format in MediumFormat.entries) for(portrait in listOf(false,true)) {
            val template=IndependentBorderSelection.Template(IndependentBorderTemplate.DOUBLE_RAIL_120,
                portrait=portrait,mediumFormat=format,frame=8)
            val raw=selected("kodak_gold_200",template)
            val border=ExportGeometry.freeze(raw,2400,1600,2400,1600).border!!
            assertEquals("KODAK 200",border.independentSelection?.modelMark)
            assertEquals("",border.independentSelection?.shortMark)
            assertTrue(format.toString(),ImprintPlan.edgeDateSupported(border))
            val settings=ImprintSettings(dateEnabled=true,datePlacement="edge",manualDateTime="2026-12-21 20:07:00")
            val plan=ImprintPlan.create(settings,PhotoMetadata.unavailable(),border.outputWidth,border.outputHeight,border)
            assertEquals("$format / $portrait",1,plan.stamps.size)
            assertEquals(0,plan.omittedFieldCount)
        }
    }

    @Test fun continuous120ResolvesStockTextOnceAndKeepsFrozenV1JobsIntact() {
        val plate=IndependentBorderSelection.Template(IndependentBorderTemplate.REVERSE_PLATE_120,
            frame=28,mediumFormat=MediumFormat.MF617,artworkVersion=1)
        val raw=selected("kodak_kodachrome_64",plate)
        val current=checkNotNull(raw.resolvedIndependentBorder)
        assertEquals("KODAK PKR 6033",current.modelMark)
        assertEquals("",current.shortMark)
        assertEquals("MY 6033",selected(raw.filmStock,plate.copy(modelMark="MY 6033")).resolvedIndependentBorder!!.modelMark)
        val hidden=selected(raw.filmStock,plate.copy(modelMark="")).resolvedIndependentBorder!!
        assertEquals("",hidden.modelMark)
        assertEquals("",hidden.shortMark)
        val frozen=BorderSnapshot.independent(plate.copy(modelMark="KODAK PKR 6033",shortMark="PKR"),
            1680,560,1680,560,raw.crop.transform)
        val restored=BorderSnapshot.fromJson(frozen.json())
        assertEquals(frozen,restored)
        assertEquals(1,restored.independentSelection!!.artworkVersion)
        assertEquals(3,current.artworkVersion)
        assertTrue(plate.allowsFrozenInk(current))
        assertEquals(restored,ExportJob(ExportJobStore.newId(),1,raw,1680,560,ExportFormat.JPEG,95,
            sourceWidth=1680,sourceHeight=560,border=restored).border)
    }

    @Test fun legacySessionIsUnframedWithoutChangingModernSelectionOrLegacyArchiveJson() {
        val legacy=EditorState(filmBorder=true,filmBorderStage=0)
        assertFalse(legacy.forLiveSessionRestore().filmBorder)
        assertTrue(EditorState.fromJson(legacy.json()).filmBorder)
        assertEquals(square,selected("kodak_gold_200").forLiveSessionRestore().activeIndependentBorder)
        assertTrue(square.whiteHoles)
        assertFalse((IndependentBorderSelection.fromJson(square.copy(whiteHoles=false).json()) as IndependentBorderSelection.Template).whiteHoles)
    }
}
