package dev.filmroom.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Test

class PreviewDisplayInstrumentedTest {
    @Test fun packedRgbaMatchesAndroidColorBeforeAndAfterDrawing() {
        val source=Bitmap.createBitmap(3,2,Bitmap.Config.ARGB_8888)
        val drawn=Bitmap.createBitmap(3,2,Bitmap.Config.ARGB_8888)
        try {
            val bytes=byteArrayOf(6,23,55,-1, -1,0,0,-1, 0,-1,0,-1,
                                  0,0,-1,-1, 0,0,0,-1, 91,80,39,-1)
            PreviewDisplay.copyRgba8(source,ByteBuffer.allocateDirect(bytes.size).put(bytes)) {}
            Canvas(drawn).drawBitmap(source,0f,0f,null)
            val colors=intArrayOf(0xff061737.toInt(),Color.RED,Color.GREEN,Color.BLUE,Color.BLACK,Color.rgb(91,80,39))
            colors.forEachIndexed { i,color ->
                assertEquals(color,source.getPixel(i%3,i/3))
                assertEquals(color,drawn.getPixel(i%3,i/3))
            }
        } finally {
            drawn.recycle()
            source.recycle()
        }
    }
}
