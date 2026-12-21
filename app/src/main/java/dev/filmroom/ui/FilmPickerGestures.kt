package dev.filmroom.ui

import kotlin.math.abs

/** Direction locks preserve the compact carousel, and a pull can start only at the list's top. */
internal class FilmPickerGestures(private val slop: Float, private val commit: Float) {
    private var originX=0f
    private var originY=0f
    private var lastY=0f
    private var horizontal=false
    private var compactLocked=false
    private var verticalStart=0f
    private var topReady=false
    var pull=0f
        private set

    fun begin(x:Float,y:Float,atTop:Boolean=false) {
        originX=x;originY=y;lastY=y;topReady=atTop
        horizontal=false;compactLocked=false;verticalStart=0f;pull=0f
    }

    fun compactDistance(x:Float,y:Float):Float {
        val dx=abs(x-originX)
        val up=originY-y
        if(!compactLocked && dx>slop && dx>abs(up))horizontal=true
        if(horizontal)return 0f
        if(!compactLocked && up>slop && up>dx*1.2f){
            compactLocked=true
            verticalStart=slop
        }
        return if(compactLocked)(up-verticalStart).coerceAtLeast(0f) else 0f
    }

    fun expand(x:Float,y:Float)=compactDistance(x,y)>=commit

    fun expandedDistance(x:Float,y:Float,atTop:Boolean):Float {
        val step=y-lastY
        lastY=y
        val dx=abs(x-originX)
        if(pull==0f && dx>slop && dx>abs(y-originY))horizontal=true
        if(horizontal || !atTop){topReady=false;pull=0f;return 0f}
        if(!topReady){topReady=true;return 0f} // Reaching the top is not itself a pull.
        pull=(pull+step).coerceAtLeast(0f)
        return pull
    }

    fun dismiss()=pull>=commit
}
