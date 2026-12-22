package dev.filmroom.border

import dev.filmroom.model.CompositionTransform
import dev.filmroom.model.EditorState
import dev.filmroom.imprint.ImprintSettings
import dev.filmroom.presets.PresetQrCodec
import dev.filmroom.presets.PresetQrImage
import dev.filmroom.presets.SavedPresetStore
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk=[29], application=android.app.Application::class)
class IndependentBorderPersistenceTest {
    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun panelSelectionsSurvivePresetReopenAndQrImageImport() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val folder = java.nio.file.Files.createTempDirectory("border-recipes").toFile()
        val settings = ImprintSettings("contax_t2", corner = "top_left", size = 1.2, glow = .35,
            exposure = true, datePlacement = "edge", manualDateTime = "2025-08-17 12:34:56")
        var id = 0
        fun verify(choice: IndependentBorderSelection, stamp: ImprintSettings) {
            val state = EditorState(filmStock = "ilford_hp5_plus_400", imprint = stamp)
                .selectIndependentBorder(choice)
            val file = folder.resolve("recipes.json")
            val saved = SavedPresetStore(file).save("片边 ${++id}", state)
            val reopened = SavedPresetStore(file).list().single { it.id == saved.id }.parameters()
            assertEquals(state, reopened.forLiveSessionRestore())
            val qr = PresetQrImage.render(app, PresetQrCodec.encode(saved.name, reopened))
            try {
                val imported = PresetQrCodec.decode(PresetQrImage.decode(qr)).parameters
                assertEquals(state, imported.forLiveSessionRestore())
                assertEquals(state.resolvedIndependentBorder, imported.resolvedIndependentBorder)
            } finally { qr.recycle() }
        }
        try {
            verify(IndependentBorderSelection.Off, settings.copy(exposure = false))
            for (style in IndependentBorderTemplate.entries) {
                val sizes = if (style.isMedium) MediumFormat.entries else listOf(null)
                for (size in sizes) for (portrait in listOf(false, true)) {
                    val mark = when {
                        !portrait -> "MY ROLL"
                        style.isMedium -> ""
                        else -> null
                    }
                    val gates = if (style.isMedium) listOf(Format135.STANDARD) else Format135.entries
                    for (gate in gates) {
                        verify(IndependentBorderSelection.Template(style, frame = 28, modelMark = mark,
                            whiteHoles = !style.isMedium && !portrait, portrait = portrait, mediumFormat = size, format135 = gate),
                            if (portrait) settings.copy(manualDateTime = null, datePlacement = "photo") else settings)
                    }
                }
            }
        } finally { folder.deleteRecursively() }
    }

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
