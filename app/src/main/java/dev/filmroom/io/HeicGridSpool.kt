package dev.filmroom.io

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive

/** Writes each complete original tile once. No full-size Bitmap or float array is created.
 * The caller exclusively owns a newly-created target and removes it on any failure.
 * Grid geometry is validated before construction; no missing/failed tile can be published.
 */
internal object HeicGridSpool {
    suspend fun write(plan:HeicGridInput.Plan,backend:HeicBackend,target:File,job:CoroutineContext,
        beforeTile:(Long)->Unit = {}) {
        check(target.isFile && target.length()==0L)
        val info=plan.info
        val expected=LinearRgb.byteCount(info.displayWidth,info.displayHeight)
        var written=0L
        RandomAccessFile(target,"rw").use { output ->
            output.setLength(expected)
            var scratch:ByteBuffer?=null
            var colorsRow=IntArray(0)
            repeat(plan.tileCount) { index ->
                job.ensureActive();beforeTile(written)
                plan.materialize(index) {job.ensureActive()}.use { tile ->
                    val cw=tile.validWidth;val ch=tile.validHeight
                    check(cw>0 && ch>0 && cw.toLong()*ch<=HeicGridInput.MAX_TILE_PIXELS)
                    val rotation=info.rotationDegreesClockwise
                    val dw=if(rotation%180==0)cw else ch
                    val dh=if(rotation%180==0)ch else cw
                    val dx=when(rotation){0->tile.x;90->info.encodedHeight-tile.y-ch;180->info.encodedWidth-tile.x-cw;270->tile.y;else->error("Invalid admitted rotation")}
                    val dy=when(rotation){0->tile.y;90->tile.x;180->info.encodedHeight-tile.y-ch;270->info.encodedWidth-tile.x-cw;else->error("Invalid admitted rotation")}
                    check(dx>=0 && dy>=0 && dx.toLong()+dw<=info.displayWidth && dy.toLong()+dh<=info.displayHeight)
                    val size=Math.multiplyExact(Math.multiplyExact(dw,dh),12)
                    val buffer=scratch?.takeIf{it.capacity()>=size}
                        ?: ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).also {scratch=it}
                    buffer.clear()
                    job[dev.filmroom.diagnostics.ImportObservation]?.memoryStage=dev.filmroom.diagnostics.ImportMemoryStage.HEIC_PLATFORM
                    backend.decode(tile.file,tile.info,job).use { pixels ->
                        if(pixels.width!=tile.info.displayWidth || pixels.height!=tile.info.displayHeight)
                            throw IOException("HEIF tile decoder changed dimensions")
                        if(colorsRow.size!=pixels.width)colorsRow=IntArray(pixels.width)
                        val colors=colorsRow
                        repeat(ch) { y ->
                            job.ensureActive();pixels.readRow(y,colors)
                            repeat(cw) { x ->
                                val tx=when(rotation){0->x;90->ch-1-y;180->cw-1-x;else->y}
                                val ty=when(rotation){0->y;90->x;180->ch-1-y;else->cw-1-x}
                                if(rotation!=0)buffer.position((ty*dw+tx)*12)
                                LinearRgb.putOverWhite(buffer,colors[x])
                            }
                        }
                    }
                    // Release this tile's platform Bitmap before writing/decoding another tile.
                    job[dev.filmroom.diagnostics.ImportObservation]?.memoryStage=dev.filmroom.diagnostics.ImportMemoryStage.HEIC_SPOOL
                    val bytes=buffer.array();val rowBytes=dw*12
                    if(dw==info.displayWidth) {
                        job.ensureActive()
                        output.seek(dy.toLong()*rowBytes)
                        output.write(bytes,0,size)
                        written+=size
                    } else repeat(dh) { y ->
                        job.ensureActive()
                        val offset=((dy+y).toLong()*info.displayWidth+dx)*12
                        check(offset>=0 && offset+rowBytes<=expected)
                        output.seek(offset);output.write(bytes,y*rowBytes,rowBytes);written+=rowBytes
                    }
                }
            }
            job.ensureActive()
            check(written==expected)
            output.fd.sync()
        }
        if(target.length()!=expected)throw IOException("Incomplete HEIF grid source")
    }
}
