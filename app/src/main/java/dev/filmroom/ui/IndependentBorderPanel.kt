package dev.filmroom.ui

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import dev.filmroom.EditorUiState
import dev.filmroom.R
import dev.filmroom.border.IndependentBorderSelection
import dev.filmroom.border.IndependentBorderSelection.Template
import dev.filmroom.border.IndependentBorderTemplate
import dev.filmroom.border.IndependentCompact135
import dev.filmroom.border.MediumFormat
import dev.filmroom.imprint.ImprintSettings
import dev.filmroom.model.EditorState
import org.json.JSONObject

/** Film-tab inline editor. Drafts kept when off are UI state, not a recipe or export snapshot. */
internal class IndependentBorderPanel(
    private val activity: Activity,
    private val state: ()->EditorUiState,
    private val update: (EditorState, Boolean, Boolean)->Unit,
    private val redraw: ()->Unit,
) {
    private enum class Section(val text: Int,val icon: Int) {
        TEMPLATES(R.string.border_panel_templates,R.drawable.ic_border),
        MARK(R.string.border_panel_mark,R.drawable.ic_imprint),
        FRAME(R.string.border_panel_frame,R.drawable.ic_film),
        DATE(R.string.border_panel_date,R.drawable.ic_time_date_settings),
    }
    private val prefs=activity.getSharedPreferences("independent-border-editor-ui",Context.MODE_PRIVATE)
    private var section=Section.TEMPLATES
    private var draft135=saved("135")
    private var draft120=saved("120")
    private var lastMedium=prefs.getBoolean("last_medium",false)
    private val thumbCache=android.util.LruCache<IndependentBorderTemplate,Bitmap>(10)
    private fun string(id:Int)=activity.getString(id)
    private fun dp(n:Int)=(n*activity.resources.displayMetrics.density+.5f).toInt()
    private fun saved(format:String)=runCatching {
        IndependentBorderSelection.fromJson(JSONObject(prefs.getString(format,null)!!)) as Template
    }.getOrNull()
    private fun remember(s:Template){
        val medium=s.style.isMedium
        if(medium)draft120=s else draft135=s
        lastMedium=medium
        prefs.edit().putString(if(medium)"120" else "135",s.json().toString()).putBoolean("last_medium",medium).apply()
    }
    private fun default(medium:Boolean):Template {
        val src=state().photo
        val portrait=state().parameters.crop.transform.targetAspect?.let{it<1.0}
            ?: (src?.let{it.originalHeight>it.originalWidth} ?: false)
        return Template(style=if(medium)IndependentBorderTemplate.SINGLE_RAIL_120 else IndependentBorderTemplate.SOLID_SQUARES_135,
            portrait=portrait,whiteHoles=!medium)
    }
    private fun preferred(medium:Boolean)=(if(medium)draft120 else draft135) ?: default(medium)
    private fun mutate(transform:(Template)->Template){
        val s=state();val t=s.parameters.activeIndependentBorder ?:return
        if(!s.editable)return
        val next=transform(t)
        if(next!=t){remember(next);update(s.parameters.selectIndependentBorder(next),true,false)}
    }
    private fun updateImprint(transform:(ImprintSettings,Template)->ImprintSettings){
        val s=state();val t=s.parameters.activeIndependentBorder ?:return
        if(s.editable){
            val i=transform(s.parameters.imprint,t)
            if(i!=s.parameters.imprint)update(s.parameters.copy(imprint=i),true,false)
        }
    }

    fun create():View {
        val s=state()
        val active=s.parameters.activeIndependentBorder
        active?.let {
            if(it!=(if(it.style.isMedium)draft120 else draft135) || it.style.isMedium!=lastMedium)remember(it)
        }
        val d=active ?: preferred(lastMedium)
        val on=active!=null
        val enabled=s.editable && on
        if(!on && section!=Section.TEMPLATES){section=Section.TEMPLATES}
        return column().apply {
            tag="independent-border-panel";setPadding(dp(12),dp(6),dp(12),dp(8))
            addView(strip("border-inline-tools",row().apply{
                for(tool in Section.entries) {
                    val item=chip(string(tool.text),tool==section,enabled){section=tool;redraw()}
                    item.tag="border-inline-tool:${tool.name}"
                    val icon=activity.getDrawable(tool.icon)?.mutate()
                    icon?.setBounds(0,0,dp(17),dp(17));icon?.setTint(if(tool==section)FilmroomPalette.accent else FilmroomPalette.ink)
                    item.setCompoundDrawables(icon,null,null,null);item.compoundDrawablePadding=dp(4)
                    element(this,item)
                }
            }))
            if(section==Section.TEMPLATES){
                addView(strip("border-inline-format-orientation",row().apply {
                    element(this,toggle(string(R.string.border_panel_tool),on,s.editable,"border-master-switch"){isOn->
                        val now=state()
                        if(now.editable){
                            val current=now.parameters.activeIndependentBorder
                            if (isOn && current==null) {val t=preferred(lastMedium);remember(t);update(now.parameters.selectIndependentBorder(t),true,false)}
                            if (!isOn && current!=null) {remember(current);update(now.parameters.selectIndependentBorder(IndependentBorderSelection.Off),true,false)}
                        }
                    })
                    element(this,chip("135",!d.style.isMedium,enabled){mutate{preferred(false)}}.apply{tag="border-format:135"})
                    element(this,chip("120",d.style.isMedium,enabled){mutate{preferred(true)}}.apply{tag="border-format:120"})
                    val portrait=d.portrait
                    val direction=string(if(portrait)R.string.border_panel_portrait else R.string.border_panel_landscape)
                    val nextDirection=string(if(portrait)R.string.border_panel_landscape else R.string.border_panel_portrait)
                    element(this,chip(direction,false,enabled){mutate{it.copy(portrait=!it.portrait)}}.apply{
                        tag="border-orientation"
                        contentDescription=activity.getString(R.string.border_panel_change_orientation,direction,nextDirection)
                        val icon=activity.getDrawable(if(portrait)R.drawable.ic_border_portrait else R.drawable.ic_border_landscape)?.mutate()
                        icon?.setBounds(0,0,dp(16),dp(16));icon?.setTint(FilmroomPalette.ink)
                        setCompoundDrawables(icon,null,null,null);compoundDrawablePadding=dp(4)
                    })
                }))
                if(d.style.isMedium)addView(strip("border-inline-120-sizes",row().apply{
                    for(format in MediumFormat.entries)element(this,chip(
                        format.label,d.mediumFormat==format,enabled
                    ){mutate{it.copy(mediumFormat=format)}}.apply{tag="border-size:${format.name}"})
                }))
                addView(strip("border-inline-template-strip",row().apply{
                    for(style in IndependentBorderTemplate.entries.filter { it.isMedium==d.style.isMedium }){
                        element(this,templateTile(style,d.style==style,enabled){mutate{
                            it.copy(style=style,shortMark=it.shortMark?.takeIf{style.hasShortMark})
                        }},dp(if(style.isMedium)122 else 102))
                    }
                }))
                if(!d.style.isMedium) addView(strip("border-inline-template-toggles",row().apply {
                    element(this,toggle(string(R.string.independent_border_white_holes),d.whiteHoles,enabled,"border-white-holes"){checked->mutate{it.copy(whiteHoles=checked)}})
                    element(this,toggle(string(R.string.border_panel_exposure),s.parameters.imprint.exposure,enabled,"border-exposure"){checked->
                        updateImprint{i,_->i.copy(exposure=checked)}
                    })
                }))
            }else{
                addView(fields(s.parameters,d,enabled),lp().apply{topMargin=dp(6)})
            }
        }
    }
    private fun imprintDate(i:ImprintSettings)=i.manualDateTime?.substringBefore(' ')
    private fun modelLabel(p:EditorState,d:Template)=d.modelMark ?: p.resolvedIndependentBorder?.modelMark?.takeIf { it.isNotEmpty() }
    private fun fields(p:EditorState,t:Template,enabled:Boolean)=column().apply{
        setPadding(dp(4),dp(5),dp(4),dp(8))
        when(section){
            Section.MARK->{
                val input=entry(t.modelMark.orEmpty(),modelLabel(p,t) ?: string(R.string.border_panel_no_reference),32,
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,"border-mark-input",enabled)
                val chips=row()
                val restore=chip(string(R.string.border_panel_reset_mark),false,enabled){mutate{it.copy(modelMark=null)}}.apply{
                    tag="border-restore-original-mark"
                    visibility=if(t.modelMark==null) View.GONE else View.VISIBLE
                }
                addView(row().apply{
                    addView(input,LinearLayout.LayoutParams(0,-2,1f))
                    element(this,ImageButton(activity).apply{
                        tag="border-edit-mark"
                        contentDescription=string(R.string.border_panel_edit_mark)
                        setImageResource(R.drawable.ic_border_edit_mark)
                        imageTintList=ColorStateList.valueOf(FilmroomPalette.ink)
                        background=choiceBackground(false)
                        backgroundTintList=null
                        minimumHeight=dp(44);minimumWidth=dp(44)
                        scaleType=ImageView.ScaleType.CENTER
                        isEnabled=enabled
                        setOnClickListener{
                            input.requestFocus()
                            input.setSelection(input.length())
                            (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                                .showSoftInput(input,InputMethodManager.SHOW_IMPLICIT)
                        }
                    },dp(44))
                    element(this,restore)
                },lp())
                val error=addInlineError(this,R.string.independent_border_mark_invalid)
                addView(label(R.string.border_panel_mark_help))
                element(chips,chip(string(if(t.modelMark=="")R.string.border_panel_show_mark else R.string.independent_border_hide_model),false,enabled){
                    mutate{it.copy(modelMark=if(it.modelMark=="")null else "")}
                })
                addView(chips)
                bindEntry(input,error,{updated->restore.visibility=if(updated.activeIndependentBorder?.modelMark==null) View.GONE else View.VISIBLE}) { now,s,raw->
                    if(raw.any{it !in ' '..'~' && it!='Ⅲ'})null
                    else now.selectIndependentBorder(s.copy(modelMark=raw.trim().ifEmpty{null}))
                }
            }
            Section.FRAME->{
                val r=row()
                val input=entry(t.frame?.toString().orEmpty(),string(R.string.border_panel_original_frame),2,
                    InputType.TYPE_CLASS_NUMBER,"border-frame-input",enabled)
                element(r,chip("−",false,enabled){mutate{it.copy(frame=((it.frame ?: initialNumber(it))-1).coerceIn(1,99))}}.apply{
                    contentDescription=string(R.string.border_panel_previous_frame);tag="border-previous-frame"
                })
                r.addView(input,LinearLayout.LayoutParams(0,-2,1f))
                element(r,chip("+",false,enabled){mutate{it.copy(frame=((it.frame ?: initialNumber(it))+1).coerceIn(1,99))}}.apply{
                    contentDescription=string(R.string.border_panel_next_frame);tag="border-next-frame"
                })
                addView(r)
                val error=addInlineError(this,R.string.independent_border_number_invalid)
                addView(label(R.string.border_panel_frame_help))
                bindEntry(input,error) { now,s,raw->
                    val n=raw.toIntOrNull()?.takeIf{it in 1..99}
                    if(n==null && raw.isNotEmpty())null else now.selectIndependentBorder(s.copy(frame=n))
                }
            }
            Section.DATE->{
                val i=p.imprint
                val input=entry(imprintDate(i).orEmpty(),"YYYY-MM-DD",10,InputType.TYPE_CLASS_DATETIME,"border-date-input",enabled)
                addView(toggle(string(R.string.border_panel_date),i.dateEnabled,enabled,"border-date-switch"){visible->
                    updateImprint{old,b->old.copy(dateEnabled=visible,datePlacement=if(b.style.isMedium)old.datePlacement else "photo")}
                },lp())
                val restore=chip(string(R.string.border_panel_restore_capture_date),false,enabled){
                    updateImprint{old,_->old.copy(manualDateTime=null)}
                }.apply{
                    tag="border-restore-capture-date"
                    visibility=if(i.manualDateTime==null) View.GONE else View.VISIBLE
                }
                entryRow(this,input,restore)
                val error=addInlineError(this,R.string.border_panel_invalid_date)
                if(t.style.isMedium)addView(row().apply{
                    element(this,chip(string(R.string.border_panel_date_photo),i.datePlacement=="photo",enabled){
                        updateImprint{old,_->old.copy(dateEnabled=true,datePlacement="photo")}
                    }.apply{tag="border-date-placement:photo"})
                    element(this,chip(string(R.string.border_panel_date_edge),i.datePlacement=="edge",enabled){
                        updateImprint{old,_->old.copy(dateEnabled=true,datePlacement="edge")}
                    }.apply{tag="border-date-placement:edge"})
                },lp().apply{topMargin=dp(4)})
                bindEntry(input,error,{updated->restore.visibility=if(updated.imprint.manualDateTime==null) View.GONE else View.VISIBLE}){now,b,raw->
                    if(raw.isNotEmpty()&&ImprintSettings.parseDate(raw)==null) null else {
                        val time=now.imprint.manualDateTime?.substringAfter(' ') ?: "00:00:00"
                        now.copy(imprint=now.imprint.copy(manualDateTime=raw.ifEmpty{null}?.let{"$it $time"},
                            dateEnabled=true,datePlacement=if(b.style.isMedium)now.imprint.datePlacement else "photo"))
                    }
                }
            }
            else->Unit
        }
    }
    private fun initialNumber(t:Template)=when(t.style.assetKey){
        "02-line"->17;"03-square"->29;"06-plate","07-split"->8;"08-one","09-both"->10;"10-mplate"->9;else->25
    }
    private fun addInlineError(parent:LinearLayout,message:Int)=TextView(activity).apply{
        tag="border-inline-error"
        text=string(message)
        textSize=12f
        setTextColor(0xFFECA49C.toInt())
        setPadding(dp(10),dp(4),dp(10),dp(6))
        accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility=View.GONE
        parent.addView(this,lp())
    }
    private fun bindEntry(input:EditText,error:TextView,onApplied:(EditorState)->Unit={},parse:(EditorState,Template,String)->EditorState?){
        var lastText=input.text.toString()
        var pending=false
        fun edited(commit:Boolean):Boolean{
            val current=state()
            val old=current.parameters.activeIndependentBorder ?:return false
            val raw=input.text.toString()
            if(!current.editable)return false
            if(raw==lastText && (!commit || !pending)){
                error.visibility=View.GONE
                return false
            }
            val next=parse(current.parameters,old,raw) ?:run{
                if(commit)error.visibility=View.VISIBLE
                return false
            }
            error.visibility=View.GONE
            lastText=raw
            next.activeIndependentBorder?.let(::remember)
            if(next!=current.parameters||commit&&pending){
                update(next,commit,true)
                pending=!commit
            }
            onApplied(next)
            return true
        }
        input.addTextChangedListener(object:android.text.TextWatcher{
            override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){}
            override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){edited(false)}
            override fun afterTextChanged(s:android.text.Editable?){}
        })
        input.setOnFocusChangeListener{_,hasFocus->if(!hasFocus)edited(true)}
        input.setOnEditorActionListener{_,action,event->
            if(action==EditorInfo.IME_ACTION_DONE || event?.keyCode==KeyEvent.KEYCODE_ENTER && event.action==KeyEvent.ACTION_UP){
                if(edited(true) || input.text.toString()==lastText){
                    input.clearFocus()
                    (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(input.windowToken,0)
                }
                true
            }else false
        }
    }
    private fun templateTile(style:IndependentBorderTemplate,isSelected:Boolean,enabled:Boolean,onTap:()->Unit)=column().apply{
        tag="border-template:${style.assetKey}"
        val desc=IndependentBorderUi.title(activity,style).substringAfter(" · ")
        contentDescription=desc
        isClickable=true;isFocusable=true;this.isEnabled=enabled;this.isSelected=isSelected;alpha=if(enabled)1f else .38f
        background=choiceBackground(isSelected)
        setPadding(dp(6),dp(5),dp(6),dp(4))
        setOnClickListener{if(enabled)onTap()}
        val bmp=thumbCache.get(style) ?: loadDetail(style)?.also { thumbCache.put(style,it) }
        addView(ImageView(activity).apply{
            tag="border-template-detail:${style.assetKey}"
            importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            scaleType=ImageView.ScaleType.FIT_CENTER
            setImageBitmap(bmp)
        },LinearLayout.LayoutParams(-1,dp(31)))
        addView(TextView(activity).apply{
            text=desc;textSize=11f;gravity=Gravity.CENTER;maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END
            setTextColor(if(isSelected)FilmroomPalette.accent else FilmroomPalette.ink)
        },LinearLayout.LayoutParams(-1,dp(23)))
    }

    /** Zoom the existing ink/texture, not the preview/export geometry or text. */
    private fun loadDetail(style:IndependentBorderTemplate):Bitmap?=runCatching {
        val source=activity.assets.open("independent-border/v1/${style.assetKey}-default.png").use {
            BitmapFactory.decodeStream(it)
        } ?: return@runCatching null
        val bounds=detailBounds(style,source.width,source.height)
        val strip=Bitmap.createBitmap(source,bounds.left,bounds.top,bounds.width(),bounds.height())
        if(strip!==source)source.recycle()
        if(style.isMedium)strip else try { compactThumbnail(style,strip,bounds) } finally { strip.recycle() }
    }.getOrNull()

    private fun compactThumbnail(style:IndependentBorderTemplate,source:Bitmap,bounds:Rect):Bitmap {
        val sourcePixels=IntArray(source.width*source.height)
        source.getPixels(sourcePixels,0,source.width,0,0,source.width,source.height)
        val width=(bounds.width()*IndependentCompact135.ALONG_SCALE/2).toInt()
        val height=IndependentCompact135.RAIL.toInt()/2
        val output=IntArray(width*height)
        val left=bounds.left*IndependentCompact135.ALONG_SCALE
        val top=IndependentCompact135.HEIGHT-IndependentCompact135.RAIL
        for(y in 0 until height) for(x in 0 until width){
            output[y*width+x]=IndependentCompact135.sample(style,(left+2*x+1) to (top+2*y+1)){sx,sy->
                val ix=(sx-bounds.left).coerceIn(0,source.width-1)
                val iy=(sy-bounds.top).coerceIn(0,source.height-1)
                sourcePixels[iy*source.width+ix]
            }
        }
        return Bitmap.createBitmap(output,width,height,Bitmap.Config.ARGB_8888)
    }

    companion object {
        internal fun detailBounds(style:IndependentBorderTemplate,w:Int,h:Int):Rect {
            // Medium atlases hold both rails in one strip. Crop around the identifying mark,
            // leaving both rails visible; cropping the full-width strip unreadably shrinks them.
            val cropHeight=if(style.isMedium)h else (h*4/25).coerceAtLeast(1)
            val cropWidth=(cropHeight*7/2).coerceIn(1,w)
            val center=when (style.assetKey) {
                "07-split"->w*32/72
                "08-one"->w*16/72
                "09-both"->w*22/72
                "10-mplate"->w*10/72
                else->w/2
            }
            val left=(center-cropWidth/2).coerceIn(0,w-cropWidth)
            val bottom=h
            return Rect(left,bottom-cropHeight,left+cropWidth,bottom)
        }
    }
    private fun choiceBackground(selected:Boolean)=RippleDrawable(
        ColorStateList.valueOf(0x22FFFFFF),
        background(Color.TRANSPARENT,if(selected)FilmroomPalette.accent else null),
        background(Color.WHITE),
    )
    private fun background(color:Int,stroke:Int?=null)=GradientDrawable().apply{
        setColor(color);cornerRadius=dp(9).toFloat()
        if(stroke!=null)setStroke(dp(1),stroke)
    }
    private fun chip(text:String,selected:Boolean,enabled:Boolean,action:()->Unit)=Button(activity).apply{
        this.text=text;textSize=12f;isAllCaps=false;maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END
        setPadding(dp(8),0,dp(8),0);minHeight=dp(44);minimumHeight=dp(44);minWidth=dp(42);minimumWidth=dp(42)
        setTextColor(if(selected)FilmroomPalette.accent else FilmroomPalette.ink)
        backgroundTintList=null
        background=choiceBackground(selected)
        isSelected=selected;isEnabled=enabled;alpha=if(enabled)1f else .38f
        setOnClickListener{if(isEnabled)action()}
    }
    private fun toggle(text:String,checked:Boolean,enabled:Boolean,id:String,action:(Boolean)->Unit)=Switch(activity).apply {
        tag=id;this.text=text;maxLines=1;this.isChecked=checked;this.isEnabled=enabled
        minimumHeight=dp(44);setPadding(dp(2),0,dp(5),0);switchPadding=dp(8);textSize=12f
        setTextColor(FilmroomPalette.ink);alpha=if(enabled)1f else .38f
        showText=false;splitTrack=false;switchMinWidth=dp(38)
        // Give the track an actual fill and outline instead of tinting the system's
        // translucent track with the same surface color as the panel.
        trackTintList=null;thumbTintList=null
        trackDrawable=switchStates(
            switchShape(38,22,0xFF725236.toInt(),0xFFB17F4B.toInt(),3),
            switchShape(38,22,0xFF3B3B3B.toInt(),0xFF686868.toInt(),3),
        )
        thumbDrawable=switchStates(
            switchShape(16,16,FilmroomPalette.accent),
            switchShape(16,16,FilmroomPalette.ink),
        )
        setOnCheckedChangeListener{_,on->if(isEnabled)action(on)}
    }
    private fun switchStates(checked:GradientDrawable,off:GradientDrawable)=StateListDrawable().apply{
        addState(intArrayOf(android.R.attr.state_checked),checked)
        addState(intArrayOf(),off)
    }
    private fun switchShape(width:Int,height:Int,color:Int,stroke:Int?=null,inset:Int=0)=
        object:GradientDrawable(){
            override fun getPadding(padding:Rect):Boolean {
                padding.set(dp(inset),0,dp(inset),0)
                return inset>0
            }
        }.apply{
            setSize(dp(width),dp(height));cornerRadius=dp(height/2).toFloat();setColor(color)
            if(stroke!=null)setStroke(dp(1),stroke)
        }
    private fun entry(value:String,hint:String,max:Int,type:Int,id:String,enabled:Boolean)=EditText(activity).apply{
        tag=id;inputType=type;isSingleLine=true;imeOptions=EditorInfo.IME_ACTION_DONE
        filters=arrayOf(InputFilter.LengthFilter(max));setText(value);this.hint=hint;contentDescription=hint
        setPadding(dp(10),0,dp(8),0);minHeight=dp(44);textSize=13f
        setTextColor(FilmroomPalette.ink);setHintTextColor(FilmroomPalette.muted);background=background(FilmroomPalette.inset,FilmroomPalette.divider)
        isEnabled=enabled
    }
    private fun entryRow(parent:LinearLayout,input:EditText,action:Button){
        parent.addView(row().apply{
            addView(input,LinearLayout.LayoutParams(0,-2,1f).apply{marginEnd=dp(4)})
            element(this,action)
        },lp())
    }
    private fun label(name:Int)=TextView(activity).apply {
        text=string(name);textSize=11f;setTextColor(FilmroomPalette.muted);setPadding(dp(2),dp(3),dp(2),dp(3))
    }
    private fun lp()=LinearLayout.LayoutParams(-1,-2)
    private fun row()=LinearLayout(activity).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
    private fun column()=LinearLayout(activity).apply{orientation=LinearLayout.VERTICAL}
    private fun element(parent:LinearLayout,view:View,width:Int=-2)=parent.addView(view,LinearLayout.LayoutParams(width,-2).apply{marginEnd=dp(4)})
    private fun strip(id:String,items:LinearLayout)=HorizontalScrollView(activity).apply{
        tag=id;isHorizontalScrollBarEnabled=false
        setPadding(0,0,0,dp(if(id=="border-inline-tools") 9 else 6))
        addView(items,ViewGroup.LayoutParams(-2,-2))
    }
}
