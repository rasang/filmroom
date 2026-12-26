package dev.filmroom.ui

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.util.LruCache
import dev.filmroom.crop.CropPreview
import dev.filmroom.crop.CropSnapshot
import dev.filmroom.model.CropSettings
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** One immutable, ungraded import for the lifetime of an expanded picker. */
internal class FilmPickerPhoto(
    private val original:Bitmap, private val canonicalWidth:Int, private val canonicalHeight:Int,
    private val crop:CropSettings
) {
    suspend fun pixels(edge:Int):IntArray {
        val job=currentCoroutineContext()
        val frame=CropSnapshot.create(original.width,original.height,canonicalWidth,canonicalHeight,crop)
        val photo=if(frame.isIdentity)original else CropPreview.compose(original,frame){job.ensureActive()}
        try {
            val side=minOf(photo.width,photo.height)
            val left=(photo.width-side)/2;val top=(photo.height-side)/2
            val tile=Bitmap.createBitmap(edge,edge,Bitmap.Config.ARGB_8888)
            try {
                Canvas(tile).drawBitmap(photo,Rect(left,top,left+side,top+side),Rect(0,0,edge,edge),
                    Paint(Paint.FILTER_BITMAP_FLAG))
                return IntArray(edge*edge).also {tile.getPixels(it,0,edge,0,0,edge,edge)}
            } finally {tile.recycle()}
        } finally {if(photo!==original)photo.recycle()}
    }
}

/** A single cancellable worker. Changing the viewport replaces pending work instead of
 * queuing every card crossed during a fling. No source bitmap or rendered tile is global. */
internal class FilmPickerPreviews(assets:AssetManager,photo:FilmPickerPhoto) {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val changes=Channel<Unit>(Channel.CONFLATED)
    private val cache=LruCache<String,Bitmap>(36)
    private var wanted=emptyList<FilmStockCard>()

    private val failed = mutableSetOf<String>()

    init {
        scope.launch {
            var worker: Worker? = null
            for(signal in changes) {
                while(isActive) {
                    val card=wanted.firstOrNull { it.thumbnail==null && it.stockId !in failed } ?: break
                    val id=card.stockId
                    try {
                        val source=worker ?: withContext(Dispatchers.Default) {
                            Worker(photo.pixels(EDGE),colors(assets))
                        }.also { worker=it }
                        check(source.knows(id))
                        val image=cache.get(id) ?: withContext(Dispatchers.Default){source.make(id)}
                        ensureActive()
                        cache.put(id,image)
                        if(card in wanted) card.thumbnail=image
                    } catch(cancelled:CancellationException) {throw cancelled}
                      catch(_:Exception) { failure(id,worker==null) }
                      catch(_:OutOfMemoryError) { cache.evictAll();failure(id,true) }
                }
            }
        }
    }
    private fun failure(id:String,shared:Boolean) {
        failed.add(id)
        for(card in wanted) if(card.thumbnail==null && (shared || card.stockId==id)){
            failed.add(card.stockId)
            bind(card)
        }
    }
    private fun bind(card:FilmStockCard) {
        if(card.stockId !in failed){card.retry=null;return}
        card.retry={
            failed.remove(card.stockId)
            card.retry=null
            changes.trySend(Unit)
            Unit
        }
    }
    fun show(cards:List<FilmStockCard>){
        if(wanted==cards)return
        for(card in wanted)if(card !in cards){card.thumbnail=null;card.retry=null}
        wanted=cards
        for(card in cards)if(card.thumbnail==null){card.thumbnail=cache.get(card.stockId);bind(card)}
        changes.trySend(Unit)
    }

    fun close(){
        scope.cancel()
        changes.close()
        for(card in wanted){card.thumbnail=null;card.retry=null}
        wanted=emptyList()
        cache.evictAll()
    }

    private class Worker(val original:IntArray,val colors:FilmPickerColors) {
        private val points=FilmPickerColors.prepare(original)
        private val buffer=IntArray(original.size)
        fun knows(id:String)=id=="none" || id in colors.ids
        fun make(id:String):Bitmap {
            if(id!="none")colors.render(id,points,buffer)
            return Bitmap.createBitmap(if(id=="none")original else buffer,EDGE,EDGE,Bitmap.Config.ARGB_8888)
        }
    }

    companion object {
        private const val EDGE=192
        // About 2.3 MiB shared by all openings. Only stock data, never photo data.
        private var bank:FilmPickerColors?=null
        @Synchronized private fun colors(assets:AssetManager):FilmPickerColors =
            bank ?: FilmPickerColors.read(assets.open("film-picker.lut")).also{bank=it}
    }
}
