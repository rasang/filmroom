package dev.filmroom

import dev.filmroom.diagnostics.FotuVulkanOperation
import dev.filmroom.diagnostics.SafeInfo
import dev.filmroom.fotufilm.EditorEngine
import dev.filmroom.fotufilm.FotuCatalog
import dev.filmroom.fotufilm.FotuSettings
import dev.filmroom.model.EditorState
import dev.filmroom.presets.PresetQrCodec
import dev.filmroom.presets.SavedPresetStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29])
class FotuIntegrationHostTest {
    @Test fun vulkanFailureDetailsRoundTripWithoutDriverText() {
        val info = SafeInfo(
            fotuVulkanError = -1,
            fotuVulkanOperation = FotuVulkanOperation.CREATE_COMPUTE_PIPELINE,
            fotuVkResult = -13,
            fotuVulkanKernelId = 0x125ab4,
        )
        assertEquals(info, SafeInfo.parse(info.fields()))
        val filtered = SafeInfo.parse(mapOf(
            "fotuVulkanOperation" to "arbitrary driver message",
            "fotuVkResult" to "12345",
            "fotuVulkanKernelId" to "16777216",
        ))
        assertNull(filtered.fotuVulkanOperation)
        assertNull(filtered.fotuVkResult)
        assertNull(filtered.fotuVulkanKernelId)
    }

    @Test fun legacyRecipeStaysFilmroomAndFotuDraftSurvivesSwitching() {
        val original = EditorState(filmExposure = -0.75f)
        val legacy = EditorState.fromJson(original.json())
        assertEquals(EditorEngine.FILMROOM, legacy.editorEngine)
        val fotu = FotuSettings.DEFAULT.setting(FotuSettings.sliderById.getValue("ev"),1.25f)
        val switched = original.copy(editorEngine=EditorEngine.FOTUFILM,fotufilm=fotu)
        val frozen = EditorState.fromJson(switched.json())
        val restored = EditorState.fromJson(switched.copy(editorEngine=EditorEngine.FILMROOM).json())
        assertEquals(frozen,switched)
        assertEquals(1.25f,restored.fotufilm.value("ev"),0f)
        assertEquals(-0.75f,restored.filmExposure,0f)
        assertEquals(EditorEngine.FILMROOM,restored.editorEngine)
        assertEquals(EditorEngine.FOTUFILM,frozen.editorEngine)
    }

    @Test fun savedAndSharedRecipesKeepTheirOwnEngineAndValues() {
        val context=RuntimeEnvironment.getApplication()
        val file=File(context.cacheDir,"fotu-recipe-test.json").apply{delete()}
        val store=SavedPresetStore(file)
        val stock=FotuSettings.DEFAULT.selectMedium("vision-2383")
            .setting(FotuSettings.sliderById.getValue("grade-lift"),0.2f)
        val p=EditorState(editorEngine=EditorEngine.FOTUFILM,fotufilm=stock)
        val record=store.save("Fotu print",p)
        assertEquals(EditorEngine.FOTUFILM,record.editorEngine)
        assertEquals(p,record.parameters())
        val code=PresetQrCodec.encode(record.name,p)
        assertTrue(code.startsWith("FILMROOM:3:"))
        assertEquals(p,PresetQrCodec.decode(code).parameters)
        val switched=p.copy(editorEngine=EditorEngine.FILMROOM)
        val legacy=PresetQrCodec.encode("Filmroom",switched)
        assertTrue(legacy.startsWith(PresetQrCodec.COMPACT_PREFIX))
        assertEquals(EditorState(),PresetQrCodec.decode(legacy).parameters)
    }

    @Test fun everyFotuControlIsIncludedInItsSnapshot() {
        for (slider in FotuSettings.sliders) {
            val value=if(slider.default==slider.range.endInclusive)slider.range.start else slider.range.endInclusive
            val state=FotuSettings.DEFAULT.setting(slider,value)
            assertEquals(state,FotuSettings.read(state.json()))
            assertEquals(value,state.json().getJSONObject("values").getDouble(slider.id).toFloat(),0f)
        }
        for (choice in FotuSettings.choices) for ((option,_) in choice.options) {
            val state=FotuSettings.DEFAULT.choosing(choice,option)
            assertEquals(option,FotuSettings.read(state.json()).choice(choice))
        }
    }

    @Test fun calibratedMediaAndDynamicControlsHaveNativeEntries() {
        val context=RuntimeEnvironment.getApplication()
        org.junit.Assume.assumeTrue(context.assets.list("fotufilm").orEmpty().contains("catalog.json"))
        val definitions=FotuCatalog.stocks(context)
        assertEquals(47,definitions.size)
        val portra=definitions.first{it.id=="portra400"}
        assertTrue("vision-2383" in portra.media)
        assertFalse("vision-2383" in definitions.first{it.id=="provia100f"}.media)
        val settings=FotuSettings.DEFAULT.selectMedium("vision-2383")
            .setting(FotuSettings.sliderById.getValue("halation"),2f)
            .setting(FotuSettings.sliderById.getValue("fringe"),0.2f)
        val args=FotuCatalog.arguments(context,context.filesDir,settings)
        assertTrue(args[0].endsWith("/cfg/portra400/vision-2383/"))
        assertTrue(args.asList().windowed(2).contains(listOf("--paper","paper_vision_2383.bin")))
        assertTrue(args.asList().windowed(2).contains(listOf("--physmul","halationSigmaMM_2=2.0")))
        assertTrue(args.asList().windowed(2).contains(listOf("--fringe-radius","100.0")))
        assertEquals("screen",settings.selectStock(definitions.first{it.id=="provia100f"}).medium)
    }
}
