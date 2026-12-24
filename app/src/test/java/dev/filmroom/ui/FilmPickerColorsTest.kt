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

    @Test fun badDataCannotShowAnUnrelatedStock(){
        assertThrows(IllegalArgumentException::class.java){FilmPickerColors.read("oops".byteInputStream())}
        assertThrows(java.io.EOFException::class.java){
            FilmPickerColors.read(("FRP1".toByteArray()+byteArrayOf(17,1,1,120)).inputStream())
        }
    }
}
