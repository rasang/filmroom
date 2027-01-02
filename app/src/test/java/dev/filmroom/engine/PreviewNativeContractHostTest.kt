package dev.filmroom.engine

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29])
class PreviewNativeContractHostTest {
    @Test fun capabilitiesMustExplicitlyAdvertiseNewBitmapAbi() {
        assertTrue(PreviewNativeContract.supportsBitmap(JSONObject().put("nativeAbiRevision",2).put("bitmapPreview",true)))
        for(c in listOf(JSONObject(),JSONObject().put("nativeAbiRevision",1).put("bitmapPreview",true),JSONObject().put("nativeAbiRevision",2).put("bitmapPreview","true")))assertFalse(PreviewNativeContract.supportsBitmap(c))
    }
    @Test fun refinedPreviewRequiresExactSeparateCapability() {
        fun caps(abi:Any=1,edge:Any=1536)=JSONObject().put("nativeAbiRevision",2).put("bitmapPreview",true).put("refinedPreviewAbi",abi).put("refinedPreviewMaxEdge",edge)
        assertTrue(PreviewNativeContract.supportsRefinedBitmap(caps()))
        assertFalse(PreviewNativeContract.supportsRefinedCache(caps()))
        assertFalse(PreviewNativeContract.supportsRefinedCache(caps().put("refinedPreviewCacheAbi","1")))
        assertFalse(PreviewNativeContract.supportsRefinedCache(caps(0).put("refinedPreviewCacheAbi",1)))
        assertFalse(PreviewNativeContract.supportsRefinedCache(caps().put("refinedPreviewCacheAbi",1)))
        assertTrue(PreviewNativeContract.supportsRefinedCache(caps().put("refinedPreviewCacheAbi",2)))
        for(c in listOf(JSONObject(),caps(0),caps(2),caps("1"),caps(1,768),caps(1,"1536"),caps().put("bitmapPreview",false)))assertFalse(PreviewNativeContract.supportsRefinedBitmap(c))
    }
    @Test fun zoomRequiresExplicitCapabilityAndExactRequestedTier() {
        val c=JSONObject().put("nativeAbiRevision",2).put("bitmapPreview",true)
            .put("refinedPreviewAbi",1).put("refinedPreviewMaxEdge",1536)
        assertFalse(PreviewNativeContract.supportsZoomRefinedBitmap(c,2048))
        c.put("zoomRefinedPreviewAbi",1).put("zoomRefinedPreviewMaxEdge",3072)
        assertTrue(PreviewNativeContract.supportsZoomRefinedBitmap(c,2048))
        assertTrue(PreviewNativeContract.supportsZoomRefinedBitmap(c,3072))
        assertFalse(PreviewNativeContract.supportsZoomRefinedBitmap(c,4096))
        assertFalse(PreviewNativeContract.supportsZoomRefinedBitmap(JSONObject(c.toString()).put("zoomRefinedPreviewAbi","1"),2048))
        assertFalse(PreviewNativeContract.supportsZoomBudget(c))
        c.put("zoomPlanAbi",1)
        assertFalse(PreviewNativeContract.supportsZoomBudget(c))
        for(invalid in listOf(0,2,"1",1.0,true))assertFalse(PreviewNativeContract.supportsZoomBudget(c.put("zoomBudgetAbi",invalid)))
        assertTrue(PreviewNativeContract.supportsZoomBudget(c.put("zoomBudgetAbi",1)))
        assertFalse(PreviewNativeContract.supportsStagedZoomBudget(c))
        for(invalid in listOf(0,2,"1",1.0,true))
            assertFalse(PreviewNativeContract.supportsStagedZoomBudget(c.put("zoomStagedBudgetAbi",invalid)))
        assertTrue(PreviewNativeContract.supportsStagedZoomBudget(c.put("zoomStagedBudgetAbi",1)))
        assertFalse(PreviewNativeContract.supportsCompactZoom(c))
        assertFalse(PreviewNativeContract.supportsCompactZoom(c.put("zoomStagedMinMiB","624")))
        assertTrue(PreviewNativeContract.supportsCompactZoom(c.put("zoomStagedMinMiB",624)))
        assertFalse(PreviewNativeContract.supportsCompactZoom(c.put("zoomStagedBudgetAbi",0)))
        assertFalse(PreviewNativeContract.supportsZoomBudget(c.put("zoomPlanAbi",0)))
        assertFalse(PreviewNativeContract.supportsStagedZoomBudget(c))
        assertFalse(PreviewNativeContract.supportsZoomRefinedBitmap(JSONObject(c.toString()).put("refinedPreviewMaxEdge",3072),2048))
    }
    @Test fun onlyConfirmedTerminalNativeCancellationCanKeepQuickState() {
        val cancelled=JSONObject().put("schemaVersion",1).put("operation","preview")
            .put("ok",false).put("outputValid",false).put("code","CANCELLED").put("stage","render_pipeline")
        assertTrue(PreviewNativeContract.confirmedRefinedCancellation(cancelled))
        for((key,value) in listOf("schemaVersion" to "1","operation" to "export","ok" to true,
            "outputValid" to "false","code" to "GPU_COMPLETION_UNCERTAIN","code" to "ENGINE_BUSY",
            "stage" to "scientific_pipeline","stage" to "unknown")) {
            assertFalse(key,PreviewNativeContract.confirmedRefinedCancellation(JSONObject(cancelled.toString()).put(key,value)))
        }
    }
    @Test fun impossibleZoomFramesAreRejectedBeforeDecodeWithoutRaisingBudget() {
        assertTrue(NativeMemoryPolicy.zoomFrameFloorFits(2048,1365,512))
        assertFalse(NativeMemoryPolicy.zoomFrameFloorFits(3072,2048,512))
        assertFalse(NativeMemoryPolicy.zoomFrameFloorFits(3072,3072,512))
        assertFalse(NativeMemoryPolicy.zoomFrameFloorFits(2048,1365,128))
        assertTrue(NativeMemoryPolicy.zoomFrameFloorFits(3072,1024,512))
        assertEquals(1536,NativeMemoryPolicy.REFINED_PREVIEW_EDGE)
    }
    @Test fun highZoomRequiresMatchingTierChargedPeakAndBoundedBatches() {
        val width=3072;val height=2304
        val external=width.toLong()*height*16
        val full=width.toLong()*height*60
        fun accepts(budget:Int,reported:Int=budget,tile:Int=512,abi:Int=3,peakDelta:Long=0L):Boolean {
            val peak=96L*NativeMemoryPolicy.MIB+external+full+128L+tile.toLong()*tile*272+peakDelta
            val plan=JSONObject().put("abi",abi).put("estimatedPeakBytes",peak).put("externalBytes",external)
                .put("fullFrameReserveBytes",full).put("globalFieldReserveBytes",128).put("coreWidth",tile).put("coreHeight",tile)
                .put("halo",0).put("expandedWidth",tile).put("expandedHeight",tile)
                .put("prepassWidth",tile).put("prepassHeight",tile).put("prepassFieldBytes",128)
                .put("negativeBytes",0).put("linearBytes",0).put("opticsBytes",0).put("cacheReserveBytes",0).put("cacheMode","off")
            val gpu=JSONObject().put("backend","wgpu").put("requested",true).put("active",true)
                .put("numericGuardPassed",true).put("cpuFallbacks",0).put("gpuBatches",42)
            val result=JSONObject().put("ok",true).put("outputValid",true).put("width",width).put("height",height)
                .put("outputEncoding","srgb-rgba8").put("refinedPlan",plan).put("gpu",gpu)
                .put("estimatedPeakNativeBytes",peak).put("memoryBudgetMiB",reported).put("maxPixels",3072*3072)
            return PreviewNativeContract.refinedOutputMatches(result,width,height,budget,external,3072)
        }
        assertTrue(accepts(768))
        assertTrue(accepts(1024,tile=1024))
        assertFalse(accepts(768,tile=1024))
        assertFalse(accepts(1024,tile=1025))
        assertFalse(accepts(1024,abi=2))
        assertFalse(accepts(768,reported=1024))
        assertFalse(accepts(768,peakDelta=-1))
        for(invalid in listOf(512,513,767,769,1025))assertFalse(accepts(invalid))
    }
    @Test fun stageCacheRequiresMatchingReservationContract() {
        fun caps(abi:Any,bytes:Any)=JSONObject().put("previewStageCacheAbi",abi).put("previewStageCandidateBytesPerPixel",bytes)
        assertTrue(PreviewNativeContract.supportsStageCache(caps(3,48)))
        assertTrue(PreviewNativeContract.supportsStageCache(caps(3,48L)))
        for(c in listOf(JSONObject(),caps(2,36),caps(2,48),caps(3,36),caps(4,48),caps("3",48),caps(3,"48"),caps(3,48.0)))
            assertFalse(PreviewNativeContract.supportsStageCache(c))
    }
    @Test fun negotiatedZoomValidatesConstructionMainAndFinishIndependently() {
        val mib=NativeMemoryPolicy.MIB
        fun accepts(budget:Int=736,pre:Int=896,main:Int=768,edge:Int=3072,abi:Int=4,
                    negotiated:Boolean=true,delta:Long=0,dual:Boolean=false,mutate:(JSONObject)->Unit={}):Boolean {
            val width=if(edge==3072)2304 else 1365
            val height=edge
            val pixels=width.toLong()*height
            val external=pixels*16
            val base=96*mib+external
            val peak=base+maxOf(pixels*36+36*mib+pre*pre*272L,pixels*36+16*mib+main*main*296L,pixels*60)+delta
            val plan=JSONObject().put("abi",abi).put("estimatedPeakBytes",peak).put("externalBytes",external)
                .put("fullFrameReserveBytes",pixels*60).put("prepassFrameReserveBytes",pixels*36)
                .put("globalFieldReserveBytes",16*mib).put("coreWidth",main).put("coreHeight",main)
                .put("halo",0).put("expandedWidth",main).put("expandedHeight",main)
                .put("prepassWidth",pre).put("prepassHeight",pre).put("prepassFieldBytes",36*mib)
                .put("negativeBytes",0).put("linearBytes",0).put("opticsBytes",0).put("cacheReserveBytes",0).put("cacheMode","off")
            mutate(plan)
            val gpu=JSONObject().put("backend","wgpu").put("requested",true).put("active",true)
                .put("numericGuardPassed",true).put("cpuFallbacks",0).put("gpuBatches",42)
            val result=JSONObject().put("ok",true).put("outputValid",true).put("width",width).put("height",height)
                .put("outputEncoding","srgb-rgba8").put("refinedPlan",plan).put("gpu",gpu)
                .put("estimatedPeakNativeBytes",peak).put("memoryBudgetMiB",budget).put("maxPixels",edge*edge)
            return PreviewNativeContract.refinedOutputMatches(result,width,height,budget,external,edge,
                stagedZoom=negotiated,dualDiffusion=dual)
        }
        assertTrue(accepts()) // construction dominates
        assertTrue(accepts(pre=512,main=896)) // main dominates
        assertTrue(accepts(640,512,512)) // full-frame finish dominates
        assertTrue(accepts(768))
        assertTrue(accepts(1024,1024,1024))
        assertFalse(accepts(delta=-1))
        assertFalse(accepts(640))
        assertFalse(accepts(1024,1025,512))
        assertFalse(accepts(736,128,512))
        assertFalse(accepts(736,512,128))
        assertFalse(accepts(negotiated=false))
        assertFalse(accepts(abi=3))
        assertFalse(accepts(abi=3,negotiated=false))
        assertFalse(accepts {it.remove("prepassFrameReserveBytes")})
        assertFalse(accepts {it.put("prepassFrameReserveBytes",36L*2304*3072-1)})
        assertFalse(accepts {it.put("fullFrameReserveBytes",36L*2304*3072)})
        assertFalse(accepts {it.put("cacheMode","brightness")})
        // Existing dual-filter plans deducted the scanner planes before
        // the 3072 extension. ABI 3 must reproduce that exact peak too.
        assertTrue(accepts(512,768,512,2048,3,false,dual=true))
        assertFalse(accepts(512,768,512,2048,3,false,dual=false))
        assertFalse(accepts(512,768,512,2048,3,false,dual=true){it.remove("prepassFrameReserveBytes")})
        assertFalse(accepts(512,768,512,2048,4,true))
    }
    @Test fun pointwiseFrontChargesFilmLogAndOutputInTheirActualPhases() {
        val mib=NativeMemoryPolicy.MIB
        fun accepts(edge:Int=2048,pre:Int=768,core:Int=568,wide:Boolean=true,
                    staged:Boolean=edge==3072,budget:Int=if(edge==3072)768 else 512,dual:Boolean=false,
                    printActive:Boolean=dual,square:Boolean=false,delta:Long=0,halo:Int=100,
                    smallD:Int?=null,bpp:Int=16,tier:Int=edge,change:(JSONObject)->Unit={}):Boolean {
            val w=if(square)edge else edge*3/4
            val pixels=w.toLong()*edge
            val external=pixels*bpp
            val base=96*mib+external
            val work=if(wide)224*mib else 0L
            val construction=when(smallD) {
                0->128L
                4->48*mib+128L
                else->(if(wide)64L else if(square)252L else 216L)*mib
            }
            val fields=when(smallD) {
                0->128L
                4->9*mib+128L
                else->(if(wide)12L else if(square)144L else 108L)*mib
            }
            val expanded=core+2*halo
            val peak=base+maxOf(pixels*12+construction+pre*pre*272L,if(wide)pixels*24+fields+work else 0L,
                pixels*(if(wide)36 else 24)+fields+expanded*expanded*296L,pixels*60)+delta
            val plan=JSONObject().put("abi",5).put("estimatedPeakBytes",peak).put("externalBytes",external)
                .put("fullFrameReserveBytes",pixels*60).put("prepassFrameReserveBytes",pixels*12)
                .put("globalFieldReserveBytes",fields).put("coreWidth",core).put("coreHeight",core)
                .put("halo",halo).put("expandedWidth",expanded).put("expandedHeight",expanded)
                .put("prepassWidth",pre).put("prepassHeight",pre).put("prepassFieldBytes",construction)
                .put("filmLogWorkBytes",work).put("sourceHalo",if(wide)312 else halo)
                .put("negativeBytes",0).put("linearBytes",0).put("opticsBytes",0)
                .put("cacheReserveBytes",0).put("cacheMode","off")
            change(plan)
            val gpu=JSONObject().put("backend","wgpu").put("requested",true).put("active",true)
                .put("numericGuardPassed",true).put("cpuFallbacks",0).put("gpuBatches",42)
            val result=JSONObject().put("ok",true).put("outputValid",true).put("width",w).put("height",edge)
                .put("outputEncoding","srgb-rgba8").put("refinedPlan",plan).put("gpu",gpu)
                .put("estimatedPeakNativeBytes",peak).put("memoryBudgetMiB",budget).put("maxPixels",tier*tier)
            return PreviewNativeContract.refinedOutputMatches(result,w,edge,budget,external,tier,
                stagedZoom=staged,dualDiffusion=dual,printDiffusionActive=printActive)
        }
        assertTrue(accepts(edge=1535,tier=1536,core=312))
        assertTrue(accepts(edge=1535,tier=1536,square=true,core=312))
        assertFalse(accepts(edge=1535,tier=1536,core=312,delta=-1))
        assertFalse(accepts(edge=1535,tier=1536,core=312,wide=false))
        assertFalse(accepts(edge=1537,tier=1536,core=312))
        assertFalse(accepts(edge=1024,tier=1536,square=true,core=312))
        assertTrue(accepts(edge=1536,core=312))
        assertFalse(accepts(edge=1536,core=312,wide=false))
        assertFalse(accepts(edge=1536,core=312,delta=-1))
        assertFalse(accepts(edge=1536,core=312,printActive=true))
        assertFalse(accepts(edge=1536,core=312){it.put("sourceHalo",299)})
        assertFalse(accepts(edge=1536,core=312){it.put("negativeBytes",1)})
        assertTrue(accepts(core=312)) // optical prefix peak
        assertTrue(accepts(square=true,core=312))
        assertTrue(accepts(square=true,wide=false,pre=384,core=180)) // Front peak
        assertFalse(accepts(square=true,wide=false,pre=460,core=180)) // Front alone exceeds 512 MiB
        assertFalse(accepts(square=true,wide=false,pre=384,core=180,delta=-1))
        assertFalse(accepts(square=true,core=312,delta=-1))
        assertTrue(accepts(edge=3072)) // suffix peak includes the log and output
        assertTrue(accepts(wide=false,pre=384,core=480)) // bounded large-field construction
        // A filter-free square crosses the old 6x6 budget at 158px.
        assertFalse(accepts(square=true,wide=false,smallD=0,halo=157,core=400))
        assertTrue(accepts(square=true,wide=false,smallD=0,halo=158,core=400))
        assertFalse(accepts(square=true,wide=false,smallD=0,halo=158,core=400,bpp=8))
        assertTrue(accepts(square=true,wide=false,smallD=4,halo=100,core=400))
        assertFalse(accepts(square=true,wide=false,smallD=4,halo=100,core=400,printActive=true))
        assertFalse(accepts(square=true,wide=false,smallD=0,halo=158,core=400){it.put("sourceHalo",160)})
        assertFalse(accepts(square=true,wide=false,smallD=0,halo=158,core=400,delta=-1))
        assertFalse(accepts(edge=3072,staged=false))
        assertFalse(accepts(dual=true))
        assertFalse(accepts(printActive=true))
        assertFalse(accepts(edge=1536))
        assertFalse(accepts(delta=-1))
        assertFalse(accepts(edge=3072,delta=-1))
        assertFalse(accepts(edge=3072,budget=640,core=640))
        assertFalse(accepts(edge=3072,pre=1025,budget=1024))
        assertFalse(accepts(edge=3072,core=825,budget=1024))
        assertFalse(accepts {it.remove("sourceHalo")})
        assertFalse(accepts {it.remove("filmLogWorkBytes")})
        assertFalse(accepts {it.remove("prepassFrameReserveBytes")})
        assertFalse(accepts {it.put("prepassFrameReserveBytes",36L*1536*2048)})
        assertFalse(accepts {it.put("sourceHalo",100)})
        assertFalse(accepts {it.put("filmLogWorkBytes",224*mib-1)})
        assertFalse(accepts {it.put("negativeBytes",1)})
        assertFalse(accepts {it.put("abi",3)})
    }

    @Test fun refinedOutputRequiresAccountedPlanAndConfirmedGpuWork() {
        val width=512;val height=512;val external=width.toLong()*height*16
        val full=width.toLong()*height*60
        val peak=96L*NativeMemoryPolicy.MIB+external+full+128L+192L*192*272
        val plan=JSONObject().put("abi",1).put("estimatedPeakBytes",peak).put("externalBytes",external)
            .put("fullFrameReserveBytes",full).put("globalFieldReserveBytes",128).put("coreWidth",128).put("coreHeight",128)
            .put("halo",32).put("expandedWidth",192).put("expandedHeight",192)
        val gpu=JSONObject().put("backend","wgpu").put("requested",true).put("active",true).put("numericGuardPassed",true).put("cpuFallbacks",0).put("gpuBatches",2)
        val valid=JSONObject().put("ok",true).put("outputValid",true).put("width",width).put("height",height).put("outputEncoding","srgb-rgba8")
            .put("refinedPlan",plan).put("gpu",gpu).put("estimatedPeakNativeBytes",peak).put("memoryBudgetMiB",256).put("maxPixels",1536*1536)
        assertTrue(PreviewNativeContract.refinedOutputMatches(valid,width,height,256,external))
        assertFalse(PreviewNativeContract.refinedOutputMatches(valid,width,height,256,external,2048))
        assertTrue(PreviewNativeContract.refinedOutputMatches(JSONObject(valid.toString()).put("maxPixels",2048*2048),width,height,256,external,2048))
        for((key,value) in listOf("abi" to 2,"estimatedPeakBytes" to peak-1,"externalBytes" to external-1,"coreWidth" to 0,"expandedWidth" to 193,"fullFrameReserveBytes" to full-1,"globalFieldReserveBytes" to Long.MAX_VALUE,"halo" to "32")) {
            val bad=JSONObject(valid.toString());bad.getJSONObject("refinedPlan").put(key,value)
            assertFalse("plan:$key",PreviewNativeContract.refinedOutputMatches(bad,width,height,256,external))
        }
        for((key,value) in listOf("backend" to "cpu","active" to false,"requested" to false,"numericGuardPassed" to false,"cpuFallbacks" to 1,"gpuBatches" to 0)) {
            val bad=JSONObject(valid.toString());bad.getJSONObject("gpu").put(key,value)
            assertFalse("gpu:$key",PreviewNativeContract.refinedOutputMatches(bad,width,height,256,external))
        }
        assertFalse(PreviewNativeContract.refinedOutputMatches(valid,width,height,128,external))
        assertFalse(PreviewNativeContract.refinedOutputMatches(valid,width,height,256,external+4))
        assertFalse(PreviewNativeContract.refinedOutputMatches(JSONObject(valid.toString()).put("maxPixels",1280*1280),width,height,256,external))
    }

    @Test fun beta7NativePlannerIsAcceptedAtOrdinaryAndZoomTiers() {
        for(edge in listOf(1536,2048,3072)) {
            val width=edge;val height=edge/2;val external=width.toLong()*height*16
            val full=width.toLong()*height*60
            val peak=96L*NativeMemoryPolicy.MIB+external+full+128L+192L*192*272
            val plan=JSONObject().put("abi",1).put("estimatedPeakBytes",peak).put("externalBytes",external)
                .put("fullFrameReserveBytes",full).put("globalFieldReserveBytes",128).put("coreWidth",128).put("coreHeight",128)
                .put("halo",32).put("expandedWidth",192).put("expandedHeight",192)
            val gpu=JSONObject().put("backend","wgpu").put("requested",true).put("active",true).put("numericGuardPassed",true).put("cpuFallbacks",0).put("gpuBatches",2)
            val result=JSONObject().put("ok",true).put("outputValid",true).put("width",width).put("height",height).put("outputEncoding","srgb-rgba8")
                .put("refinedPlan",plan).put("gpu",gpu).put("estimatedPeakNativeBytes",peak).put("memoryBudgetMiB",512).put("maxPixels",edge*edge)
            assertTrue("Native 272 B/pixel at $edge",PreviewNativeContract.refinedOutputMatches(result,width,height,512,external,edge))
            val stalePeak=peak-192L*192*16
            result.put("estimatedPeakNativeBytes",stalePeak);plan.put("estimatedPeakBytes",stalePeak)
            assertFalse("Reject stale 256 B/pixel at $edge",PreviewNativeContract.refinedOutputMatches(result,width,height,512,external,edge))
        }
    }

    // Two 768-row tiles. Each has one 94-row overlap. At 508 MiB a
    // fictitious second overlap per tile would force a third tile.
    private val w=1152
    private val h=1536
    private val outside=w.toLong()*h*16
    private val preBrightness=w.toLong()*h*12+65536
    private val negative=w.toLong()*862*2*12+65536
    private fun frame(mode:String,bytes:Long,batches:Int=38,active:Boolean=true,edge:Int=1536):JSONObject {
        val full=w.toLong()*h*60
        val peak=96L*NativeMemoryPolicy.MIB+outside+full+152L+w.toLong()*862*272+bytes
        val plan=JSONObject().put("abi",2).put("estimatedPeakBytes",peak).put("externalBytes",outside)
            .put("fullFrameReserveBytes",full).put("globalFieldReserveBytes",152).put("coreWidth",w).put("coreHeight",768)
            .put("halo",94).put("expandedWidth",w).put("expandedHeight",862)
            .put("cacheMode",mode).put("cacheReserveBytes",bytes)
        val gpu=JSONObject().put("backend","wgpu").put("requested",true).put("active",active)
            .put("numericGuardPassed",true).put("cpuFallbacks",0).put("gpuBatches",batches)
        return JSONObject().put("ok",true).put("outputValid",true).put("width",w).put("height",h).put("outputEncoding","srgb-rgba8")
            .put("refinedPlan",plan).put("gpu",gpu).put("estimatedPeakNativeBytes",peak).put("memoryBudgetMiB",508).put("maxPixels",edge*edge)
    }
    private fun accepts(result:JSONObject,authorized:Boolean=true,edge:Int=1536)=
        PreviewNativeContract.refinedOutputMatches(result,w,h,508,outside,edge,authorized)

    @Test fun clippedTilesAndCacheAreAccountedIndependentlyOfCapability() {
        assertTrue(accepts(frame("off",0),false))
        assertTrue(accepts(frame("off",0,edge=2048),false,2048))
        assertTrue(accepts(frame("miss",preBrightness)))
        assertTrue(accepts(frame("miss",negative)))
        assertTrue(accepts(frame("negative",negative,6)))
        assertFalse(accepts(frame("negative",negative+1,6)))
        assertFalse(accepts(frame("negative",negative-1,6)))
        assertFalse(accepts(frame("negative",preBrightness,6)))
        assertFalse(accepts(frame("miss",preBrightness-1)))
        assertFalse(accepts(frame("miss",preBrightness),false))
        assertFalse(accepts(frame("off",1)))
        assertFalse(accepts(frame("unknown",0)))
        assertFalse(accepts(frame("negative",negative,6,edge=2048),true,2048))
        // Both totals omit cache bytes, even though individually within the budget.
        val invalid=frame("negative",negative)
        val uncharged=invalid.getLong("estimatedPeakNativeBytes")-negative
        invalid.getJSONObject("refinedPlan").put("estimatedPeakBytes",uncharged)
        invalid.put("estimatedPeakNativeBytes",uncharged)
        assertFalse(accepts(invalid))
        for((key,value) in listOf("coreHeight" to 0,"expandedHeight" to 861,"expandedHeight" to 956,
            "cacheReserveBytes" to Long.MAX_VALUE,"cacheMode" to true,"globalFieldReserveBytes" to Long.MAX_VALUE)) {
            val bad=frame("negative",negative)
            bad.getJSONObject("refinedPlan").put(key,value)
            assertFalse(key,accepts(bad))
        }
    }

    @Test fun zeroBatchesRequireExplicitAuthorizedBrightnessHitAndNoFallback() {
        assertTrue(accepts(frame("brightness",preBrightness,0,false)))
        assertFalse(accepts(frame("brightness",preBrightness,0,false),false))
        assertFalse(accepts(frame("brightness",preBrightness-1,0,false)))
        assertFalse(accepts(frame("brightness",negative,0,false)))
        assertFalse(accepts(frame("brightness",preBrightness,0,true)))
        assertFalse(accepts(frame("brightness",preBrightness,1,false)))
        for(mode in listOf("off","miss","negative")) {
            assertFalse(accepts(frame(mode,if(mode=="off")0L else negative,0,false)))
        }
        for((key,value) in listOf("backend" to "cpu","numericGuardPassed" to false,"requested" to false,"cpuFallbacks" to 1,"gpuBatches" to "0")) {
            val bad=frame("brightness",preBrightness,0,false)
            bad.getJSONObject("gpu").put(key,value)
            assertFalse(key,accepts(bad))
        }
    }

    @Test fun incompleteOrWrongShapeOutputIsNeverPublished() {
        val valid=JSONObject().put("ok",true).put("outputValid",true).put("width",512).put("height",384).put("outputEncoding","srgb-rgba8")
        assertTrue(PreviewNativeContract.outputMatches(valid,512,384))
        for((key,value) in listOf("ok" to false,"outputValid" to false,"width" to 511,"height" to "384","outputEncoding" to "linear-rgb-f32")) {
            assertFalse(PreviewNativeContract.outputMatches(JSONObject(valid.toString()).put(key,value),512,384))
        }
    }

    @Test fun stagedPlanVerifiesBothGridsOwnershipAndPeakBeforePublish() {
        val metadata=PreviewStageCacheOwner.METADATA_BYTES
        val amount=negative+preBrightness-metadata+128
        fun staged(mode:String="optics",edge:Int=1536):JSONObject {
            val result=frame(mode,amount,if(mode=="brightness")0 else 38,mode!="brightness",edge)
            val base=96L*NativeMemoryPolicy.MIB+outside
            val pixels=w.toLong()*h
            val peak=maxOf(base+pixels*60+1024+w.toLong()*700*272,
                base+pixels*36+152+w.toLong()*862*296+negative,base+pixels*60+amount)
            result.getJSONObject("refinedPlan").put("abi",3)
                .put("prepassWidth",w).put("prepassHeight",512).put("prepassFieldBytes",1024)
                .put("negativeBytes",negative-metadata).put("linearBytes",preBrightness-metadata)
                .put("opticsBytes",128).put("estimatedPeakBytes",peak)
            return result.put("estimatedPeakNativeBytes",peak)
        }
        for(mode in listOf("miss","negative","optics","brightness")) {
            assertTrue(mode,accepts(staged(mode)))
            assertTrue(mode,accepts(staged(mode,2048),true,2048))
            assertFalse(accepts(staged(mode,3072),true,3072))
            assertFalse(accepts(staged(mode),false))
            assertFalse(PreviewNativeContract.refinedOutputMatches(staged(mode),w,h,508,outside,1536,true,amount-1))
        }
        for((key,value) in listOf("prepassWidth" to 0,"prepassHeight" to h,"prepassFieldBytes" to 151,
            "linearBytes" to 1,"negativeBytes" to Long.MAX_VALUE,"cacheReserveBytes" to (amount+1),
            "cacheMode" to "unknown","cacheMode" to "brightness","opticsBytes" to 153,
            "estimatedPeakBytes" to -1,"expandedHeight" to 863)) {
            val invalid=staged()
            invalid.getJSONObject("refinedPlan").put(key,value)
            assertFalse(key,accepts(invalid))
        }
    }
}
