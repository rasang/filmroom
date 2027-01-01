package dev.filmroom.ui

import java.io.DataInputStream
import java.io.InputStream

/** The stock defaults are baked by native/crates/film-engine/examples/picker_luts.rs.
 * Only picker cards use the display-referred RGB cube. No pixels go back to the engine. */
internal class FilmPickerColors private constructor(private val tables:Map<String,IntArray>) {
    val ids get()=tables.keys

    companion object {
        private const val EDGE=17
        private const val COUNT=EDGE*EDGE*EDGE
        private const val RB=0xff00ff
        private const val G=0xff00

        fun read(stream:InputStream):FilmPickerColors = DataInputStream(stream.buffered()).use { input ->
            require(input.readInt()==0x46525031 && input.readUnsignedByte()==EDGE)
            val entries=mutableMapOf<String,IntArray>()
            repeat(input.readUnsignedByte()) {
                val name=ByteArray(input.readUnsignedByte())
                input.readFully(name)
                val id=String(name,Charsets.US_ASCII)
                require(id.isNotBlank() && id!="none" && id !in entries)
                val rgb=ByteArray(COUNT*3)
                input.readFully(rgb)
                var r=0;var g=0;var b=0
                entries[id]=IntArray(COUNT) { i ->
                    r=(r+rgb[3*i]) and 255
                    g=(g+rgb[3*i+1]) and 255
                    b=(b+rgb[3*i+2]) and 255
                    (r shl 16) or (g shl 8) or b
                }
            }
            require(entries.isNotEmpty() && input.read()==-1)
            FilmPickerColors(entries)
        }

        // xyz cell indices and four tetrahedral weights are shared by all visible films.
        // A coordinate packs an index in its low 16 bits and a 0..256 weight above it.
        fun prepare(pixels:IntArray):IntArray {
            val points=IntArray(4*pixels.size)
            val base=IntArray(256){minOf(it*(EDGE-1)/255,EDGE-2)}
            val frac=IntArray(256){((it*(EDGE-1)-base[it]*255)*256+127)/255}
            for(i in pixels.indices) {
                val rgb=pixels[i]
                val r=(rgb ushr 16) and 255;val g=(rgb ushr 8) and 255;val b=rgb and 255
                val start=base[r]+EDGE*(base[g]+EDGE*base[b])
                // Sort the three fractional coordinates, carrying their corresponding strides.
                var x=(frac[r] shl 16) or 1
                var y=(frac[g] shl 16) or EDGE
                var z=(frac[b] shl 16) or (EDGE*EDGE)
                if(x<y){val t=x;x=y;y=t}
                if(y<z){val t=y;y=z;z=t}
                if(x<y){val t=x;x=y;y=t}
                val first=start+(x and 65535)
                val second=first+(y and 65535)
                val a=x ushr 16;val middle=y ushr 16;val c=z ushr 16
                points[i*4]=start or ((256-a) shl 16)
                points[i*4+1]=first or ((a-middle) shl 16)
                points[i*4+2]=second or ((middle-c) shl 16)
                points[i*4+3]=(second+(z and 65535)) or (c shl 16)
            }
            return points
        }
    }

    fun copyStock(id:String,out:IntArray) { tables.getValue(id).copyInto(out) }
    fun applyDir(p:dev.filmroom.model.EditorState,dir:FilmPickerDir,out:IntArray,workspace:FilmPickerDir.Workspace) {
        dir.apply(p,tables.getValue(p.filmStock),out,workspace)
    }

    fun render(id:String,points:IntArray,out:IntArray) {
        render(tables.getValue(id),points,out)
    }

    fun render(lut:IntArray,points:IntArray,out:IntArray) {
        require(points.size==out.size*4)
        var k=0
        for(i in out.indices){
            // Red and blue are independent 16-bit lanes. Weights sum to 256.
            var rb=0x800080;var green=0x8000
            repeat(4) {
                val coord=points[k++]
                val color=lut[coord and 65535]
                val weight=coord ushr 16
                rb+=(color and RB)*weight
                green+=(color and G)*weight
            }
            out[i]=0xff000000.toInt() or ((rb ushr 8) and RB) or ((green ushr 8) and G)
        }
    }
}
