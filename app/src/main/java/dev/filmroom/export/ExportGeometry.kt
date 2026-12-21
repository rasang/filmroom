package dev.filmroom.export

import dev.filmroom.border.BorderCatalog
import dev.filmroom.border.BorderProvider
import dev.filmroom.border.BorderSnapshot
import dev.filmroom.crop.CropSnapshot
import dev.filmroom.model.EditorState

internal class ExportGeometry private constructor(val border: BorderSnapshot?, val crop: CropSnapshot?) {
    val outputWidth get() = border?.outputWidth ?: requireNotNull(crop).outputWidth
    val outputHeight get() = border?.outputHeight ?: requireNotNull(crop).outputHeight

    companion object {
        fun freeze(parameters: EditorState, width: Int, height: Int, canonicalWidth: Int, canonicalHeight: Int,
                   provider: BorderProvider = BorderCatalog): ExportGeometry {
            val independent=parameters.independentBorder as? dev.filmroom.border.IndependentBorderSelection.Template
            if(independent!=null) {
                val border=BorderSnapshot.independent(independent,width,height,canonicalWidth,canonicalHeight,parameters.crop.transform)
                provider.verifySnapshot(border)
                return ExportGeometry(border,null)
            }
            val stock = if (parameters.filmBorder)
                BorderCatalog.frameStock(parameters.filmStock, parameters.paperStock, parameters.outputRoute) else null
            val border = stock?.let {
                provider.snapshot(it, width, height, canonicalWidth, canonicalHeight, parameters.composition,
                    parameters.negativeWhiteHoles, parameters.outputRoute, parameters.effectiveMediumFormat,
                    parameters.effectiveMediumPortrait)
            }
            val crop = if (border == null) CropSnapshot.create(width, height, canonicalWidth, canonicalHeight, parameters.crop) else null
            return ExportGeometry(border, crop)
        }
    }
}
