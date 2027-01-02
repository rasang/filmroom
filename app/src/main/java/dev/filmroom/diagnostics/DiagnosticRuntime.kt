package dev.filmroom.diagnostics

import android.content.Context
import android.os.PowerManager
import dev.filmroom.BuildConfig

/** The report can span installs. Keep the writer's short SHA and contemporaneous
 * Android thermal status on each event, never relabel an older run on reload. */
@ConsistentCopyVisibility
data class DiagnosticRuntime private constructor(val gitSha:String?, val thermalStatus:Int?) {
    internal fun fields():Map<String,Any> = buildMap {
        gitSha?.takeIf(::validSha)?.let { put("gitSha",it) }
        thermalStatus?.takeIf(::validThermal)?.let { put("thermalStatus",it) }
    }
    companion object {
        private fun validSha(value:String)=value.length==8 && value.all { it in '0'..'9' || it in 'a'..'f' }
        private fun validThermal(value:Int)=value in PowerManager.THERMAL_STATUS_NONE..PowerManager.THERMAL_STATUS_SHUTDOWN
        private fun from(sha:String?,thermal:Int?):DiagnosticRuntime? {
            val checkedSha=sha?.takeIf(::validSha)
            val status=thermal?.takeIf(::validThermal)
            return if(checkedSha==null && status==null)null else DiagnosticRuntime(checkedSha,status)
        }
        internal fun parse(fields:Map<String,String>)=from(fields["gitSha"],fields["thermalStatus"]?.toIntOrNull())
        internal val buildSha=BuildConfig.GIT_SHA.takeIf(::validSha)
        @Volatile private var sample=from(buildSha,null)
        private val observer=PowerManager.OnThermalStatusChangedListener { sample=from(buildSha,it) }
        // Installed once with the process diagnostics store. No Binder polling
        // on the render, draw or logging paths. Unknown is distinct from NONE.
        internal fun observe(context:Context) {
            sample=from(buildSha,null)
            runCatching {
                val power=context.getSystemService(PowerManager::class.java) ?: return
                // Never overwrite a callback delivered during registration with
                // an older, pre-registration sample.
                sample=from(buildSha,power.currentThermalStatus)
                power.addThermalStatusListener(observer)
            }.onFailure { sample=from(buildSha,null) }
        }
        internal fun stamp(info:SafeInfo):SafeInfo=sample?.let { info.copy(runtime=it) } ?: info
    }
}
