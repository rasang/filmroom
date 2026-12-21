package dev.filmroom.border

import dev.filmroom.model.CompositionTransform
import dev.filmroom.model.EditorState
import dev.filmroom.presets.PresetQrCodec
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk=[29], application=android.app.Application::class)
class IndependentBorderPersistenceTest {
    @Test fun frozenSnapshotAndSmallerThumbnailKeepSelectionAfterEditorSwitch() {
        val start=IndependentBorderSelection.Template(IndependentBorderTemplate.SOLID_SQUARES_135,frame=27,modelMark="TEST 200")
        val screenshot=BorderSnapshot.independent(start,3000,2000,6000,4000,CompositionTransform())
        val restored=BorderSnapshot.fromJson(screenshot.json())
        assertEquals(screenshot,restored)
        val editor=EditorState().selectIndependentBorder(start).selectIndependentBorder(
            IndependentBorderSelection.Template(IndependentBorderTemplate.SINGLE_RAIL_120))
        assertNotEquals(editor.independentBorder,restored.independentSelection)
        val thumbnail=BorderSnapshot.independent(checkNotNull(restored.independentSelection),960,640,6000,4000,restored.composition)
        assertEquals(27,thumbnail.independentSelection?.frame)
        assertEquals("TEST 200",thumbnail.independentSelection?.modelMark)
        assertEquals(restored.assetVersion,thumbnail.assetVersion)
    }

    @Test fun legacySnapshotDoesNotGainIndependentVersion() {
        val legacy=BorderSnapshot.fixed135("kodak_portra_400","old-test",1440,960)
        val bytes=legacy.json()
        assertFalse(JSONObject(bytes).has("independentBorder"))
        assertEquals(bytes,BorderSnapshot.fromJson(bytes).json())
        assertNull(BorderSnapshot.fromJson(bytes).independentSelection)
    }

    @Test fun importedHistoricalV1AndV2QrKeepTheirStockEdgeState() {
        fun legacy(file:String)=PresetQrCodec.decode(checkNotNull(
            javaClass.getResourceAsStream("/presets/$file")).bufferedReader().use{it.readText().trimEnd('\r','\n')}).parameters
        val v1=legacy("qr-v1-code54.txt")
        val plain=legacy("qr-v2-code55-default.txt")
        val stock=legacy("qr-v2-code55-all-fields.txt")
        for(x in listOf(v1,plain,stock))assertNull(x.independentBorder)
        assertFalse(plain.filmBorder)
        assertTrue(stock.filmBorder)
        assertEquals("kodak_gold_200",v1.filmStock)
    }

    @Test fun v2ExtensionRoundTripsWithoutNewFixedSlots() {
        for(selection in listOf(
            IndependentBorderSelection.Off,
            IndependentBorderSelection.Template(IndependentBorderTemplate.SOLID_SQUARES_135,frame=29,modelMark=""),
            IndependentBorderSelection.Template(IndependentBorderTemplate.DOUBLE_RAIL_120,frame=27,shortMark="AB")
        )){
            val state=EditorState().selectIndependentBorder(selection)
            val qr=PresetQrCodec.encode("Template",state)
            assertTrue(qr.startsWith(PresetQrCodec.COMPACT_PREFIX))
            assertEquals(state,PresetQrCodec.decode(qr).parameters)
        }
    }

    @Test fun templateIdentityMismatchCannotBeRestored() {
        val s=BorderSnapshot.independent(IndependentBorderSelection.Template(IndependentBorderTemplate.SIMPLE_135),
            1500,1000,1500,1000,CompositionTransform())
        val wrong=JSONObject(s.json()).put("assetVersion","independent-v1-03-square")
        assertTrue(runCatching{BorderSnapshot.fromJson(wrong.toString())}.isFailure)
    }
}
