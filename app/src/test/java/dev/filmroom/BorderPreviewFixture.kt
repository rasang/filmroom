package dev.filmroom

import android.graphics.Bitmap
import dev.filmroom.border.BorderCatalog
import dev.filmroom.model.EditorState
import dev.filmroom.io.PhotoSource

/** Identity scientific stub with the current pre-imaging delivery contract.
 * Real snapshot/catalog/compositor remain active; no native film-colour claim. */
internal suspend fun toolbarPreview(source:Bitmap,params:EditorState,photo:PhotoSource?):Bitmap =
    toolbarPreview(source,params,photo,BorderCatalog)

/** Share one archived source for both pre-imaging and post-composition.
 * Keep the cache across rotation, then release the atlas with the model. */
internal fun installArchivedToolbarPreview(vm:EditorViewModel) {
    val archived=ArchivedToolbarBorders(vm.borderMemorySnapshot)
    vm.addCloseable(archived)
    vm.borderProvider=archived
    vm.renderPreview={source,params,photo,_->toolbarPreview(source,params,photo,archived)}
}

private suspend fun toolbarPreview(source:Bitmap,params:EditorState,photo:PhotoSource?,
                                   borders:dev.filmroom.border.BorderProvider):Bitmap {
    if(!params.preImagingBorder)return source.copy(Bitmap.Config.ARGB_8888,false)
    val original=checkNotNull(photo)
    val presentation=checkNotNull(kotlinx.coroutines.currentCoroutineContext()[dev.filmroom.engine.PreviewPresentationContext])
    return dev.filmroom.border.BorderPreview.owned {
        val border=dev.filmroom.border.PreImagingInput.snapshot(params,source.width,source.height,
            original.originalWidth,original.originalHeight)
        val raster=borders.resolve(border)
        dev.filmroom.border.BorderPreview.compose(source,border,raster).also{presentation.border=border}
    }
}
