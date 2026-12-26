package dev.filmroom.effects

import android.app.AlertDialog
import android.os.Bundle
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*

/** Home editor counterpart to the export-list paired-video grant flow. */
internal class HomeMotionPairAccess(
    private val activity:ComponentActivity,
    private val currentImage:()->String?,
    private val enabled:()->Boolean,
    private val refresh:()->Unit,
) {
    private var attempted=false
    private var permissionImage:String?=null
    private var pickerImage:String?=null
    private var selecting=false
    val busy get()=permissionImage!=null || pickerImage!=null || selecting
    private var prompt:AlertDialog?=null
    init {
        activity.lifecycle.addObserver(object:DefaultLifecycleObserver {
            override fun onDestroy(owner:LifecycleOwner){ prompt?.dismiss();prompt=null }
        })
    }
    private fun showPair(error:Boolean=false) {
        val image=currentImage()?:return
        if(activity.isFinishing||activity.isDestroyed||!enabled()||prompt?.isShowing==true)return
        prompt=activity.pairPrompt(image,error) {
            if(image==currentImage() && enabled() && !busy){
                pickerImage=image
                try { picker.launch(arrayOf("video/mp4")) }
                catch(_:Exception) { pickerImage=null;activity.window.decorView.post { showPair(true) } }
            }
        }
    }
    private val permission=activity.activityResultRegistry.register("home-live-pair-permission",activity,ActivityResultContracts.RequestMultiplePermissions()) {
        val image=permissionImage;permissionImage=null
        if(image!=null && image==currentImage() && enabled()) refresh()
    }
    private val picker=activity.activityResultRegistry.register("home-live-pair-video",activity,ActivityResultContracts.OpenDocument()) { uri ->
        val image=pickerImage;pickerImage=null
        if(uri==null && image!=null && image==currentImage())showPair()
        if(uri!=null && image!=null && image==currentImage() && enabled())activity.lifecycleScope.launch {
            selecting=true
            try {
                val matched=withContext(Dispatchers.IO){EffectMotionInput.associate(activity,image,uri){ensureActive()}}
                if(image!=currentImage() || !enabled())return@launch
                if(matched)refresh() else showPair(true)
            } catch(e:CancellationException){throw e}
            catch(_:Exception){if(image==currentImage())showPair(true)}
            finally{selecting=false}
        }
    }
    fun requestIfNeeded(missing:Boolean) {
        if(!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || !enabled() || !missing || busy || attempted || EffectMotionPairAccess.hasFullVideoAccess(activity))return
        permissionImage=currentImage() ?: return
        attempted=true
        permission.launch(EffectMotionPairAccess.requiredPermissions())
    }
    fun requireCompanion(missing:Boolean):Boolean {
        if(!missing)return false
        if(!busy)showPair()
        return true
    }
    fun save(out:Bundle){out.putBoolean("home_pair_attempted",attempted);out.putString("home_pair_permission",permissionImage);out.putString("home_pair_picker",pickerImage)}
    fun restore(state:Bundle?){attempted=state?.getBoolean("home_pair_attempted") ?: false;permissionImage=state?.getString("home_pair_permission");pickerImage=state?.getString("home_pair_picker")}
}
