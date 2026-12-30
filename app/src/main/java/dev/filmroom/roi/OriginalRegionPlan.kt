package dev.filmroom.roi

import dev.filmroom.engine.DetailRect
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

// Index zero contains the first center patch. The other columns and rows
// extend in both directions at a fixed pitch, including clipped image edges.
private fun index(pixel:Int,origin:Int,center:Int,step:Int)=when {
    pixel<origin -> -1-(origin-1-pixel)/step
    pixel<origin+center -> 0
    else -> 1+(pixel-origin-center)/step
}
private fun edge(i:Int,origin:Int,center:Int,step:Int)=
    if(i<=0)origin+i*step else origin+center+(i-1)*step
private fun OriginalRegionGrid.column(x:Int)=index(x,anchor?.x ?: 0,anchor?.width ?: coreWidth,coreWidth)
private fun OriginalRegionGrid.row(y:Int)=index(y,anchor?.y ?: 0,anchor?.height ?: coreHeight,coreHeight)
private fun OriginalRegionGrid.xEdge(x:Int)=edge(x,anchor?.x ?: 0,anchor?.width ?: coreWidth,coreWidth)
private fun OriginalRegionGrid.yEdge(y:Int)=edge(y,anchor?.y ?: 0,anchor?.height ?: coreHeight,coreHeight)
private fun OriginalRegionGrid.cell(key:RenderKey,x:Int,y:Int):PixelRect? {
    val l=maxOf(0,xEdge(x))
    val t=maxOf(0,yEdge(y))
    val r=minOf(key.virtualFullWidth,xEdge(x+1))
    val b=minOf(key.virtualFullHeight,yEdge(y+1))
    return if(l<r && t<b)PixelRect(l,t,r,b) else null
}

internal fun OriginalRegionGrid.cellCount(r:PixelRect):Long {
    val columns=column(r.right-1)-column(r.left)+1
    val rows=row(r.bottom-1)-row(r.top)+1
    return columns.toLong()*rows
}

internal fun OriginalRegionGrid.centerCell(key:RenderKey,r:PixelRect)=
    checkNotNull(cell(key,column(r.left+r.width/2),row(r.top+r.height/2)))

/** The price of a settled view and two quarter-width pans on one axis. */
private class AxisCost(start:Int,size:Int,private val limit:Int,private val step:Int,
                       private val origin:Int,private val core:Int,private val pad:Int) {
    private fun at(x:Int)=index(x,origin,core,step)
    private val first=at(start)
    private val last=at(start+size-1)
    val cells=last-first+1
    private val before=maxOf(0,start-size/4)
    private val after=minOf(limit-size,start+size/4)
    val pans=at(before+size-1)-at(before)+1+at(after+size-1)-at(after)+1
    val additions=first-at(before)+at(after+size-1)-last
    private fun extent(i:Int)=minOf(limit,edge(i+1,origin,core,step)+pad)-maxOf(0,edge(i,origin,core,step)-pad)
    val expanded get()=(first..last).sumOf { extent(it).toLong() }
    val center=extent(at(start+size/2))
    val display=size+2*cells-(if(start==0)1 else 0)-(if(start+size==limit)1 else 0)
}

/** An even number of columns can put the true Canvas center exactly on a
 * seam. Give the positive side one less column only if the center still
 * has a safe margin on both sides, otherwise keep the patch centered. */
private fun centerOrigin(start:Int,size:Int,limit:Int,core:Int,step:Int):Int {
    val middle=start+size/2
    val centered=middle-core/2
    val sides=(maxOf(0,size-core)+step-1)/step
    val shifted=start+size-core-sides/2*step
    val origin=if(shifted<=middle-16)maxOf(centered,shifted) else centered
    return origin.coerceIn(0,limit-core)
}

/** The proof remains reusable when it covers the center. If the prediction
 * missed, the replacement center stays inside the original execution area.
 * Only surrounding patches may use explicitly admitted extra pixels. */
internal fun OriginalRegionGrid.forFirstViewport(key:RenderKey,view:PixelRect,budget:Long):OriginalRegionGrid {
    val hint=placement ?: return this
    val width=key.virtualFullWidth
    val height=key.virtualFullHeight
    if(hint.halo !in 0..1024 || coreWidth !in 48..512 || coreHeight !in 48..512 ||
        cellCount(view)>MAX_VISIBLE_CELLS)return this
    val pad=hint.halo+1
    val border=2*pad
    if(coreWidth+border>width || coreHeight+border>height)return this
    val pixels=(coreWidth+border)*(coreHeight+border)
    val cap=hint.expandedPixelLimit ?: pixels
    if(cap<pixels)return this
    val wide=cap>pixels
    val proof=hint.proof.let{PixelRect(it.x,it.y,it.x+it.width,it.y+it.height)}
    val cx=view.left+view.width/2
    val cy=view.top+view.height/2
    val keepProof=cx in proof.left until proof.right && cy in proof.top until proof.bottom
    if(keepProof && !wide)return this
    val oldX=AxisCost(view.left,view.width,width,coreWidth,0,coreWidth,pad)
    val oldY=AxisCost(view.top,view.height,height,coreHeight,0,coreHeight,pad)
    // At a source edge keep the existing cheaper center and clipped halo.
    if(oldX.center*oldY.center<pixels)return this
    val hits=if(proof.intersects(view))1 else 0
    val misses=oldX.cells*oldY.cells-hits
    val work=oldX.expanded*oldY.expanded-hits*pixels
    val pans=oldX.pans*oldY.cells+oldY.pans*oldX.cells
    val added=oldX.additions*oldY.cells+oldY.additions*oldX.cells
    val minW=if(wide)coreWidth else coreWidth-coreWidth/6
    val maxW=if(wide)512 else minOf(512,coreWidth+coreWidth/6)
    val maxH=if(wide)512 else minOf(512,coreHeight+coreHeight/6)
    var best=this
    var bestCount=misses
    var bestAdded=added
    // On the patch-only ABI the native backend accepts a tight edge. Model
    // both the halo pixels and one setup cost per submission. The conservative
    // upper bound below is still used for admission, never this score.
    val setup=pixels/8L
    fun workScore(columns:Int,rows:Int,hit:Boolean,additions:Int):Long =
        (view.width+columns*border).toLong()*(view.height+rows*border) -
            (if(hit)pixels else 0) + (columns*rows-(if(hit)1 else 0))*setup + additions*setup/4
    var bestScore=workScore(oldX.cells,oldY.cells,hits==1,added)
    var bestMargin=0
    for(w in minW..maxW) {
        val h=minOf(maxH,cap/(w+border)-border)
        if(wide && h<coreHeight)break
        if(!wide && (abs(h-coreHeight)*6>coreHeight || w*h*100<coreWidth*coreHeight*98))continue
        val cw=if(wide)coreWidth else w
        val ch=if(wide)coreHeight else h
        val left=if(keepProof)proof.left else centerOrigin(view.left,view.width,width,cw,w)
        val top=if(keepProof)proof.top else centerOrigin(view.top,view.height,height,ch,h)
        val x=AxisCost(view.left,view.width,width,w,left,cw,pad)
        val y=AxisCost(view.top,view.height,height,h,top,ch,pad)
        val count=x.cells*y.cells-(if(keepProof)1 else 0)
        if(count>=misses || (!patchOnly && count>bestCount) || count.toLong()*(w+border)*(h+border)>work)continue
        if(4L*x.display*y.display>budget || x.pans*y.cells+y.pans*x.cells>pans)continue
        val extra=x.additions*y.cells+y.additions*x.cells
        val margin=minOf(cx-left,left+cw-1-cx,cy-top,top+ch-1-cy)
        if(4*count+extra>4*misses+added)continue
        val score=workScore(x.cells,y.cells,keepProof,extra)
        if(patchOnly && (score>bestScore || (score==bestScore && count>bestCount)))continue
        if((!patchOnly || score==bestScore) && count==bestCount &&
            (extra>bestAdded || (extra==bestAdded && margin<=bestMargin)))continue
        bestScore=score
        best=OriginalRegionGrid(w,h,null,DetailRect(left,top,cw,ch),patchOnly)
        bestCount=count
        bestAdded=extra
        bestMargin=margin
    }
    return best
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
    val left=column(view.left)
    val right=column(view.right-1)
    val top=row(view.top)
    val bottom=row(view.bottom-1)
    val cx=column(view.left+view.width/2)
    val cy=row(view.top+view.height/2)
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
        val cell=cell(key,x,y) ?: return
        near+=Candidate(cell,ahead,distance,gap)
    }
    for(y in top..bottom) {
        add(left-1,y,-sx,abs(y-cy),view.left-xEdge(left))
        add(right+1,y,sx,abs(y-cy),xEdge(right+1)-view.right)
    }
    for(x in left..right) {
        add(x,top-1,-sy,abs(x-cx),view.top-yEdge(top))
        add(x,bottom+1,sy,abs(x-cx),yEdge(bottom+1)-view.bottom)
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
    key:RenderKey,visible:PixelRect,budget:Long,previous:PixelRect?=null,cached:(PixelRect)->PixelRect?
):List<OriginalPatch>? {
    val xs=column(visible.left)..column(visible.right-1)
    val ys=row(visible.top)..row(visible.bottom-1)
    val count=cellCount(visible)
    if(count>MAX_VISIBLE_CELLS)return null
    val patches=ArrayList<OriginalPatch>(count.toInt())
    var spare=budget
    for(y in ys)for(x in xs) {
        val cell=checkNotNull(cell(key,x,y))
        val clipped=PixelRect(maxOf(cell.left,visible.left),maxOf(cell.top,visible.top),
            minOf(cell.right,visible.right),minOf(cell.bottom,visible.bottom))
        spare-=clipped.outputBytes(key)
        if(spare<0)return null
        patches+=OriginalPatch(cell,clipped)
    }
    // The actual center wins even when the prewarm prediction was off-center.
    val cx=column(visible.left+visible.width/2)
    val cy=row(visible.top+visible.height/2)
    fun distance(p:OriginalPatch):Long {
        val x=(column(p.cell.left)-cx).toLong()
        val y=(row(p.cell.top)-cy).toLong()
        return x*x+y*y
    }
    patches.sortWith { a,b -> distance(a).compareTo(distance(b)) }
    // Pin reusable outputs before spending slack on complete edge cells for the next pan.
    val keep=BooleanArray(patches.size)
    var overlap=false
    for(i in patches.indices) {
        val p=patches[i]
        val old=cached(p.cell) ?: continue
        if(old.intersects(visible))overlap=true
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
        if(patchOnly && i!=0) {
            // A stationary zoom does not need the invisible end of a cell.
            // Spend spare bytes in the direction of actual motion. Retain a
            // small margin for tiny pans to avoid recomputing near-full edges.
            val forward=previous!=null && (
                (visible.left<previous.left && p.cell.left<visible.left) ||
                (visible.right>previous.right && p.cell.right>visible.right) ||
                (visible.top<previous.top && p.cell.top<visible.top) ||
                (visible.bottom>previous.bottom && p.cell.bottom>visible.bottom))
            if(!forward && p.output.width*p.output.height*8 < p.cell.width*p.cell.height*7)continue
        }
        val extra=p.cell.outputBytes(key)-p.output.outputBytes(key)
        if(extra<=spare) {
            spare-=extra
            patches[i]=OriginalPatch(p.cell,p.cell)
        }
    }
    // A pan leaves gaps in a spiral. Fill the closest missing patches first.
    if(patchOnly && overlap && patches.size>2) {
        // For gaps at equal center distance choose the nearest previous
        // uncached source window. Reused bitmaps do not shift that window.
        var last:PixelRect?=null
        for(i in patches.indices) {
            if(keep[i])continue
            val prior=last
            if(prior!=null) {
                var nearest=i
                var best=Int.MAX_VALUE
                for(j in i..patches.lastIndex) {
                    if(distance(patches[j])!=distance(patches[i]))break
                    if(keep[j])continue
                    val cell=patches[j].output
                    val cost=abs(cell.left-prior.left)+abs(cell.top-prior.top)
                    if(cost<best){best=cost;nearest=j}
                }
                if(nearest!=i)java.util.Collections.swap(patches,i,nearest)
            }
            last=patches[i].output
        }
        return patches
    }
    if((anchor!=null && overlap) || xs.first==xs.last || ys.first==ys.last)return patches
    // Preserve all cache and edge-budget choices above. The native source window
    // retains one expanded tile, so crossing the center between opposite cells
    // repeatedly would discard most of its overlap. Mirror toward the longer
    // half on each axis to keep even-sized outer rings continuous as well.
    val sx=if(cx-xs.first>xs.last-cx)-1 else 1
    val sy=if(cy-ys.first>ys.last-cy)-1 else 1
    fun rank(p:OriginalPatch)=spiralIndex((column(p.cell.left)-cx)*sx,(row(p.cell.top)-cy)*sy)
    patches.sortWith { a,b -> rank(a).compareTo(rank(b)) }
    return patches
}
