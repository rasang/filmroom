package dev.filmroom.roi

import dev.filmroom.engine.OriginalRegionGrid
import kotlin.math.abs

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

/** Clockwise within each square ring. After the top-right corner the next
 * ring starts one step to its right. All offsets are bounded by the cell cap. */
private fun spiralIndex(x:Int,y:Int):Int {
    val r=maxOf(abs(x),abs(y))
    if(r==0)return 0
    val side=2*r
    val offset=when {
        x==r && y> -r -> r+y
        y==r -> side+r-x
        x== -r -> 2*side+r-y
        else -> 3*side+r+x
    }
    return (side-1)*(side-1)+offset-1
}

/** Full cells just outside the visible grid. Prefer the leading edge of a settled
 * pan, otherwise spread work across all four sides, nearest crossing first.
 * The caller selects a small subset that fits the unused display budget. */
internal fun OriginalRegionGrid.neighbours(
    key:RenderKey,view:PixelRect,previous:PixelRect?
):List<PixelRect> {
    if(cellCount(view)>MAX_VISIBLE_CELLS)return emptyList()
    val left=view.left/coreWidth
    val right=(view.right-1)/coreWidth
    val top=view.top/coreHeight
    val bottom=(view.bottom-1)/coreHeight
    val cx=(view.left+view.width/2)/coreWidth
    val cy=(view.top+view.height/2)/coreHeight
    // Use the displacement since the last complete draw, not the tiny last
    // gesture delta. Suppress minor jitter perpendicular to the main axis.
    val last=previous ?: view
    val dx=view.left+view.right-last.left-last.right
    val dy=view.top+view.bottom-last.top-last.bottom
    fun heading(delta:Int,other:Int,core:Int)=
        if(abs(delta)*2<abs(other) || abs(delta)*4<core)0 else delta.compareTo(0)
    val sx=heading(dx,dy,coreWidth)
    val sy=heading(dy,dx,coreHeight)
    data class Candidate(val cell:PixelRect,val ahead:Int,val distance:Int,val gap:Int)
    val near=ArrayList<Candidate>()
    fun add(x:Int,y:Int,ahead:Int,distance:Int,gap:Int) {
        val l=x*coreWidth
        val t=y*coreHeight
        if(l !in 0 until key.virtualFullWidth || t !in 0 until key.virtualFullHeight)return
        val cell=PixelRect(l,t,minOf(l+coreWidth,key.virtualFullWidth),minOf(t+coreHeight,key.virtualFullHeight))
        near+=Candidate(cell,ahead,distance,gap)
    }
    for(y in top..bottom) {
        add(left-1,y,-sx,abs(y-cy),view.left-left*coreWidth)
        add(right+1,y,sx,abs(y-cy),(right+1)*coreWidth-view.right)
    }
    for(x in left..right) {
        add(x,top-1,-sy,abs(x-cx),view.top-top*coreHeight)
        add(x,bottom+1,sy,abs(x-cx),(bottom+1)*coreHeight-view.bottom)
    }
    if(sx!=0 && sy!=0)add(if(sx>0)right+1 else left-1,if(sy>0)bottom+1 else top-1,1,0,0)
    near.sortWith(compareByDescending<Candidate>{it.ahead}.thenBy{it.distance}.thenBy{it.gap})
    return near.map{it.cell}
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
    // A single row or column has no ring to follow. Keep its nearest-first order.
    if(xs.first==xs.last || ys.first==ys.last)return patches
    // Preserve all cache and edge-budget choices above. The native source window
    // retains one expanded tile, so crossing the center between opposite cells
    // repeatedly would discard most of its overlap. Mirror toward the longer
    // half on each axis to keep even-sized outer rings continuous as well.
    val sx=if(cx-xs.first>xs.last-cx)-1 else 1
    val sy=if(cy-ys.first>ys.last-cy)-1 else 1
    fun rank(p:OriginalPatch)=spiralIndex((p.cell.left/coreWidth-cx)*sx,(p.cell.top/coreHeight-cy)*sy)
    patches.sortWith { a,b -> rank(a).compareTo(rank(b)) }
    return patches
}
