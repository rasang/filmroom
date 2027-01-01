package dev.filmroom.ui

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class FilmPickerColorsTest {
    private fun bank()=FilmPickerColors.read(File("src/main/assets/film-picker.lut").inputStream())
    @Test fun bundledTablesReadAllStocksAndPreserveRgbOrder(){
        val tables=bank()
        assertEquals(123,tables.ids.size)
        assertFalse("none" in tables.ids)
        val colors=intArrayOf(0,0xff0000,0xffff00,0x0000ff,0xffffff)
        val points=FilmPickerColors.prepare(colors)
        val out=IntArray(colors.size)
        tables.render("kodak_portra_400",points,out)
        assertArrayEquals(intArrayOf(0x0d0e11,0xb12a18,0xe0b931,0x15679d,0xd0d1d1),out.map {it and 0xffffff}.toIntArray())
        for(id in tables.ids){
            tables.render(id,points,out)
            assertTrue(out.all{it ushr 24==255})
            assertNotEquals(id,out.first(),out.last())
        }
        tables.render("kodak_doublex",points,out)
        assertTrue(out.all{(it and 255)==(it ushr 8 and 255) && (it and 255)==(it ushr 16 and 255)})
        assertThrows(NoSuchElementException::class.java){tables.render("none",points,out)}
    }

    @Test fun sharedTetrahedraReproduceAnIdentityCubeAcrossAllChannelOrders(){
        val bytes=ByteArrayOutputStream()
        bytes.write("FRP1".toByteArray())
        bytes.write(byteArrayOf(17,1,1,120))
        val previous=IntArray(3)
        for(b in 0..16)for(g in 0..16)for(r in 0..16){
            intArrayOf(r,g,b).forEachIndexed { i,u->
                val next=(u*255+8)/16
                bytes.write(next-previous[i])
                previous[i]=next
            }
        }
        val tables=FilmPickerColors.read(bytes.toByteArray().inputStream())
        val source=IntArray(4096){it*0x509e17}
        val out=IntArray(source.size)
        tables.render("x",FilmPickerColors.prepare(source),out)
        for(i in out.indices)for(c in 0..2){
            val shift=c*8
            assertTrue(kotlin.math.abs((source[i] ushr shift and 255)-(out[i] ushr shift and 255))<=1)
        }
    }

    @Test fun dirDeltasCoverEveryStockAndDefaultStrengthIsBitExact() {
        val tables=bank()
        val dir=FilmPickerDir.read(File("src/main/assets/picker-dir.lut").inputStream())
        assertEquals(tables.ids,dir.ids)
        val workspace=FilmPickerDir.Workspace()
        val base=IntArray(FilmPickerPrint.SIZE)
        val out=IntArray(FilmPickerPrint.SIZE)
        val defaults=dev.filmroom.model.EditorState()
        for(id in dir.ids) {
            val current=defaults.copy(filmStock=id)
            tables.copyStock(id,base)
            base.copyInto(out)
            tables.applyDir(current,dir,out,workspace)
            assertArrayEquals(id,base,out)
            val reduced=current.copy(saturation=.52f)
            tables.applyDir(reduced,dir,out,workspace)
            if(current.isMonochromeFilm)assertArrayEquals(id,base,out)
            assertTrue(out.all{it in 0..0xffffff})
        }
        assertThrows(IllegalArgumentException::class.java){FilmPickerDir.read("FRD0".byteInputStream())}
    }

    @Test fun reducedColorKnotsMatchNativeReferenceAtHalfDir() {
        val tables=bank()
        val dir=FilmPickerDir.read(File("src/main/assets/picker-dir.lut").inputStream())
        val workspace=FilmPickerDir.Workspace()
        val out=IntArray(FilmPickerPrint.SIZE)
        // Native picker_luts --dir reference with grain and diffusion suppressed.
        for((id,expected) in mapOf(
            "kodak_gold_200" to intArrayOf(0xb5331b,0x743026,0x376532,0x7f8182,0x90ced4),
            "kodak_portra_400" to intArrayOf(0xb2321c,0x6f302c,0x446631,0x7e8182,0x8ecfd5),
            "fujifilm_provia_100f" to intArrayOf(0xb54b27,0x743c35,0x3f6a3f,0x848282,0x99ccd3)
        )) {
            val p=dev.filmroom.model.EditorState(filmStock=id,saturation=.5f)
            tables.copyStock(id,out)
            tables.applyDir(p,dir,out,workspace)
            fun at(r:Int,g:Int,b:Int)=out[r+17*(g+17*b)]
            assertArrayEquals(id,expected,intArrayOf(at(16,0,0),at(8,4,4),at(4,8,4),at(8,8,8),at(0,16,16)))
        }
    }

    @Test fun scannerKnotsDistinguishDirectNegativeFromPaperlessPositive() {
        val scan=FilmPickerDir.read(File("src/main/assets/picker-scan.lut").inputStream(),scan=true)
        val workspace=FilmPickerDir.Workspace()
        val out=IntArray(FilmPickerPrint.SIZE)
        val p=dev.filmroom.model.EditorState(filmStock="kodak_gold_200",outputRoute="direct")
        assertEquals(93,scan.ids.size)
        assertEquals(bank().ids.filterTo(mutableSetOf()){id->FilmPickerDir.manualScan(p.copy(filmStock=id))},scan.ids)
        fun grayRamp()=intArrayOf(out.first(),out[out.size/2],out.last())
        scan.scan(p,out,workspace)
        assertArrayEquals(intArrayOf(0xcc855e,0x71391f,0x542610),grayRamp())
        scan.scan(p.copy(paperStock="none"),out,workspace)
        assertArrayEquals(intArrayOf(0x000000,0x7c7c7b,0xb5b7b5),grayRamp())
        scan.scan(p.copy(filmStock="kodak_doublex",saturation=0f),out,workspace)
        assertArrayEquals(intArrayOf(0xcacaca,0x595959,0x353535),grayRamp())
    }

    @Test fun badDataCannotShowAnUnrelatedStock(){
        assertThrows(IllegalArgumentException::class.java){FilmPickerColors.read("oops".byteInputStream())}
        assertThrows(java.io.EOFException::class.java){
            FilmPickerColors.read(("FRP1".toByteArray()+byteArrayOf(17,1,1,120)).inputStream())
        }
    }
}
