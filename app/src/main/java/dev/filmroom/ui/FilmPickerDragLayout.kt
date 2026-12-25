package dev.filmroom.ui

import android.content.Context
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.LinearLayout

/** Vertical drag belongs to the Filmroom picker only after upward direction is established. */
internal class FilmPickerDragLayout(context:Context):LinearLayout(context) {
    private val recognizer=FilmPickerGestures(ViewConfiguration.get(context).scaledTouchSlop.toFloat(),
        44f*resources.displayMetrics.density)
    var compactSource:FilmPickerCompactSource?=null
    var guideBar: FilmGuideBar? = null
    var allowed:()->Boolean={true}
    var progress:(Float)->Unit={}
    var finish:(Boolean)->Unit={}
    private var dragging=false
    private var downY=0f

    override fun dispatchTouchEvent(e:MotionEvent):Boolean {
        when(e.actionMasked){
            MotionEvent.ACTION_DOWN->if(allowed()){
                downY=e.rawY
                // Give this region the first vertical move inside the landscape tools scroller.
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE->if(!dragging&&e.rawY-downY>ViewConfiguration.get(context).scaledTouchSlop)
                parent?.requestDisallowInterceptTouchEvent(false)
            MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL->parent?.requestDisallowInterceptTouchEvent(false)
        }
        return super.dispatchTouchEvent(e)
    }

    override fun onInterceptTouchEvent(e:MotionEvent):Boolean {
        when(e.actionMasked){
            MotionEvent.ACTION_DOWN->{recognizer.begin(e.rawX,e.rawY);dragging=false}
            MotionEvent.ACTION_MOVE->if(e.pointerCount==1 && allowed() && recognizer.compactDistance(e.rawX,e.rawY)>0f){
                dragging=true
                parent?.requestDisallowInterceptTouchEvent(true)
                // Android cancels the old child target before controls are lifted on the next move.
                return true
            }
        }
        return false
    }

    override fun onTouchEvent(e:MotionEvent):Boolean {
        if(!dragging)return super.onTouchEvent(e)
        when(e.actionMasked){
            MotionEvent.ACTION_MOVE->progress(recognizer.compactDistance(e.rawX,e.rawY))
            MotionEvent.ACTION_UP->{
                progress(recognizer.compactDistance(e.rawX,e.rawY))
                dragging=false;finish(recognizer.expand(e.rawX,e.rawY))
            }
            MotionEvent.ACTION_POINTER_DOWN,MotionEvent.ACTION_CANCEL->{dragging=false;finish(false)}
        }
        return true
    }
}
