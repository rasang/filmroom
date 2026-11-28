package dev.filmroom

import android.view.MotionEvent
import android.view.KeyEvent
import android.view.HapticFeedbackConstants
import android.view.accessibility.AccessibilityNodeInfo
import dev.filmroom.ui.StraightenDialView
import dev.filmroom.ui.Haptic
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="mdpi")
class StraightenDialHostTest {
    @Test fun cancellingAfterReachingZeroRestoresTheStartWithoutFeedback(){
        val wheel=StraightenDialView(RuntimeEnvironment.getApplication(),-1,-1,-1)
        val shadow=shadowOf(wheel)
        fun touch(action:Int,x:Float){
            val event=MotionEvent.obtain(0,0,action,x,20f,0)
            try { wheel.onTouchEvent(event) } finally { event.recycle() }
        }
        wheel.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        wheel.angle=-.5
        assertEquals(HapticFeedbackConstants.CONTEXT_CLICK,shadow.lastHapticFeedbackPerformed())
        touch(MotionEvent.ACTION_DOWN,0f)
        touch(MotionEvent.ACTION_MOVE,6.25f)
        assertEquals(0.0,wheel.angle,0.0)
        assertEquals(Haptic.DETENT.constant,shadow.lastHapticFeedbackPerformed())

        wheel.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        touch(MotionEvent.ACTION_CANCEL,6.25f)
        assertEquals(-.5,wheel.angle,0.0)
        assertEquals(HapticFeedbackConstants.CONTEXT_CLICK,shadow.lastHapticFeedbackPerformed())
    }

    @Test fun boundsCancelKeyboardAndAccessibilityUseSameAngleContract(){
        val wheel=StraightenDialView(RuntimeEnvironment.getApplication(),-1,-1,-1)
        val events=mutableListOf<Pair<Double,Boolean>>();wheel.onAngleChanged={v,done->events+=v to done}
        fun touch(action:Int,x:Float){val e=MotionEvent.obtain(0,0,action,x,20f,0);wheel.onTouchEvent(e);e.recycle()}
        touch(MotionEvent.ACTION_DOWN,0f);touch(MotionEvent.ACTION_MOVE,10000f);assertEquals(15.0,wheel.angle,0.0)
        touch(MotionEvent.ACTION_UP,10000f);assertEquals(15.0 to true,events.last())
        touch(MotionEvent.ACTION_DOWN,0f);touch(MotionEvent.ACTION_MOVE,-10000f);assertEquals(-15.0,wheel.angle,0.0)
        touch(MotionEvent.ACTION_CANCEL,-10000f);assertEquals(15.0 to true,events.last())
        wheel.angle=0.0;wheel.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT,KeyEvent(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_DPAD_RIGHT));assertEquals(.1,wheel.angle,0.0)
        wheel.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,null);assertEquals(1.1,wheel.angle,0.0)
        wheel.isEnabled=false;val count=events.size;touch(MotionEvent.ACTION_DOWN,0f);touch(MotionEvent.ACTION_MOVE,100f);touch(MotionEvent.ACTION_UP,100f);assertEquals(count,events.size)
    }
}
