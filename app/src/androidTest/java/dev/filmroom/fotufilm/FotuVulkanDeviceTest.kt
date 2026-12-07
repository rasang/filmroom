package dev.filmroom.fotufilm

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(AndroidJUnit4::class)
class FotuVulkanDeviceTest {
    @Test fun previewAndExportRenderThroughVulkan() = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(FotuEngine.available(context))
        assertEquals(2,NativeFotu.nativeBackend())
        val engine=FotuEngine(context)
        val width=576
        val height=768
        val bitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        val buffer=ByteBuffer.allocateDirect(width*height*12).order(ByteOrder.nativeOrder())
        for(y in 0 until height)for(x in 0 until width){
            val bytes=intArrayOf(32+128*x/(width-1),52+96*y/(height-1),128)
            bitmap.setPixel(x,y,android.graphics.Color.rgb(bytes[0],bytes[1],bytes[2]))
            for(byte in bytes){
                val value=byte/255.0
                buffer.putFloat((if(value<=0.04045)value/12.92 else Math.pow((value+0.055)/1.055,2.4)).toFloat())
            }
        }
        buffer.flip()
        val input=File.createTempFile("fotu-input-",".rgb",context.cacheDir)
        val output=File(context.cacheDir,input.nameWithoutExtension+"-output.rgb")
        try{
            input.outputStream().channel.use { channel -> while(buffer.hasRemaining())channel.write(buffer) }
            val original=engine.bitmap(bitmap,null,FotuSettings.DEFAULT,width,height)
            val adjusted=FotuSettings.DEFAULT.setting(FotuSettings.sliderById.getValue("ev"),1f)
            val preview=engine.bitmap(bitmap,null,adjusted,width,height)
            try{
                assertNotEquals(original.getPixel(width/2,height/2),preview.getPixel(width/2,height/2))
                assertNotEquals(preview.getPixel(width/4,height/2),preview.getPixel(3*width/4,height/2))
                engine.spool(input,output,width,height,adjusted,null)
                assertEquals(width.toLong()*height*12,output.length())
                val data=ByteBuffer.wrap(output.readBytes()).order(ByteOrder.nativeOrder())
                data.position((height/2*width+width/2)*12)
                val exported=FloatArray(3){data.float}
                assertTrue(exported.all { it.isFinite() })
                val pixel=preview.getPixel(width/2,height/2)
                val screen=intArrayOf(android.graphics.Color.red(pixel),android.graphics.Color.green(pixel),android.graphics.Color.blue(pixel))
                for(channel in 0..2){
                    val value=exported[channel].coerceIn(0f,1f).toDouble()
                    val encoded=(if(value<=0.0031308)12.92*value else 1.055*Math.pow(value,1/2.4)-0.055)*255
                    assertEquals(screen[channel].toDouble(),encoded,2.0)
                }
            }finally{original.recycle();preview.recycle()}
        }finally{bitmap.recycle();input.delete();output.delete()}
    }
}
