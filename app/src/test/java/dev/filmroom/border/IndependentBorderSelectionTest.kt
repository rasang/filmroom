package dev.filmroom.border

import dev.filmroom.model.EditorState
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk=[29], application=android.app.Application::class)
class IndependentBorderSelectionTest {
    @Test fun noStockDependencyAndMarksSurviveChangingFilm() {
        val s = IndependentBorderSelection.Template(IndependentBorderTemplate.SINGLE_RAIL_120,
            frame = 25, modelMark = "FILM 200")
        val original = EditorState().selectIndependentBorder(s)
        val changed = original.selectFilm("fujifilm_provia_100f", "kodak_portra_endura", "direct", null)
        val noFilm = changed.selectFilm("none", "none", "print", null)
        assertEquals(s, changed.independentBorder)
        assertEquals(s, noFilm.forLiveSessionRestore().independentBorder)
        assertEquals("direct", changed.outputRoute)
        assertFalse(changed.preImagingBorder)
        assertFalse(JSONObject(changed.json(includePresentation = false)).has("independentBorder"))
        assertEquals(s, EditorState.fromJson(changed.json().toString()).independentBorder)
    }

    @Test fun optionalKeyLeavesLegacyQueueAndPresetContractsUntouched() {
        val legacy = EditorState.fromJson("""{"filmBorder":true}""")
        assertNull(legacy.independentBorder)
        assertTrue(legacy.filmBorder)
        assertEquals(0, legacy.filmBorderStage)
        assertFalse(JSONObject(legacy.json()).has("independentBorder"))
        val off = legacy.selectIndependentBorder(IndependentBorderSelection.Off)
        assertFalse(off.filmBorder)
        assertEquals(IndependentBorderSelection.Off, EditorState.fromJson(off.json().toString()).independentBorder)
    }

    @Test fun allTenTemplatesRoundTripByStableNonStockId() {
        val styles = IndependentBorderTemplate.entries
        assertEquals(6, styles.count { !it.isMedium })
        assertEquals(4, styles.count { it.isMedium })
        assertEquals(styles.size, styles.distinctBy { it.wireId }.size)
        styles.forEach { t ->
            val selection = IndependentBorderSelection.Template(t, frame = 27, modelMark = "")
            assertEquals(selection, IndependentBorderSelection.fromJson(selection.json()))
        }
    }

    @Test fun rejectsInvalidIdsVersionsAndOutOfRangeNumbers() {
        val a = IndependentBorderSelection.Template(IndependentBorderTemplate.BARCODE_135).json()
        val bad = listOf(
            JSONObject(a.toString()).put("frame", 100),
            JSONObject(a.toString()).put("frame", 3.25),
            JSONObject(a.toString()).put("artworkVersion", 4),
            JSONObject(a.toString()).put("style", "kodak_portra_400"),
        )
        for (j in bad) assertTrue(runCatching { IndependentBorderSelection.fromJson(j) }.isFailure)
    }

    @Test fun artRotationAndApertureUseSameGeometry() {
        val s = IndependentBorderSelection.Template(IndependentBorderTemplate.SOLID_SQUARES_135, artworkVersion = 1)
        val landscape = IndependentBorderLayout.freeze(s, 1440, 960)
        assertEquals(1520, landscape.outputWidth)
        assertEquals(1400, landscape.outputHeight)
        assertEquals(IndependentBorderLayout.Rect(40, 220, 1480, 1180), landscape.aperture)
        val portrait = IndependentBorderLayout.freeze(s.copy(portrait = true), 960, 1440)
        assertEquals(1400, portrait.outputWidth)
        assertEquals(1520, portrait.outputHeight)
        assertEquals(IndependentBorderLayout.Rect(220, 40, 1180, 1480), portrait.aperture)
        assertEquals(.5 to 1399.5, portrait.artworkPoint(0, 0))
    }

    @Test fun medium67And617UsePhysicalGeometryWithEditableSlots() {
        val s = IndependentBorderSelection.Template(IndependentBorderTemplate.SPLIT_MARKS_120)
        val seven = IndependentBorderLayout.freeze(s, 700, 560)
        assertEquals(760, seven.outputWidth)
        assertEquals(610, seven.outputHeight)
        assertEquals(IndependentBorderLayout.Rect(30, 25, 730, 585), seven.aperture)
        val pano=s.copy(mediumFormat=MediumFormat.MF617,frame=17)
        val wide=IndependentBorderLayout.freeze(pano,1680,560)
        assertEquals(pano,wide.selection)
        assertEquals(1740,wide.outputWidth)
        assertEquals(610,wide.outputHeight)
        assertEquals(IndependentBorderLayout.Rect(30,25,1710,585),wide.aperture)
    }
    @Test fun sameLinearRowCanBeUsedForPreviewAndExportWithoutClippingThePhoto() {
        val layout = IndependentBorderLayout.freeze(
            IndependentBorderSelection.Template(IndependentBorderTemplate.BARCODE_135, whiteHoles = true, artworkVersion = 1), 12, 8)
        // Blank atlas means transparent film holes; the same coverage in the aperture is the image.
        val atlas = IndependentBorderRows.Atlas(1520, 1400, IntArray(1520 * 1400))
        val photo = IndependentBorderRows.Photo { x, y, rgb ->
            rgb[0] = 2f
            rgb[1] = x.toFloat() / 12
            rgb[2] = y.toFloat() / 8
        }
        val ar = FloatArray(layout.outputWidth * 3)
        val br = FloatArray(ar.size)
        val index = layout.aperture.left * 3
        val table = FloatArray(256) { it / 255f }
        IndependentBorderRows.row(layout, atlas, 0, photo, table, {}, ar)
        assertEquals(1f, ar[0], 0f)
        IndependentBorderRows.row(layout, atlas, layout.aperture.top, photo, table, {}, ar)
        IndependentBorderRows.row(layout, atlas, layout.aperture.top, photo, table, {}, br)
        assertArrayEquals(ar, br, 0f)
        assertEquals(2f, ar[index], 0f)
    }
}
