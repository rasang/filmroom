package dev.filmroom

import android.graphics.Bitmap
import dev.filmroom.border.BorderCatalog
import dev.filmroom.model.EditorState
import dev.filmroom.io.PhotoSource

/** Identity scientific stub with the current pre-imaging delivery contract.
 * Real snapshot/catalog/compositor remain active; no native film-colour claim. */
internal suspend fun toolbarPreview(source:Bitmap,params:EditorState,photo:PhotoSource?):Bitmap {
    if(!params.preImagingBorder)return source.copy(Bitmap.Config.ARGB_8888,false)
    val original=checkNotNull(photo)
    val presentation=checkNotNull(kotlinx.coroutines.currentCoroutineContext()[dev.filmroom.engine.PreviewPresentationContext])
    return dev.filmroom.border.BorderPreview.owned {
        val border=dev.filmroom.border.PreImagingInput.snapshot(params,source.width,source.height,
            original.originalWidth,original.originalHeight)
        val raster=BorderCatalog.resolve(border)
        dev.filmroom.border.BorderPreview.compose(source,border,raster).also{presentation.border=border}
    }
}
