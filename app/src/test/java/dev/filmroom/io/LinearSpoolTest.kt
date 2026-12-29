package dev.filmroom.io

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.*
import org.junit.Test
import org.junit.Assert.*

class LinearSpoolTest {
    @Test fun sampledAndResizedRowsMatchTheOriginalInterpolationBitForBit()=runBlocking {
        val root=kotlin.io.path.createTempDirectory("spool-rows").toFile()
        val input=File(root,"input");val output=File(root,"out")
        val random=kotlin.random.Random(471)
        try {
            val cases=listOf(Triple(1,1,1),Triple(1,13,11),Triple(13,1,7),Triple(8,6,8),
                Triple(513,661,256),Triple(793,533,512),Triple(889,831,768),
                Triple(11,13,7),Triple(33,20,11),Triple(19,17,1),Triple(30000,1,511),Triple(1,30000,512))+
                List(32){Triple(random.nextInt(1,60),random.nextInt(1,60),random.nextInt(1,65))}
            for((width,height,edge) in cases) {
                val source=FloatArray(width*height*3){random.nextFloat()*8f-1f}
                val bytes=ByteBuffer.allocate(source.size*4).order(ByteOrder.LITTLE_ENDIAN)
                bytes.asFloatBuffer().put(source);input.writeBytes(bytes.array())
                val (w,h)=PhotoLimits.fit(width,height,edge)
                val expected=ByteBuffer.allocate(w*h*12).order(ByteOrder.LITTLE_ENDIAN)
                repeat(h){y->
                    val fy=((y+0.5)*height/h-0.5).coerceIn(0.0,(height-1).toDouble())
                    val y0=fy.toInt();val y1=minOf(y0+1,height-1);val ty=(fy-y0).toFloat()
                    repeat(w){x->
                        val fx=((x+0.5)*width/w-0.5).coerceIn(0.0,(width-1).toDouble())
                        val x0=fx.toInt();val x1=minOf(x0+1,width-1);val tx=(fx-x0).toFloat()
                        repeat(3){c->
                            fun sample(sx:Int,sy:Int)=source[(sy*width+sx)*3+c]
                            val p=sample(x0,y0)*(1-tx)+sample(x1,y0)*tx
                            val q=sample(x0,y1)*(1-tx)+sample(x1,y1)*tx
                            expected.putFloat(p*(1-ty)+q*ty)
                        }
                    }
                }
                LinearSpool.resize(input,width,height,output,PhotoLimits.Dimensions(w,h),coroutineContext)
                assertArrayEquals(expected.array(),output.readBytes())
                output.delete()
                val preview=LinearSpool.linearPreview(input,width,height,edge,coroutineContext).buffer()
                assertTrue(preview.isDirect && preview.isReadOnly)
                assertEquals(ByteOrder.nativeOrder(),preview.order())
                expected.rewind()
                while(expected.hasRemaining())assertEquals(expected.int,preview.int)
                assertFalse(preview.hasRemaining())
            }
        } finally {root.deleteRecursively()}
    }
    @Test fun rejectsBadLengthsAndNonFiniteNeighboursEvenAtZeroWeight()=runBlocking {
        val root=kotlin.io.path.createTempDirectory("spool-bad").toFile()
        val input=File(root,"input");val output=File(root,"out")
        try {
            // 3x3 -> 1x1 samples the exact centre. Bottom right still participates at weight zero.
            val bytes=ByteBuffer.allocate(3*3*12).order(ByteOrder.LITTLE_ENDIAN)
            for(data in listOf(ByteArray(107),ByteArray(109),bytes.putFloat(104,Float.NaN).array())){
                input.writeBytes(data)
                try {
                    LinearSpool.refinedPreview(input,3,3,coroutineContext,1)
                    fail("Invalid refinement input")
                } catch(_:IllegalArgumentException){}
                try {
                    LinearSpool.resize(input,3,3,output,PhotoLimits.Dimensions(1,1),coroutineContext)
                    fail("Invalid linear input")
                } catch(_:IllegalArgumentException){}
                assertFalse(output.exists())
            }
            // The input may change after validation and before the reader opens it.
            input.writeBytes(ByteArray(108))
            try {
                LinearSpool.resize(input,3,3,output,PhotoLimits.Dimensions(1,1),coroutineContext){done,_->
                    if(done==0)input.appendBytes(byteArrayOf(1))
                }
                fail("Replaced input accepted")
            } catch(_:IllegalArgumentException){}
            assertFalse(output.exists())
        } finally {root.deleteRecursively()}
    }
    @Test fun resizeKeepsFloatPrecisionAndRange()=runBlocking {
        val root=createTempDir(prefix="linear-test-");val input=File(root,"input");val output=File(root,"out")
        try{
            val bytes=ByteBuffer.allocate(4*4*12).order(ByteOrder.LITTLE_ENDIAN)
            repeat(16){bytes.putFloat(0.1234567f).putFloat(1.25f).putFloat(-0.01f)};input.writeBytes(bytes.array())
            LinearSpool.resize(input,4,4,output,PhotoLimits.Dimensions(2,2),coroutineContext)
            assertEquals(48L,output.length());val result=ByteBuffer.wrap(output.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            repeat(4){assertEquals(0.1234567f,result.float,1e-7f);assertEquals(1.25f,result.float,1e-7f);assertEquals(-0.01f,result.float,1e-7f)}
        }finally{root.deleteRecursively()}
    }
    @Test fun resizeReportsWrittenRowsAndCancellationStopsCallbacks()=runBlocking {
        val root=createTempDir(prefix="linear-progress-");val input=File(root,"input");val output=File(root,"out")
        try {
            input.writeBytes(ByteArray(4*4*12));val rows=mutableListOf<Pair<Int,Int>>()
            LinearSpool.resize(input,4,4,output,PhotoLimits.Dimensions(2,3),coroutineContext){d,t->rows+=d to t}
            assertEquals((0..3).map{it to 3},rows);output.delete();rows.clear()
            try {
                LinearSpool.resize(input,4,4,output,PhotoLimits.Dimensions(2,3),coroutineContext){d,t->
                    rows+=d to t;if(d==1)throw CancellationException()
                };fail("Cancellation ignored")
            }catch(_:CancellationException){}
            assertEquals(listOf(0 to 3,1 to 3),rows);assertFalse(output.exists())
        }finally{root.deleteRecursively()}
    }
    @Test fun cancellationDeletesOnlyNewOutput()=runBlocking {
        val root=createTempDir(prefix="linear-test-");val input=File(root,"input");val output=File(root,"out")
        try{
            input.writeBytes(ByteArray(4*4*12));val job=Job();job.cancel()
            try{LinearSpool.resize(input,4,4,output,PhotoLimits.Dimensions(2,2),job);fail()}catch(_:CancellationException){}
            assertTrue(input.exists());assertFalse(output.exists())
        }finally{root.deleteRecursively()}
    }
}
