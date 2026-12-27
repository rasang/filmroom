package dev.filmroom.ui

import android.app.Activity
import android.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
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
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.ScrollView
import androidx.core.view.doOnLayout
import dev.filmroom.EditorUiState
import dev.filmroom.R
import dev.filmroom.border.IndependentBorderArtwork
import dev.filmroom.border.IndependentBorderSelection
import dev.filmroom.border.IndependentBorderSelection.Template
import dev.filmroom.border.IndependentBorderTemplate
import dev.filmroom.border.IndependentFull135
import dev.filmroom.border.IndependentMediumRailPlan
import dev.filmroom.border.NegativeBorderMaterial
import dev.filmroom.imprint.ImprintContent
import dev.filmroom.imprint.ImprintText
import dev.filmroom.imprint.ImprintDatePreviewButton
import dev.filmroom.imprint.ImprintDialog
import dev.filmroom.imprint.ImprintTone
import dev.filmroom.model.EditorState
import org.json.JSONObject
import dev.filmroom.border.BorderMemoryAdmission
import dev.filmroom.border.BorderPreview
import dev.filmroom.engine.NativeWorkReservations
import dev.filmroom.imprint.ImprintPlan
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/** Compact tool or titled editor section. Only committed changes enter the recipe and undo history. */
internal class IndependentBorderPanel(
    private val activity: Activity,
    private val state: () -> EditorUiState,
    private val update: (EditorState) -> Unit,
    private val openDate: () -> Unit,
    private val beforeEdit: () -> Unit = {},
    private val previewStates: StateFlow<EditorUiState>? = null,
) {
    private val prefs=activity.getSharedPreferences("independent-border-editor-ui",Context.MODE_PRIVATE)
    private var dialog: AlertDialog? = null
    private var dialogDraft: (() -> Bundle)? = null
    private var pending: Bundle? = null

    fun save(out: Bundle) {
        if (dialog?.isShowing == true) dialogDraft?.invoke()?.let { out.putBundle("border-editor", it) }
    }

    fun restore(saved: Bundle) { pending = saved.getBundle("border-editor") }

    fun dismiss() {
        dialog?.dismiss()
        dialog = null
        dialogDraft = null
    }

    private var draft135=saved("135")
    private var draft120=saved("120")
    private var lastMedium=prefs.getBoolean("last_medium",false)
    private val thumbCache=android.util.LruCache<Pair<Template, Int?>,Bitmap>(14)
    private val detailCache=android.util.LruCache<IndependentBorderTemplate,IndependentBorderArtwork.Detail>(2)
    private fun string(id:Int)=activity.getString(id)
    private fun dp(n:Int)=(n*activity.resources.displayMetrics.density+.5f).toInt()
    // Only these preferences span photos. Older builds also cached lettering
    // and composition sizes here, so normalize on read as well as write.
    private fun Template.stylePreferences() = Template(style, frame = frame, portrait = portrait,
        whiteHoles = whiteHoles, artworkVersion = artworkVersion)
    private fun saved(format:String): Template? {
        val json = prefs.getString(format,null) ?: return null
        val old = runCatching { IndependentBorderSelection.fromJson(JSONObject(json)) as Template }.getOrNull()
            ?: return null
        val style = old.stylePreferences()
        if (style != old) prefs.edit().putString(format,style.json().toString()).apply()
        return style
    }
    private fun remember(s:Template){
        val medium=s.style.isMedium
        val style=s.stylePreferences()
        if (medium == lastMedium && style == (if (medium) draft120 else draft135)) return
        if(medium)draft120=style else draft135=style
        lastMedium=medium
        prefs.edit().putString(if(medium)"120" else "135",style.json().toString()).putBoolean("last_medium",medium).apply()
    }
    private fun default(medium:Boolean):Template {
        val src=state().photo
        val portrait=state().parameters.crop.transform.targetAspect?.let{it<1.0}
            ?: (src?.let{it.originalHeight>it.originalWidth} ?: false)
        return Template(style=if(medium)IndependentBorderTemplate.SINGLE_RAIL_120 else IndependentBorderTemplate.SOLID_SQUARES_135,
            portrait=portrait,whiteHoles=!medium)
    }
    private fun preferred(medium:Boolean): Template {
        val style = (if (medium) draft120 else draft135) ?: default(medium)
        return state().borderDrafts.applySize(style)
    }
    // The destination supplies its style and this photo's last size for that gauge.
    // Carry the current orientation, visible frame number and lettering intent:
    // null follows the target gauge, "" hides the mark, other text is shared.
    private fun forFormat(current: Template, medium: Boolean): Template =
        if (current.style.isMedium == medium) current
        else preferred(medium).copy(
            portrait = current.portrait,
            frame = current.displayedFrame,
            modelMark = current.modelMark,
            shortMark = null,
        )
    // The landscape panel can be edited while a released frame-size swipe is
    // still settling. Finish it before reading the state for the next change.
    private fun editState(): EditorUiState {
        if (state().compositionEditing) {
            beforeEdit()
            state().parameters.activeIndependentBorder?.let { remember(it) }
        }
        return state()
    }
    private fun mutate(transform:(Template)->Template){
        val s=editState();val t=s.parameters.activeIndependentBorder ?:return
        if(!s.editable)return
        val next=transform(t)
        if(next!=t){remember(next);update(s.parameters.selectIndependentBorder(next))}
    }
    fun create(sectionTitle: TextView? = null): View {
        val s = state()
        val active = s.parameters.activeIndependentBorder
        if (!s.compositionEditing && active != null) remember(active)
        val t = active ?: s.disabledBorder ?: preferred(lastMedium)
        val on = active != null
        val enabled = s.editable && on
        val medium = t.style.isMedium
        val master = toggle(string(R.string.border_panel_tool), on, s.editable, "border-master-switch") { checked ->
            val now = editState()
            if (now.editable) {
                val selected = now.parameters.activeIndependentBorder
                if (checked && selected == null) {
                    val next = now.disabledBorder ?: preferred(lastMedium)
                    remember(next)
                    update(now.parameters.selectIndependentBorder(next))
                } else if (!checked && selected != null) {
                    remember(selected)
                    update(now.parameters.selectIndependentBorder(IndependentBorderSelection.Off))
                }
            }
        }
        val holes = toggle(string(R.string.independent_border_white_holes), t.whiteHoles,
            enabled && !medium, "border-white-holes") { checked ->
            mutate { if (it.style.isMedium) it else it.copy(whiteHoles = checked) }
        }
        val exposure = toggle(string(R.string.border_panel_exposure_short), s.parameters.imprint.exposure,
            enabled, "border-exposure") { checked ->
            val now = editState()
            if (now.editable && now.parameters.activeIndependentBorder != null)
                update(now.parameters.copy(imprint = now.parameters.imprint.copy(exposure = checked)))
        }
        val format = formats(medium, enabled) { use120 -> mutate { forFormat(it, use120) } }
        val names = listOf(string(R.string.border_panel_landscape_short), string(R.string.border_panel_portrait_short))
        val orientationChoice = segments("border-orientation", names, if (t.portrait) 1 else 0, enabled) { i ->
            mutate { it.copy(portrait = i == 1) }
        }
        val style = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(0, dp(6), 0, dp(6))
            showThumbnail(t)
        }
        val styleButton = previewButton("border-style-preview", IndependentBorderUi.title(activity,t.style),
            style, enabled) { showStyles() }

        val settings = s.parameters.imprint
        val date = s.photo?.let { ImprintContent.displayDateTime(it.photoMetadata,settings)?.toLocalDate() }
        val dateStyle = settings.selectedDateStyle
        val specimen = ImprintContent.formatDate(date ?: ImprintDialog.sampleDate, dateStyle)
        val muted = !settings.dateEnabled || date == null
        val dateImage = ImprintDatePreviewButton(activity, specimen, dateStyle, settings.size, settings.glow,
            FilmroomPalette.surface, FilmroomPalette.muted, muted, ImprintTone.forFilm(s.parameters.isMonochromeFilm)).apply {
            tag = "border-date-glyph"
            background = null
            isClickable = false
            isFocusable = false
            setPadding(0, dp(4), 0, dp(4))
            alpha = if (muted) .56f else 1f
        }
        val dateLabel = listOfNotNull(string(R.string.border_panel_date),
            date?.toString() ?: ImprintText.STYLE_SAMPLE.text(activity),
            string(R.string.border_panel_off).takeIf { !settings.dateEnabled }).joinToString(" · ")
        val dateButton = previewButton("border-date-preview", dateLabel, dateImage, s.editable, openDate)
        val mark = row().apply {
            tag = "border-edit-mark"
            val name = when (val custom = t.modelMark) {
                "" -> string(R.string.border_panel_hidden)
                null -> s.parameters.selectIndependentBorder(t).resolvedIndependentBorder?.modelMark?.ifEmpty { null }
                    ?: string(R.string.border_panel_no_reference)
                else -> custom
            }
            addView(caption(string(R.string.border_panel_mark_short)))
            addView(caption(name, muted = true).apply {
                tag = "border-mark-value"
                maxLines = 2
                includeFontPadding = false
            }, weight())
            addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_border_edit_mark)
                setColorFilter(FilmroomPalette.muted)
            }, dp(17), dp(17))
            action(enabled, string(R.string.border_panel_edit_mark) + " · " + name) { showInput(true) }
        }
        val n = t.displayedFrame
        val frame = row().apply {
            addView(caption(string(R.string.border_panel_frame_short)).apply {
                tag = "border-frame-label"
                isEnabled = enabled
                alpha = if (enabled) 1f else .38f
            }, weight(1.12f))
            fun numberButton(label: String, key: String, hint: Int, available: Boolean, click: () -> Unit) =
                chip(label, false, enabled && available, click).apply {
                    tag = key
                    contentDescription = string(hint) + " · " + n
                    setPadding(0, 0, 0, 0)
                    minimumWidth = 0
                    minWidth = 0
                    textSize = 16f
                }
            addView(numberButton("−", "border-previous-frame", R.string.border_panel_previous_frame, n > 1) {
                mutate { it.copy(frame = (it.displayedFrame - 1).coerceAtLeast(1)) }
            }, weight())
            addView(numberButton(n.toString(), "border-edit-frame", R.string.border_panel_frame, true) {
                showInput(false)
            }.apply { setTextColor(FilmroomPalette.accent); textSize = 14f }, weight())
            addView(numberButton("+", "border-next-frame", R.string.border_panel_next_frame, n < 99) {
                mutate { it.copy(frame = (it.displayedFrame + 1).coerceAtMost(99)) }
            }, weight())
        }
        return column().apply {
            tag = "independent-border-panel"
            if (sectionTitle == null) {
                setPadding(dp(4), dp(2), dp(4), dp(4))
                addRow("border-switches", pair(master, exposure))
                addRow("border-format-orientation", row().apply {
                    addView(format, weight())
                    addView(orientationChoice, weight())
                    addView(holes, weight(1.22f).apply { marginStart = dp(9) })
                })
                addRow("border-previews", pair(styleButton, dateButton))
                addRow("border-letters", pair(mark, frame))
            } else {
                // The switch already has an accessible name. Give it a single visible label.
                master.text = null
                master.isAccessibilityHeading = true
                sectionTitle.minimumHeight = dp(48)
                sectionTitle.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                sectionTitle.isFocusable = false
                sectionTitle.isEnabled = master.isEnabled
                if (master.isEnabled) sectionTitle.setOnClickListener { master.performClick() }
                addView(row().apply {
                    addView(sectionTitle, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(master, LinearLayout.LayoutParams(-2, -2))
                }, -1, -2)
                addPaneRow("border-switches", exposure, holes, 112)
                addPaneRow("border-format-orientation", format, orientationChoice, 106)
                addPaneRow("border-previews", styleButton, dateButton, 96, scaleText = false)
                addPaneRow("border-letters", mark, frame, 198)
            }
            if (enabled && pending != null) doOnLayout {
                val draft = pending ?: return@doOnLayout
                pending = null
                if (draft.getString("source") == state().photo?.cacheKey) when (draft.getString("kind")) {
                    "mark" -> showInput(true, draft)
                    "frame" -> showInput(false, draft)
                    "style" -> showStyles(draft)
                }
            }
        }
    }

    private fun weight(value: Float = 1f) = LinearLayout.LayoutParams(0, -1, value)
    private fun caption(value: String, muted: Boolean = false) = TextView(activity).apply {
        text = value
        textSize = if (muted) 12f else 13f
        setTextColor(if (muted) FilmroomPalette.muted else FilmroomPalette.ink)
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(2),0,dp(2),0)
    }
    private fun pair(left: View, right: View) = row().apply {
        addView(left, weight())
        addView(View(activity).apply { setBackgroundColor(FilmroomPalette.divider) },
            LinearLayout.LayoutParams(dp(1),dp(20)).apply { setMargins(dp(9),0,dp(9),0) })
        addView(right, weight())
    }

    // The right pane can be only 240dp on an unfolded device. Reflow within
    // the existing vertical scroller and keep focus and checked state on resize.
    private fun LinearLayout.addPaneRow(key: String, leading: View, trailing: View, cellDp: Int, scaleText: Boolean = true) {
        val scale = if (scaleText) resources.configuration.fontScale.coerceAtLeast(1f) else 1f
        val rowHeight = maxOf(dp(48), (dp(34) * scale).toInt())
        val requiredWidth = (dp(cellDp) * scale * 2).toInt() + dp(19)
        addView(View(activity).apply { setBackgroundColor(FilmroomPalette.divider) }, -1, dp(1))
        addView(object : LinearLayout(activity) {
            init {
                tag = key
                isBaselineAligned = false
                gravity = Gravity.CENTER_VERTICAL
                addView(leading, weight())
                addView(View(activity).apply { setBackgroundColor(FilmroomPalette.divider) },
                    LayoutParams(dp(1), dp(20)).apply { setMargins(dp(9), 0, dp(9), 0) })
                addView(trailing, weight())
            }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val stacked = MeasureSpec.getSize(widthMeasureSpec) < requiredWidth
                if (stacked != (orientation == VERTICAL)) {
                    orientation = if (stacked) VERTICAL else HORIZONTAL
                    getChildAt(1).visibility = if (stacked) GONE else VISIBLE
                    for (index in intArrayOf(0, 2)) {
                        getChildAt(index).layoutParams = if (stacked) LayoutParams(-1, rowHeight) else weight()
                    }
                }
                val height = if (stacked) rowHeight * 2 else rowHeight
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
            }
        }, -1, -2)
    }

    private fun LinearLayout.addRow(key: String, controls: LinearLayout) {
        if (childCount != 0) addView(View(activity).apply { setBackgroundColor(FilmroomPalette.divider) }, -1, dp(1))
        // Keep both segments reachable even with system accessibility fonts.
        val font = resources.configuration.fontScale
        val large = font > 1.22f
        val base = when (key) {
            "border-letters" -> 344
            "border-format-orientation" -> 294
            else -> 274
        }
        val min = (dp(base) * maxOf(1f,font)).toInt()
        val height = maxOf(dp(48), (dp(34) * font).toInt())
        if (large || resources.configuration.screenWidthDp < 320) {
            addView(HorizontalScrollView(activity).apply {
                tag = key
                isFillViewport = true
                isHorizontalScrollBarEnabled = false
                // HorizontalScrollView can pass UNSPECIFIED width even to a fixed-width child.
                controls.minimumWidth = min
                addView(controls, ViewGroup.LayoutParams(min, -1))
            }, -1, height)
        } else {
            controls.tag = key
            addView(controls, -1, height)
        }
    }
    private fun View.action(enabled: Boolean, name: String, click: () -> Unit) {
        isEnabled = enabled
        alpha = if (enabled) 1f else .38f
        contentDescription = name
        isFocusable = true
        background = choiceBackground(false)
        setOnClickListener { if (isEnabled) { haptic(); click() } }
    }
    private fun previewButton(key: String, name: String, view: View, enabled: Boolean, click: () -> Unit) = row().apply {
        tag = key
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(view, weight())
        addView(caption("›", true).apply { textSize = 20f; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO })
        action(enabled, name, click)
    }

    private fun formats(medium: Boolean, enabled: Boolean, choose: (Boolean) -> Unit) =
        segments("border-format", listOf("135", "120"), if (medium) 1 else 0, enabled) { choose(it == 1) }

    private fun segments(key: String, names: List<String>, index: Int, enabled: Boolean, choose: (Int) -> Unit) =
        object : RadioGroup(activity) {
            // The whole two-way switch is one touch target. Keep both radio choices
            // independently addressable for keyboard and accessibility actions.
            override fun onInterceptTouchEvent(ev: MotionEvent) = isEnabled
        }.apply {
            tag = "$key-switch"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isEnabled = enabled
            alpha = if (enabled) 1f else .38f
            fun capsule(color: Int) = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(color)
            }
            background = android.graphics.drawable.InsetDrawable(capsule(FilmroomPalette.inset), dp(2), dp(6), dp(2), dp(6))
            setPadding(dp(5), 0, dp(5), 0)
            setOnClickListener { if (isEnabled) getChildAt(1 - index).performClick() }
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            names.forEachIndexed { i, label ->
                val active = i == index
                val option = HapticRadioButton(activity).apply {
                    id = View.generateViewId()
                    text = label
                    tag = "$key:" + if (key == "border-format") label else i
                    buttonDrawable = null
                    gravity = Gravity.CENTER
                    setPadding(0, 0, 0, 0)
                    textSize = 12f
                    isSingleLine = true
                    setHorizontallyScrolling(false)
                    isDuplicateParentStateEnabled = !active
                    isSelected = active
                    isEnabled = enabled
                    setTextColor(if (active) FilmroomPalette.onAccent else FilmroomPalette.ink)
                    val fill = if (active) FilmroomPalette.accent else Color.TRANSPARENT
                    background = android.graphics.drawable.InsetDrawable(
                        RippleDrawable(ColorStateList.valueOf(0x22FFFFFF), capsule(fill), capsule(Color.WHITE)),
                        0, dp(9), 0, dp(9)
                    )
                    setOnClickListener { if (enabled && !active) choose(i) }
                }
                addView(option, RadioGroup.LayoutParams(0, dp(48), 1f))
                if (active) check(option.id)
            }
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
    private fun showStyles(restored: Bundle? = null) {
        val now = editState()
        val before = now.parameters.activeIndependentBorder ?: return
        if (!now.editable || dialog?.isShowing == true) return
        val content = column().apply { tag = "border-style-picker" }
        val picker = AlertDialog.Builder(activity)
            .setTitle(R.string.border_panel_styles)
            .setNegativeButton(ImprintText.CANCEL.text(activity), null)
            .setPositiveButton(ImprintText.APPLY.text(activity), null)
            .create()
        var medium = restored?.getBoolean("medium") ?: before.style.isMedium
        val trials = mutableMapOf<Boolean, IndependentBorderTemplate>()
        listOf(true, false).forEach { format ->
            IndependentBorderTemplate.entries.firstOrNull {
                it.isMedium == format && it.assetKey == restored?.getString("trial-$format")
            }?.let { trials[format] = it }
        }
        fun selected(): Template {
            val base = forFormat(before, medium)
            val style = trials[medium] ?: return base
            return if (style == base.style) base else base.copy(style = style,
                artworkVersion = style.currentArtworkVersion, shortMark = base.shortMark?.takeIf { style.hasShortMark })
        }
        val preview = ImageView(activity).apply {
            tag = "border-trial"
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = sheetSurface(activity, FilmroomPalette.inset, 8)
            clipToOutline = true
        }
        val screenHeight = activity.resources.configuration.screenHeightDp
        val gap = dp((screenHeight * .011f).toInt().coerceIn(4, 10))
        val stripHeight = dp((screenHeight * .042f).toInt().coerceIn(22, 32))
        // Measure inside the sheet, after its title, actions and window insets.
        // Give the grid its full text height first. Only very short windows or
        // large fonts should need to scroll past the minimum usable preview.
        val viewport = object : ScrollView(activity) {
            init {
                isVerticalScrollBarEnabled = false
                addView(content, LayoutParams(-1, -2))
            }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val width = MeasureSpec.getSize(widthMeasureSpec) + dp(40)
                val preferred = if (medium) minOf(dp(216), width * 55 / 100, dp(screenHeight) * 28 / 100)
                    else minOf(dp(174), width * 44 / 100, dp(screenHeight) * 22 / 100)
                val minimum = dp(58)
                val target = preferred.coerceAtLeast(minimum)
                fun sizePreview(height: Int) {
                    if (preview.layoutParams.height == height) return
                    preview.layoutParams.height = height
                    content.forceLayout()
                }
                sizePreview(target)
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                val overflow = content.measuredHeight - measuredHeight
                if (overflow > 0 && target > minimum) {
                    sizePreview((target - overflow).coerceAtLeast(minimum))
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                }
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var rendering: Job? = null
        // A parameter change retains the previous frame until its replacement is ready.
        // Use only the matching processed pixels, including a later detailed refinement.
        fun trialFrame(s: EditorUiState): Pair<Bitmap, EditorState>? {
            if (s.photo !== now.photo || !s.canExport || s.parameters.activeIndependentBorder != before) return null
            val pixels = s.compositionSource?.takeUnless { it.isRecycled } ?: return null
            return pixels to s.parameters
        }
        fun sample(selection: Template) {
            rendering?.cancel()
            preview.showThumbnail(selection)
            val photo = now.photo ?: return
            suspend fun render(frame: Pair<Bitmap, EditorState>) {
                val (source, parameters) = frame
                val params = parameters.selectIndependentBorder(selection)
                val job = currentCoroutineContext()
                try {
                    val bitmap = BorderPreview.owned {
                        val ratio = minOf(1.0, 448.0 / maxOf(source.width, source.height))
                        val tile = Bitmap.createScaledBitmap(source, (source.width*ratio).toInt().coerceAtLeast(1),
                            (source.height*ratio).toInt().coerceAtLeast(1), true)
                        try {
                            val snapshot = checkNotNull(params.independentSnapshot(tile.width, tile.height,
                                photo.originalWidth, photo.originalHeight))
                            val bytes = BorderMemoryAdmission.DECODE_ESTIMATE_BYTES +
                                (if (params.imprint.enabled) ImprintPlan.MAX_WORKING_BYTES else 0L) +
                                snapshot.outputWidth.toLong() * snapshot.outputHeight * 4L
                            BorderMemoryAdmission.withBudget(bytes, { NativeWorkReservations.snapshot(activity) }) {
                                val raster = IndependentBorderArtwork.load(snapshot,activity.assets) { job.ensureActive() }
                                val plan = ImprintPlan.create(params.imprint, photo.photoMetadata,
                                    snapshot.outputWidth, snapshot.outputHeight, snapshot)
                                BorderPreview.compose(tile,snapshot,raster,plan) { job.ensureActive() }
                            }
                        } finally {
                            if (tile !== source) tile.recycle()
                        }
                    }
                    if (!picker.isShowing || trialFrame(state()) != frame) {
                        bitmap.recycle()
                        return
                    }
                    preview.colorFilter = null
                    preview.setImageBitmap(bitmap)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The real artwork detail remains visible if the full sample cannot be composed.
                } catch (_: OutOfMemoryError) {
                    // Same low-memory fallback. The editor state is never changed by a trial.
                }
            }
            rendering = scope.launch {
                delay(80)
                val frames = previewStates?.map { trialFrame(it) }?.distinctUntilChanged()
                    ?: flowOf(trialFrame(state()))
                frames.collectLatest { frame ->
                    if (frame == null) preview.showThumbnail(selection) else render(frame)
                }
            }
        }
        fun commit(next: Template) {
            if (!picker.isShowing || state().photo !== now.photo) return
            mutate { if (it == before) next else it }
            picker.dismiss()
        }
        fun bind() {
            content.removeAllViews()
            content.addView(formats(medium, true) { medium = it; bind() }, -1, dp(48))
            val selection = selected()
            preview.contentDescription = IndependentBorderUi.title(activity, selection.style)
            content.addView(preview, -1, dp(58))
            sample(selection)
            for (styles in IndependentBorderTemplate.entries.filter { it.isMedium == medium }.chunked(2)) {
                val line = row().apply { isBaselineAligned = false }
                for (style in styles) {
                    val candidate = selection.copy(style = style, artworkVersion = style.currentArtworkVersion,
                        shortMark = selection.shortMark?.takeIf { style.hasShortMark })
                    val tile = templateTile(candidate, style == selection.style, stripHeight) {
                        trials[medium] = style
                        bind()
                    }
                    line.addView(tile, LinearLayout.LayoutParams(0,-1,1f).apply {
                        if (line.childCount != 0) marginStart = gap
                    })
                }
                content.addView(line, lp().apply { topMargin = gap })
            }
        }
        bind()
        attach(picker, "style", R.string.border_panel_styles, viewport, { scope.cancel() }) {
            putBoolean("medium", medium)
            trials.forEach { (format, style) -> putString("trial-$format",style.assetKey) }
        }
        picker.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { commit(selected()) }
    }

    private fun showInput(mark: Boolean, restored: Bundle? = null) {
        val now = editState()
        val before = now.parameters.activeIndependentBorder ?: return
        if (!now.editable || dialog?.isShowing == true) return
        val content = column()
        val stockText = if (mark)
            now.parameters.selectIndependentBorder(before.copy(modelMark=null)).resolvedIndependentBorder
                ?.modelMark.orEmpty()
        else ""
        var mode = restored?.getInt("mode") ?: when (before.modelMark) {
            null -> 0
            "" -> 2
            else -> 1
        }
        val initial = if (mark) before.modelMark ?: stockText else before.frame?.toString().orEmpty()
        val input = entry(restored?.getString("text") ?: initial,
            string(if (mark) R.string.ed_custom else R.string.border_panel_original_frame), if (mark) 32 else 2,
            if (mark) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS else InputType.TYPE_CLASS_NUMBER,
            if (mark) "border-mark-input" else "border-frame-input", true)
        val sample = TextView(activity).apply {
            tag = "border-mark-sample"
            setPadding(dp(14),dp(18),dp(14),dp(18))
            setTextColor(0xffe69d50.toInt())
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 14f
        }
        val choices = row()
        val inputLine = row()
        val help = label(R.string.ed_help).apply { visibility = View.GONE }
        val explanation = label(R.string.ed_following)
        if (mark) {
            val strip = column().apply {
                setBackgroundColor(0xff111111.toInt())
                setPadding(dp(10),dp(12),dp(10),0)
                if (!before.style.isMedium) addView(row().apply {
                    repeat(11) {
                        addView(View(activity).apply { setBackgroundColor(0xffeeeeee.toInt()) },
                            LinearLayout.LayoutParams(0,dp(10),1f).apply { setMargins(dp(5),0,dp(5),0) })
                    }
                },-1,-2)
                addView(HorizontalScrollView(activity).apply { addView(sample) },-1,-2)
            }
            content.addView(strip,lp())
            content.addView(choices, LinearLayout.LayoutParams(-1,-2).apply { setMargins(0,dp(10),0,dp(10)) })
            input.contentDescription = string(R.string.border_panel_mark)
            inputLine.addView(input,LinearLayout.LayoutParams(0,-2,1f))
            inputLine.addView(ImageButton(activity).apply {
                tag = "border-mark-info"
                setImageResource(R.drawable.ic_info)
                imageTintList = ColorStateList.valueOf(FilmroomPalette.muted)
                background = null
                action(true,string(R.string.ed_help)) {
                    help.visibility = if (help.visibility == View.GONE) View.VISIBLE else View.GONE
                }
            },dp(48),dp(48))
            content.addView(inputLine, lp())
            content.addView(help,lp())
            content.addView(explanation,lp())
        } else content.addView(input,lp())
        val error = addInlineError(content,if (mark) R.string.independent_border_mark_invalid else R.string.independent_border_number_invalid)
        if (!mark) content.addView(label(R.string.border_panel_frame_help),lp())
        fun updateSample() {
            val value = when (mode) { 0 -> stockText; 1 -> input.text.toString(); else -> "" }
            sample.text = listOfNotNull(before.displayedFrame.toString(),value).joinToString("    ")
        }
        val picker = AlertDialog.Builder(activity)
            .setTitle(if (mark) R.string.border_panel_mark else R.string.border_panel_frame)
            .setNegativeButton(ImprintText.CANCEL.text(activity),null)
            .setPositiveButton(ImprintText.APPLY.text(activity),null)
            .create()
        fun valid(): Boolean {
            val text = input.text.toString()
            val ok = when {
                mark && mode != 1 -> true
                mark && text.isBlank() -> false
                text.isEmpty() -> true
                mark -> text.all { it in ' '..'~' || it == 'Ⅲ' }
                else -> text.toIntOrNull() in 1..99
            }
            if (mark) error.setText(if (text.isBlank()) R.string.ed_required else R.string.independent_border_mark_invalid)
            error.visibility = if (ok) View.GONE else View.VISIBLE
            return ok
        }
        fun applyInput() {
            if (!picker.isShowing || state().photo !== now.photo || !valid()) return
            val text = input.text.toString()
            mutate {
                when {
                    it != before -> it
                    !mark -> it.copy(frame = text.toIntOrNull())
                    else -> it.copy(modelMark = when (mode) { 0 -> null; 1 -> text.trim(); else -> "" }, shortMark = null)
                }
            }
            picker.dismiss()
        }
        input.doAfterTextChanged {
            if (mark) updateSample()
            valid()
        }
        input.setOnEditorActionListener { _, action, event ->
            val done = action == EditorInfo.IME_ACTION_DONE ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP)
            if (done) applyInput()
            done
        }
        fun choose(next: Int) {
            mode = next
            if (picker.isShowing && mode == 0) input.setText(stockText)
            choices.removeAllViews()
            val keys = listOf("border-restore-original-mark","border-custom-mark","border-hide-mark")
            listOf(R.string.ed_follow,R.string.ed_custom,R.string.ed_hide).forEachIndexed { i,id ->
                choices.addView(chip(string(id), mode == i,true) { choose(i) }.apply {
                    tag = keys[i]
                    maxLines = 2
                },LinearLayout.LayoutParams(0,-2,1f).apply { setMargins(dp(2),0,dp(2),0) })
            }
            inputLine.visibility = if (mode == 1) View.VISIBLE else View.GONE
            explanation.visibility = if (mode == 1) View.GONE else View.VISIBLE
            explanation.setText(if (mode == 0) R.string.ed_following else R.string.ed_hidden)
            help.visibility = View.GONE
            updateSample()
            error.visibility = View.GONE
            if (picker.isShowing) {
                val ime = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                if (mode == 1) {
                    input.requestFocus()
                    input.selectAll()
                    ime.showSoftInput(input,InputMethodManager.SHOW_IMPLICIT)
                } else ime.hideSoftInputFromWindow(input.windowToken,0)
            }
        }
        if (mark) choose(mode) else {
            content.addView(chip(string(R.string.border_panel_original_frame), false, true) {
                input.setText("")
            }.apply { tag = "border-reset-frame" })
        }
        attach(picker, if (mark) "mark" else "frame",
            if (mark) R.string.border_panel_mark else R.string.border_panel_frame, content) {
            putString("text",input.text.toString())
            if (mark) putInt("mode",mode)
        }
        picker.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { applyInput() }
        if (mark && mode != 1) return
        valid()
        input.requestFocus()
        input.selectAll()
        picker.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
            android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        input.post {
            if (picker.isShowing) (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun attach(picker: AlertDialog, kind: String, title: Int, content: View, onDismiss: () -> Unit = {}, capture: Bundle.() -> Unit) {
        dialog = picker
        val source = state().photo?.cacheKey
        dialogDraft = { Bundle().apply { putString("source", source); putString("kind", kind); capture() } }
        picker.setOnDismissListener { onDismiss(); if (dialog === picker) { dialog = null; dialogDraft = null } }
        picker.presentSheet(string(title), content, if (kind == "style") .94f else .7f)
    }

    private fun ImageView.showThumbnail(selection: Template) {
        val params = state().parameters
        val baseColor = params.independentNegativeBase
        colorFilter = if (baseColor == null && params.isMonochromeFilm) android.graphics.ColorMatrixColorFilter(
            android.graphics.ColorMatrix().apply { setSaturation(0f) }) else null
        // The square-pair design is identified by its upper rail. Other 135
        // styles show the lower rail and don't need to cache model variants.
        val style = selection.style
        val ink = if (style.isMedium || style == IndependentBorderTemplate.SOLID_SQUARES_135) {
            val resolved = checkNotNull(params.selectIndependentBorder(selection).resolvedIndependentBorder)
            Template(style, frame = resolved.frame, modelMark = resolved.modelMark, shortMark = resolved.shortMark,
                artworkVersion = resolved.artworkVersion)
        } else Template(style, frame = selection.frame)
        val key = ink to baseColor
        setImageBitmap(thumbCache.get(key) ?: loadDetail(ink, baseColor?.let {
            NegativeBorderMaterial(style, it, params.isMonochromeFilm)
        })?.also { thumbCache.put(key,it) })
        if (style.isMedium) return
        val strip = drawable ?: return
        val base = android.graphics.drawable.ColorDrawable(if (selection.whiteHoles) Color.WHITE else Color.BLACK)
        setImageDrawable(android.graphics.drawable.LayerDrawable(arrayOf(base, strip)))
    }

    private fun templateTile(selection:Template,isSelected:Boolean,stripHeight:Int,onTap:()->Unit)=column().apply{
        val style = selection.style
        tag="border-template:${style.assetKey}"
        val desc=IndependentBorderUi.title(activity,style).substringAfter(" · ")
        contentDescription=desc
        isClickable=true;isFocusable=true;this.isSelected=isSelected
        background=choiceBackground(isSelected, if (isSelected) 0x11E8AB57 else Color.TRANSPARENT)
        gravity=Gravity.CENTER
        minimumHeight=dp(48)
        setPadding(dp(4),dp(5),dp(4),dp(4))
        setOnClickListener{haptic();onTap()}
        addView(ImageView(activity).apply{
            tag="border-template-detail:${style.assetKey}"
            importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            scaleType=ImageView.ScaleType.FIT_CENTER
            showThumbnail(selection)
        },LinearLayout.LayoutParams(-1,stripHeight))
        addView(TextView(activity).apply{
            text=desc;textSize=13f;gravity=Gravity.CENTER
            importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setTextColor(if(isSelected)FilmroomPalette.accent else FilmroomPalette.ink)
        },lp().apply { topMargin=dp(4) })
    }

    private fun loadDetail(selection:Template, material: NegativeBorderMaterial?):Bitmap?=runCatching {
        val style = selection.style
        val detail = detailCache.get(style) ?: run {
            val bounds = if (style.isMedium)
                detailBounds(style, IndependentMediumRailPlan.WINDOW_WIDTH, IndependentMediumRailPlan.HEIGHT)
            else detailBounds(style, IndependentFull135.WIDTH, IndependentFull135.HEIGHT)
            IndependentBorderArtwork.Detail(style, activity.assets, bounds).also { detailCache.put(style, it) }
        }
        val strip = detail.render(selection)
        if (!style.isMedium) return@runCatching try {
            fullThumbnail(style,strip,detail.bounds,material)
        } finally { strip.recycle() }
        // The small 120 crop is mutable and private. Leave the shared atlas untouched.
        if (material != null) {
            val pixels = IntArray(strip.width * strip.height)
            strip.getPixels(pixels,0,strip.width,0,0,strip.width,strip.height)
            for (i in pixels.indices) pixels[i] = material.argb(pixels[i])
            strip.setPixels(pixels,0,strip.width,0,0,strip.width,strip.height)
        }
        strip
    }.getOrNull()

    private fun fullThumbnail(style:IndependentBorderTemplate,source:Bitmap,bounds:Rect,material:NegativeBorderMaterial?):Bitmap {
        val sourcePixels=IntArray(source.width*source.height)
        source.getPixels(sourcePixels,0,source.width,0,0,source.width,source.height)
        val width=bounds.width()/2
        val height=bounds.height()/2
        val output=IntArray(width*height)
        for(y in 0 until height) for(x in 0 until width){
            val point=(bounds.left+2*x+1.0) to (bounds.top+2*y+1.0)
            val art=IndependentFull135.sample(style,point,2.0){sx,sy->
                val ix=(sx-bounds.left).coerceIn(0,source.width-1)
                val iy=(sy-bounds.top).coerceIn(0,source.height-1)
                sourcePixels[iy*source.width+ix]
            }
            output[y*width+x] = material?.argb(art) ?: art
        }
        return Bitmap.createBitmap(output,width,height,Bitmap.Config.ARGB_8888)
    }

    companion object {
        internal fun detailBounds(style:IndependentBorderTemplate,w:Int,h:Int):Rect {
            // Medium atlases hold both rails in one strip. Crop around the identifying mark,
            // leaving both rails visible; cropping the full-width strip unreadably shrinks them.
            if (style == IndependentBorderTemplate.SOLID_SQUARES_135)
                return Rect(w * 330 / IndependentFull135.WIDTH, 0, w * 1480 / IndependentFull135.WIDTH, IndependentFull135.RAIL)
            val cropHeight=if(style.isMedium)h else IndependentFull135.RAIL
            val cropWidth=when {
                style == IndependentBorderTemplate.SPLIT_MARKS_120 -> (cropHeight*22/5).coerceIn(1,w)
                style == IndependentBorderTemplate.SINGLE_RAIL_120 -> (cropHeight*4).coerceIn(1,w)
                style == IndependentBorderTemplate.REVERSE_PLATE_120 -> (cropHeight*4).coerceIn(1,w)
                style.isMedium -> (cropHeight*7/2).coerceIn(1,w)
                else -> w/2
            }
            val center=when (style.assetKey) {
                "07-split"->w*32/72
                "08-one"->w*17/72
                "09-both"->w*22/72
                "10-mplate"->w*114/720
                else->w/2
            }
            val left=(center-cropWidth/2).coerceIn(0,w-cropWidth)
            val bottom=h
            return Rect(left,bottom-cropHeight,left+cropWidth,bottom)
        }
    }
    private fun choiceBackground(selected:Boolean,fill:Int=Color.TRANSPARENT)=RippleDrawable(
        ColorStateList.valueOf(0x22FFFFFF),
        background(fill,if(selected)FilmroomPalette.accent else null),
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
        setOnClickListener{if(isEnabled){haptic();action()}}
    }
    private fun toggle(text:String,checked:Boolean,enabled:Boolean,id:String,action:(Boolean)->Unit) =
        activity.filmroomSwitch(text, checked, enabled, action).apply {
            tag = id
            this.text = text
            maxLines = 2
            setPadding(dp(1), 0, dp(2), 0)
            switchPadding = dp(3)
            textSize = 12f
            setTextColor(FilmroomPalette.ink)
        }

    private fun entry(value:String,hint:String,max:Int,type:Int,id:String,enabled:Boolean)=EditText(activity).apply{
        tag=id;inputType=type;isSingleLine=true;imeOptions=EditorInfo.IME_ACTION_DONE
        filters=arrayOf(InputFilter.LengthFilter(max));setText(value);this.hint=hint;contentDescription=hint
        setPadding(dp(10),0,dp(8),0);minHeight=dp(44);textSize=13f
        setTextColor(FilmroomPalette.ink);setHintTextColor(FilmroomPalette.muted);background=background(FilmroomPalette.inset,FilmroomPalette.divider)
        isEnabled=enabled
    }
    private fun label(name:Int)=TextView(activity).apply {
        text=string(name);textSize=11f;setTextColor(FilmroomPalette.muted);setPadding(dp(2),dp(3),dp(2),dp(3))
    }
    private fun lp()=LinearLayout.LayoutParams(-1,-2)
    private fun row()=LinearLayout(activity).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
    private fun column()=LinearLayout(activity).apply{orientation=LinearLayout.VERTICAL}
}
