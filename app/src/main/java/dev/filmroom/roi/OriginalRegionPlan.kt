package dev.filmroom.roi

import dev.filmroom.engine.OriginalRegionGrid

/** The key never moves. A very large viewport may only afford the visible part of an edge cell. */
internal data class OriginalPatch(val cell:PixelRect,val output:PixelRect)

internal fun PixelRect.covers(other:PixelRect) =
    left<=other.left && top<=other.top && right>=other.right && bottom>=other.bottom

internal fun PixelRect.intersects(other:PixelRect) =
    left<other.right && top<other.bottom && right>other.left && bottom>other.top

internal fun PixelRect.outputBytes(key:RenderKey):Long {
    val sample=sampleRect(key)
    return sample.width.toLong()*sample.height*4
}

// Match the native per-request ceiling even when using one tight output.
internal const val MAX_VISIBLE_CELLS=128

internal fun OriginalRegionGrid.cellCount(r:PixelRect):Long {
    val columns=(r.right-1)/coreWidth-r.left/coreWidth+1
    val rows=(r.bottom-1)/coreHeight-r.top/coreHeight+1
    return columns.toLong()*rows
}

/**
 * Work is bounded even if a very large filter leaves almost no useful core. Null requests
 * the existing single-region path. Charge every real display gutter, including shared edges.
 */
internal fun OriginalRegionGrid.plan(
    key:RenderKey,visible:PixelRect,budget:Long,cached:(PixelRect)->PixelRect?
):List<OriginalPatch>? {
    val xs=visible.left/coreWidth..(visible.right-1)/coreWidth
    val ys=visible.top/coreHeight..(visible.bottom-1)/coreHeight
    val count=cellCount(visible)
    if(count>MAX_VISIBLE_CELLS)return null
    val patches=ArrayList<OriginalPatch>(count.toInt())
    var spare=budget
    for(y in ys)for(x in xs) {
        val cell=PixelRect(x*coreWidth,y*coreHeight,minOf((x+1)*coreWidth,key.virtualFullWidth),
            minOf((y+1)*coreHeight,key.virtualFullHeight))
        val clipped=PixelRect(maxOf(cell.left,visible.left),maxOf(cell.top,visible.top),
            minOf(cell.right,visible.right),minOf(cell.bottom,visible.bottom))
        spare-=clipped.outputBytes(key)
        if(spare<0)return null
        patches+=OriginalPatch(cell,clipped)
    }
    // The first cell is exactly the one used to prove the native backend during build.
    val cx=(visible.left+visible.width/2)/coreWidth
    val cy=(visible.top+visible.height/2)/coreHeight
    fun distance(p:OriginalPatch):Long {
        val x=(p.cell.left/coreWidth-cx).toLong()
        val y=(p.cell.top/coreHeight-cy).toLong()
        return x*x+y*y
    }
    patches.sortWith { a,b -> distance(a).compareTo(distance(b)) }
    // Pin reusable outputs before spending slack on complete edge cells for the next pan.
    val keep=BooleanArray(patches.size)
    for(i in patches.indices) {
        val p=patches[i]
        val old=cached(p.cell) ?: continue
        if(!old.covers(p.output))continue
        val extra=old.outputBytes(key)-p.output.outputBytes(key)
        if(extra<=spare) {
            spare-=extra
            patches[i]=OriginalPatch(p.cell,old)
            keep[i]=true
        }
    }
    for(i in patches.indices) {
        val p=patches[i]
        if(keep[i] || p.cell==p.output)continue
        val extra=p.cell.outputBytes(key)-p.output.outputBytes(key)
        if(extra<=spare) {
            spare-=extra
            patches[i]=OriginalPatch(p.cell,p.cell)
        }
    }
    return patches
}
