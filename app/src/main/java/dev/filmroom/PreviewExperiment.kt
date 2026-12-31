package dev.filmroom

import dev.filmroom.model.EditorState
import kotlin.math.abs
import kotlin.math.pow

/** No external parameters, Intents or stored settings control the selection. */
internal object PreviewExperiment {
    val available get()=BuildConfig.APPLICATION_ID=="dev.filmroom.previewbench"
    @Volatile private var switches=31
    @Volatile var running=false
        private set
    fun scheduling()=switches and 16!=0
    private external fun nativeSelect(bits:Int):Int
    fun begin() {
        check(available && !running)
        running=true
    }
    fun select(arm:TrialArm) {
        check(available && running)
        check(nativeSelect(arm.bits)>=0)
        switches=arm.bits
    }
    fun end() {
        try { select(TrialArm.F) } finally { running=false }
    }
}

internal enum class TrialArm(val bits:Int) { A(0), B(1), C(4), D(2), E(24), F(31) }

internal data class PreviewTrial(
    val film:String,val paper:String,val mm:Float,val mist:Boolean,val auto:Boolean=true
) {
    val tag get()=listOf(film,mm,if(mist)"mist" else "off",if(auto)"ae" else "manual").joinToString("/")
    fun parameters(corrections:Boolean)=EditorState(
        filmStock=film,paperStock=paper,filmFormatMm=mm,profileCorrections=corrections,
        outputRoute=if(film=="kodak_trix")"direct" else "print",
        diffusionFilter=if(mist)"black_pro_mist" else "off",diffusionStrength=0.5f,
        autoExposure=auto,metering="average",useGpu=true,outputColorSpace="sRGB"
    )
    companion object {
        val heavy=PreviewTrial("cinestill_800t","kodak_2383",18.08f,true)
        val trix=PreviewTrial("kodak_trix","kodak_2302",18.08f,true)
        val doubleX=PreviewTrial("kodak_doublex","kodak_2302",18.08f,true)
        val portra=PreviewTrial("kodak_portra_400","kodak_portra_endura",35f,false)
        val common=listOf(heavy,trix,doubleX,heavy.copy(mm=35f),portra,
            heavy.copy(mist=false),heavy.copy(mm=35f,mist=false),
            trix.copy(mm=35f,mist=false),doubleX.copy(mm=35f,mist=false),
            heavy.copy(mm=18.64f),trix.copy(mm=8f),portra.copy(mm=120f,mist=true))
        val isolates=listOf(TrialArm.B,TrialArm.C,TrialArm.D,TrialArm.E)
        fun order(index:Int)=if(index%2==0)listOf(TrialArm.A,TrialArm.F) else listOf(TrialArm.F,TrialArm.A)
    }
}

/** No pooling of different optics, zoom actions, hit states or temperature bands. */
internal data class TrialSample(val center:Long?,val full:Long?,val valid:Boolean=true) {
    fun good()=valid && center!=null && full!=null && center in 0..full
    fun isolateAgainst(old:TrialSample)=!good() || !old.good() ||
        full!!>1000 || full>old.full!!*1.1+16 || center!!>old.center!!*1.1+16
}
internal object TrialStats {
    fun percentile(xs:List<Long>,percent:Int):Long? {
        require(percent in 1..100)
        if(xs.isEmpty())return null
        return xs.sorted()[(xs.size*percent-1)/100]
    }
    fun summary(xs:List<TrialSample>):String {
        val ok=xs.filter{it.good()}
        val full=ok.map{it.full!!}
        val center=ok.map{it.center!!}
        val p95=if(ok.size>=20 && ok.size==xs.size)percentile(full,95) else null
        return "valid=${ok.size}/${xs.size} centerP50=${percentile(center,50)} fullP50=${percentile(full,50)} "+
            "worst=${full.maxOrNull()} within1s=${full.count{it<=1000}} fullP95=${p95?:"insufficient"}"
    }
    fun srgb(v:Float):Int {
        require(v.isFinite())
        val x=v.coerceIn(0f,1f).toDouble()
        return ((if(x<=0.0031308)x*12.92 else 1.055*x.pow(1.0/2.4)-0.055)*255+0.5).toInt().coerceIn(0,255)
    }
    fun delta(a:Int,b:Int)=maxOf(abs((a shr 16 and 255)-(b shr 16 and 255)),
        abs((a shr 8 and 255)-(b shr 8 and 255)),abs((a and 255)-(b and 255)))
}

/** The backend contract calls the f32 GPU route approximate on the same
 * working grid. Exact TileQuality separately guarantees complete coverage. */
internal class TrialEvidence {
    private var contextId:Long?=null
    fun clear(){contextId=null}
    fun accepts(records:List<dev.filmroom.diagnostics.DetailTimingSnapshot>,width:Int,height:Int):Boolean {
        val end=records.lastOrNull() ?: return false
        if(end.context<=0 || end.kind.name!="VIEWPORT" || end.terminal.name!="DRAW_CALLBACK")return false
        val same=records.filter{it.context==end.context}
        val evidence=same.filter{it.backend!=null}
        if(evidence.any{it.backend?.name!="WGPU" || it.quality?.name!="APPROXIMATE_SAME_WORKING_GRID" ||
                it.requestedGpu!=true || it.cpuFallback!=false || (it.confirmedSubmits ?: 0L)<=0L ||
                it.width!=width || it.height!=height})return false
        if(evidence.isNotEmpty())contextId=end.context
        return contextId==end.context && (evidence.isNotEmpty() ||
            (end.viewportCells!=null && end.viewportCells>0 && end.reusedCells==end.viewportCells))
    }
}
