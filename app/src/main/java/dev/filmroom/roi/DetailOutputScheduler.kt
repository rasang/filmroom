package dev.filmroom.roi

import dev.filmroom.diagnostics.DetailRetirementReason

/** A session chooses its budgeted output strategy once. Panning never upgrades or flips it. */
internal class DetailOutputScheduler(provider:TileProvider,regionOutput:Boolean,originalGrid:Boolean=false,
    grid:dev.filmroom.engine.OriginalRegionGrid?=null,onChanged:()->Unit):AutoCloseable {
    private val region=if(regionOutput)RegionScheduler(provider,
        byteBudget=when {
            !originalGrid -> 12L*1024*1024
            grid?.patchOnly==true -> dev.filmroom.engine.OriginalPatchBudget.DISPLAY_BYTES
            else -> dev.filmroom.engine.ORIGINAL_DETAIL_PIXELS*4
        },
        grid=if(originalGrid)grid else null,onChanged=onChanged) else null
    private val cells=if(regionOutput)null else TileScheduler(provider,onChanged=onChanged)
    private var demand:PixelRect?=null
    val key get()=region?.key ?: cells?.key
    val cacheBytes get()=region?.cacheBytes ?: cells?.cacheBytes ?: 0L
    val viewportRevision get()=region?.viewportRevision ?: cells?.viewportRevision ?: 0L
    val exportWaits get()=region?.exportWaits ?: 0L
    val runningCount get()=region?.runningCount ?: cells?.runningCount ?: 0
    val lastError get()=region?.lastError ?: cells?.lastError
    val lastFailure get()=region?.lastFailure ?: cells?.lastFailure
    val hasDemand get()=region?.hasDemand ?: (demand!=null)
    val drawableCount get()=region?.drawableCount ?: cells?.drawableCount ?: 0
    val ready get()=region?.ready ?: (cells?.allDrawnReady ?: false)
    fun update(key:RenderKey,rect:PixelRect?){
        demand=rect
        if(region!=null)region.update(key,rect) else cells!!.update(key,rect?.coveringCells(key) ?: emptyList())
    }
    fun yieldToInteraction(){region?.yieldToInteraction();cells?.setPaused(true)}
    fun setPaused(value:Boolean,reason:DetailRetirementReason=DetailRetirementReason.MOTION){
        region?.setPaused(value,reason);cells?.setPaused(value)
    }
    fun drawableTiles():List<TileResult> = region?.drawableTiles() ?: cells?.drawableTiles() ?: emptyList()
    fun onTileDrawn(tile:TileResult?=null){region?.onTileDrawn(tile)}
    fun onFrameDrawn(){region?.onFrameDrawn()}
    fun forEachDrawable(draw:(TileResult)->Unit){region?.forEachDrawable(draw);cells?.forEachDrawable(draw)}
    fun retire(reason:DetailRetirementReason){region?.retire(reason);cells?.close();demand=null}
    override fun close()=retire(DetailRetirementReason.CLOSED)
}
internal fun PixelRect.coveringCells(key:RenderKey):List<TileId> {
    if(width<=0 || height<=0)return emptyList()
    val cells=mutableListOf<TileId>()
    for(y in top/256..(bottom-1)/256)for(x in left/256..(right-1)/256)cells+=TileId(x,y)
    return cells.sortedBy{val r=it.rect(key);val dx=(r.left+r.right-left-right).toLong();val dy=(r.top+r.bottom-top-bottom).toLong();dx*dx+dy*dy}
}
