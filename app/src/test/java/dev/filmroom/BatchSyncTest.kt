package dev.filmroom

import dev.filmroom.border.Format135
import dev.filmroom.border.IndependentBorderSelection
import dev.filmroom.border.IndependentBorderSelection.Template
import dev.filmroom.border.IndependentBorderTemplate
import dev.filmroom.border.MediumFormat
import dev.filmroom.imprint.ImprintSettings
import dev.filmroom.model.*
import org.junit.Assert.*
import org.junit.Test

class BatchSyncTest {
    private fun sync(source: EditorState, target: EditorState, vararg keys: String) =
        BatchSync.merge(source, target, keys.toSet(), 2000, 3000)

    @Test fun allowlistIsUniqueAndNeverIncludesLocalOrExportData() {
        assertEquals(listOf(7,6,12,12,5,26,11,8,6,6), BatchSync.groups.map { it.fields.size })
        assertEquals(99, BatchSync.fields.size)
        assertTrue(BatchSync.fields.keys.intersect(setOf("useGpu", "outputColorSpace", "imprint.manualDateTime",
            "composition.targetAspect", "filmBorder", "filmBorderStage", "shortMark")).isEmpty())
        val source = EditorState(
            useGpu = false, outputColorSpace = "Display P3", outputGamut = false,
            imprint = ImprintSettings(dateStyle = "canon_luna", manualDateTime = "2025-09-12 01:02:03"),
            filmExposure = 1.2f, profileCorrections = false
        )
        val target = EditorState(imprint = ImprintSettings(manualDateTime = "2023-03-04 05:06:07"))
        val result = BatchSync.merge(source, target, BatchSync.fields.keys, 1200, 1600)
        assertEquals(source.copy(useGpu = target.useGpu, outputColorSpace = target.outputColorSpace,
            imprint = source.imprint.copy(manualDateTime = target.imprint.manualDateTime)), result)
        assertSame(target, sync(source, target))
        assertSame(source, BatchSync.merge(source, source, BatchSync.fields.keys, 1000, 1000))
    }

    @Test fun modelMarksNeverTransferLegacyShortCodes() {
        val template = Template(IndependentBorderTemplate.DOUBLE_RAIL_120, modelMark="NEW", shortMark="PRIVATE")
        val source = EditorState().selectIndependentBorder(template)
        val target = EditorState().selectIndependentBorder(template.copy(modelMark="OLD", shortMark="LOCAL"))
        val result = sync(source, target, "independentBorder.modelMark")
        assertEquals("NEW", result.activeIndependentBorder!!.modelMark)
        assertNull(result.activeIndependentBorder!!.shortMark)
        assertEquals("LOCAL", sync(source, target, "independentBorder.frame").activeIndependentBorder!!.shortMark)
        assertEquals("PRIVATE", source.activeIndependentBorder!!.shortMark)
    }

    @Test fun partsAreIndependentEvenWhenAnotherSwitchMakesThemDormant() {
        val target = EditorState(autoExposure = true, metering = "median", diffusionFilter = "pro_mist")
        val source = EditorState(autoExposure = true, metering = "partial", diffusionStrength = .86f,
            grain = 1.8f, filmExposure = 1f)
        assertEquals(target.copy(diffusionStrength = .86f), sync(source, target, "diffusionStrength"))
        assertEquals(target.copy(metering = "partial"), sync(source, target, "autoExposure"))
        assertEquals(target.copy(autoExposure = false), sync(source.copy(autoExposure = false), target, "autoExposure"))
        assertEquals(target.copy(filmExposure = 1f, grain = 1.8f), sync(source, target, "grain", "filmExposure"))
    }

    @Test fun allTemplatesMergeWithoutInvalidHolesOrInkAndCanBeUndone() {
        for (style in IndependentBorderTemplate.entries) {
            val source = EditorState().selectIndependentBorder(Template(
                style, modelMark = "", frame = 99, portrait = true,
                format135 = if (style.isMedium) Format135.STANDARD else Format135.HALF))
            for (other in IndependentBorderTemplate.entries) {
                val target = EditorState().selectIndependentBorder(Template(other, modelMark = "FRAME", frame = 11))
                val result = BatchSync.merge(source, target, BatchSync.fields.keys, 600, 800)
                assertEquals(source.activeIndependentBorder, result.activeIndependentBorder)
                assertFalse(style.isMedium && result.activeIndependentBorder!!.whiteHoles)
                val history = EditHistory(target)
                history.update(result)
                history.undo()
                assertEquals(target, history.current)
                history.redo()
                assertEquals(result, history.current)
            }
        }
    }

    @Test fun draftsStayWithTheirPhotoAndAutoMarksDoNotBecomeBakedInText() {
        val source = EditorState().selectIndependentBorder(Template(IndependentBorderTemplate.SINGLE_RAIL_120))
        val original = Template(IndependentBorderTemplate.SIMPLE_135, modelMark = "PRINT", format135 = Format135.XPAN)
        val off = EditorState().selectIndependentBorder(IndependentBorderSelection.Off)
        val drafts = BorderDrafts(disabled = original, inactive120 = MediumFormat.MF67)
        val enabled = BatchSync.merge(source, off, setOf("independentBorder.enabled"), 1000, 1000, drafts)
        assertEquals(original, enabled.activeIndependentBorder)
        val marked = sync(source, enabled, "independentBorder.modelMark")
        assertNull(marked.activeIndependentBorder!!.modelMark)
        assertEquals(original.style, marked.activeIndependentBorder!!.style)
        assertEquals(off, sync(source, off, "independentBorder.style"))
        val disabled = sync(off, enabled, "independentBorder.enabled")
        assertEquals(off, disabled)
        assertEquals(original, drafts.transition(original, disabled.independentBorder).disabled)
    }

    @Test fun freeCropUsesTargetBoundsAndKeepsLegacyGeometryUntouched() {
        val source = EditorState(crop = CropSettings(CropMode.FREE,
            CompositionTransform(.2, .75, 3.0, 1.4, 4.0)))
        val target = EditorState(composition = CompositionTransform(zoom = 2.0))
        val result = sync(source, target, "crop.mode", "composition.center", "composition.zoom")
        assertEquals(CropMode.FREE, result.crop.mode)
        assertEquals(1.4, result.crop.transform.targetAspect!!, .0001)
        assertEquals(3.0, result.crop.transform.zoom, .0001)
        assertEquals(0.0, result.crop.transform.straightenDegrees, .0001)
        assertEquals(result.crop.transform.clamped(2000,3000), result.crop.transform)
        assertEquals(target.composition, result.composition)
        assertEquals(target, sync(source, target, "composition.center"))
    }
}
