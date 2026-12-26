package dev.filmroom.presets

import android.content.res.ColorStateList
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.sheetSurface
import dev.filmroom.ui.Haptic
import dev.filmroom.ui.StillLifeView
import dev.filmroom.ui.DuskEmptyState
import dev.filmroom.ui.haptic

import dev.filmroom.diagnostics.*
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.core.view.doOnAttach
import androidx.core.view.doOnDetach
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import dev.filmroom.EditorUiState
import dev.filmroom.R
import dev.filmroom.i18n.L10n
import dev.filmroom.model.EditorState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Dialog drafts are not edits. Only the explicit Apply button calls the editor's atomic update. */
internal class SavedPresetDialogs(
    private val activity: ComponentActivity,
    private val state: () -> EditorUiState,
    private val apply: (String, EditorState, EditorState) -> Boolean,
    private val scanRecipe: () -> Unit = {},
    private val listReadDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val store = SavedPresetStore(activity)
    private val qrState by lazy { ViewModelProvider(activity)[PresetQrViewModel::class.java].state }
    private var dialog: RecipeSheet? = null
    private var mode: String? = null
    private var source: String? = null
    private var baseline: EditorState? = null
    private var nameField: EditText? = null
    private var selection: String? = null
    private var working = false
    private var listJob: Job? = null
    private var shareJob: Job? = null
    private var expanded: String? = null
    var chooserPending = false
        private set

    init {
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) { chooserPending = false }
        })
    }

    internal var timingObserver: ((String, Long, Boolean) -> Unit)? = null
    private inline fun <T> measured(stage: String, block: () -> T): T {
        val start = System.nanoTime()
        android.os.Trace.beginSection("Recipe $stage")
        try { return block() } finally {
            android.os.Trace.endSection()
            timingObserver?.invoke(stage, System.nanoTime() - start, android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
        }
    }
    private fun text(id: Int, vararg args: Any?) = L10n.text(id, *args)
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density + .5f).toInt()
    private fun active(target: AlertDialog) = dialog === target && target.isShowing &&
        !activity.isFinishing && !activity.isDestroyed && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    // A picker result can still be decoding while the editor is already visible.
    private fun canOpen(): Boolean = dialog == null && qrState.value.phase == "home" &&
        state().let { it.editable && !it.compositionEditing }

    private fun beginTyping(target: RecipeSheet, input: EditText) {
        // The list already owns the window when switching pages. A restored draft
        // instead needs its first window focus before the IME can connect.
        input.requestFocus()
        input.doOnAttach {
            val show = Runnable {
                if (nameField === input && active(target) && input.isAttachedToWindow &&
                    input.hasWindowFocus() && input.isFocused && input.isEnabled) {
                    input.context.getSystemService(InputMethodManager::class.java)
                        ?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
                }
            }
            val tree = input.viewTreeObserver
            val once = object : ViewTreeObserver.OnWindowFocusChangeListener {
                override fun onWindowFocusChanged(hasFocus: Boolean) {
                    if (!hasFocus) return
                    tree.removeOnWindowFocusChangeListener(this)
                    input.post(show)
                }
            }
            if (input.hasWindowFocus()) input.post(show) else tree.addOnWindowFocusChangeListener(once)
            input.doOnDetach {
                input.removeCallbacks(show)
                if (tree.isAlive) tree.removeOnWindowFocusChangeListener(once)
                if (nameField === input) input.finishRecipeTyping()
            }
        }
    }

    private fun save(target: RecipeSheet, draft: String, finished: (Boolean) -> Unit) {
        mode = "save"
        val input = EditText(activity).apply {
            recipeField()
            tag = "saved-preset-name"
            hint = text(R.string.saved_preset_name)
            contentDescription = hint
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_DONE
            setText(draft)
            setSelection(length())
        }
        nameField = input
        val scope = TextView(activity).apply {
            text = text(R.string.recipe_save_brief) + "\n" + text(R.string.saved_preset_scope)
            textSize = 13f
            setTextColor(FilmroomPalette.muted)
            visibility = View.GONE
        }
        val row = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(input, LinearLayout.LayoutParams(0, -2, 1f))
            addView(ImageButton(activity).apply {
                setImageResource(R.drawable.ic_info)
                imageTintList = ColorStateList.valueOf(FilmroomPalette.muted)
                background = null
                contentDescription = text(R.string.recipe_scope_info)
                setOnClickListener {
                    it.haptic()
                    isSelected = !isSelected
                    scope.visibility = if (isSelected) View.VISIBLE else View.GONE
                }
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(row, LinearLayout.LayoutParams(-1, -2))
            addView(scope, LinearLayout.LayoutParams(-1, -2))
        }
        target.page(R.string.saved_preset_save_current, body, R.string.saved_preset_save,
            R.string.saved_preset_cancel, canGoBack = true)
        val commit = target.getButton(AlertDialog.BUTTON_POSITIVE)
        target.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { if (!working) finished(false) }
        input.setOnEditorActionListener { _, action, _ ->
            action == EditorInfo.IME_ACTION_DONE && nameField === input && commit.performClick()
        }
        commit.setOnClickListener {
            if (working || !active(target)) return@setOnClickListener
            val name = try { SavedPresetStore.cleanName(input.text.toString()) }
            catch (error: SavedPresetStore.Failure) { RecipeLog(RecipeAction.SAVE).failed(error); input.error = problem(error); return@setOnClickListener }
            if (!unchanged()) { RecipeLog(RecipeAction.SAVE).end(Outcome.FAILED, RecipeReason.STALE); input.error = text(R.string.saved_preset_stale); return@setOnClickListener }
            val parameters = checkNotNull(baseline)
            working = true
            target.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
            target.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
            target.setCancelable(false); target.setCanceledOnTouchOutside(false)
            input.isEnabled = false
            activity.lifecycleScope.launch {
                var saved = false
                try {
                    withContext(Dispatchers.IO) { store.save(name, parameters) }
                    if (active(target)) {
                        target.window?.decorView?.takeIf(View::hasWindowFocus)?.haptic(Haptic.CONFIRM)
                        Toast.makeText(activity, text(R.string.saved_preset_saved), Toast.LENGTH_SHORT).show()
                        saved = true
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { if (active(target)) input.error = problem(error) }
                finally { if (dialog === target) {
                    working = false
                    input.isEnabled = true
                    target.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                    target.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true
                    target.setCancelable(true); target.setCanceledOnTouchOutside(true)
                    if (saved) finished(true)
                } }
            }
        }
        beginTyping(target, input)
    }

    fun open(selectedId: String? = null, expandedId: String? = null, host: RecipeSheet? = null,
             saveDraft: String? = null) = measured("dialog create") {
        if (!canOpen()) { host?.dismiss(); return@measured }
        val current = state()
        source = current.photo!!.cacheKey
        baseline = current.parameters
        mode = "import"
        selection = selectedId
        val status = TextView(activity).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(0, 0, 0, dp(8))
            textSize = 14f
            tag = "recipe-list-instructions"
            visibility = View.GONE
        }
        val emptyStatus = TextView(activity).apply {
            tag = "recipe-list-empty"
            text = text(R.string.saved_preset_loading)
            gravity = android.view.Gravity.CENTER
            setPadding(dp(24), dp(12), dp(24), dp(12))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val placeholder = FrameLayout(activity).apply {
            addView(emptyStatus, FrameLayout.LayoutParams(-1, -1))
        }
        fun showMessage(message: String) {
            placeholder.removeAllViews()
            emptyStatus.text = message
            placeholder.addView(emptyStatus, FrameLayout.LayoutParams(-1, -1))
            status.visibility = View.GONE
        }
        val list = object : ListView(activity) {
            override fun performItemClick(view: View?, position: Int, id: Long): Boolean {
                // Single-choice lists change their check mark *before* invoking
                // the listener, including queued keyboard and accessibility taps.
                if (!isEnabled || chooserPending) return false
                return super.performItemClick(view, position, id)
            }
        }.apply {
            tag = "saved-preset-list"
            choiceMode = ListView.CHOICE_MODE_SINGLE
            divider = ColorDrawable(0x10ffffff)
            dividerHeight = 1
            isVerticalScrollBarEnabled = false
            emptyView = placeholder
        }
        val qrMenu = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_recipe_scan)
            imageTintList = android.content.res.ColorStateList.valueOf(dev.filmroom.ui.FilmroomPalette.ink)
            contentDescription = text(R.string.preset_qr_import)
            tooltipText = contentDescription
            background = null
            minimumHeight = dp(48); minimumWidth = dp(48)
            setPadding(dp(12), dp(12), dp(12), dp(12)); tag = "recipe-qr-scan"
        }
        val close = ImageButton(activity).apply {
            tag = "recipe-close"
            contentDescription = text(R.string.saved_preset_cancel)
            setImageResource(R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(FilmroomPalette.muted)
            background = null
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        val actions = LinearLayout(activity).apply {
            addView(qrMenu, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(close, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        val viewport = object : FrameLayout(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                // Reserve five slots, including loading, empty and expanded states. The
                // parent still limits the list on a short screen or above the keyboard.
                val cap = 5 * recipeRowHeight() + 4 * list.dividerHeight
                val available = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) cap
                    else minOf(MeasureSpec.getSize(heightMeasureSpec), cap)
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(available, MeasureSpec.EXACTLY))
            }
        }.apply {
            addView(list, FrameLayout.LayoutParams(-1, -2))
            addView(placeholder, FrameLayout.LayoutParams(-1, -1))
        }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "no-sheet-scroll"
            addView(status, LinearLayout.LayoutParams(-1, -2))
            addView(viewport, LinearLayout.LayoutParams(-1, -2, 1f))
            setPadding(0, 0, 0, dp(if (resources.configuration.screenHeightDp <= 380) 4 else 12))
        }
        val target = host ?: RecipeSheet(activity)
        track(target)
        close.setOnClickListener { if (!working) { it.haptic(); target.cancel() } }
        fun styleSave() {
            target.getButton(AlertDialog.BUTTON_NEUTRAL).apply {
                val plus = activity.getDrawable(R.drawable.ic_recipe_plus)?.mutate()
                plus?.setBounds(0, 0, dp(17), dp(17))
                compoundDrawablePadding = dp(3)
                setCompoundDrawablesRelative(plus, null, null, null)
                // Choose the label before the sheet measures its equal-height buttons. A late
                // replacement leaves the footer as tall as the initial two-line label.
                if (resources.configuration.screenHeightDp <= 380) {
                    val sheetWidth = target.window?.attributes?.width?.takeIf { it > 0 }
                        ?: dp(resources.configuration.screenWidthDp)
                    val available = (sheetWidth - dp(50)) / 2 - compoundPaddingLeft - compoundPaddingRight
                    if (paint.measureText(text.toString()) > available) {
                        contentDescription = text
                        text = L10n.text(R.string.saved_preset_save)
                    }
                }
            }
        }
        var summaries = emptyMap<String, RecipeSummary?>()
        expanded = expandedId
        var pendingDelete: String? = null
        var keyboardActions = false
        var items = emptyList<SavedPresetStore.Preset>()
        fun selected() = items.firstOrNull { it.id == selection }
        fun buttons() {
            if (mode != "import") return
            val ready = !working && shareJob == null
            list.isEnabled = ready
            qrMenu.isEnabled = ready
            target.findViewById<Button>(R.id.recipe_action_share)?.isEnabled = ready
            target.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = ready && pendingDelete == null && selected() != null
            target.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = ready
        }
        var retryingRead = false
        lateinit var reload: () -> Unit
        lateinit var displayList: (Boolean) -> Unit
        fun canAct() = !working && shareJob == null && !chooserPending && mode == "import" && active(target)
        fun share(item: SavedPresetStore.Preset) {
            if (!canAct()) return
            status.visibility = View.GONE
            shareJob = activity.lifecycleScope.launch(start = CoroutineStart.LAZY) {
                try {
                    chooserPending = PresetQrShareDialog(activity).show(item) { active(target) }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) {
                    if (active(target)) {
                        status.text = text(when {
                            error is PresetQrCodec.Failure && error.problem == PresetQrCodec.Problem.TOO_LARGE -> R.string.preset_qr_too_large
                            error is PresetQrCodec.Failure && error.problem == PresetQrCodec.Problem.INCOMPATIBLE ||
                                error is SavedPresetStore.Failure && error.problem == SavedPresetStore.Problem.INCOMPATIBLE -> R.string.preset_qr_incompatible
                            else -> R.string.preset_qr_share_failed
                        })
                        status.visibility = View.VISIBLE
                    }
                } finally {
                    if (shareJob === coroutineContext[Job]) {
                        shareJob = null
                        buttons()
                    }
                }
            }
            buttons()
            shareJob?.start()
        }
        fun expand(id: String?, confirm: Boolean = false, keyboard: Boolean = keyboardActions): Boolean {
            if (!canAct()) return false
            val restoreFocus = keyboardActions && id == null
            keyboardActions = keyboard && id != null
            list.setItemsCanFocus(keyboardActions)
            list.descendantFocusability = if (keyboardActions) ViewGroup.FOCUS_AFTER_DESCENDANTS
                else ViewGroup.FOCUS_BLOCK_DESCENDANTS
            if (restoreFocus) list.requestFocus()
            expanded = id
            pendingDelete = id.takeIf { confirm }
            (list.adapter as? BaseAdapter)?.notifyDataSetChanged()
            buttons()
            if (id != null) {
                list.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        list.viewTreeObserver.removeOnPreDrawListener(this)
                        if (!canAct() || expanded != id) return true
                        val position = items.indexOfFirst { it.id == id }
                        if (position < 0) return true
                        val row = list.getChildAt(position - list.firstVisiblePosition)
                        if (row == null) list.setSelection(position)
                        else {
                            if (row.bottom > list.height) list.scrollListBy(row.bottom - list.height)
                            if (keyboardActions) {
                                val first = if (confirm) row.findViewWithTag<Button>("recipe-delete-cancel")
                                    else row.findViewById<Button>(R.id.recipe_action_share)
                                first?.requestFocusFromTouch()
                            }
                        }
                        return true
                    }
                })
            }
            return true
        }
        fun delete(item: SavedPresetStore.Preset) {
            if (!canAct() || pendingDelete != item.id) return
            working = true; buttons()
            close.isEnabled = false
            target.setCancelable(false); target.setCanceledOnTouchOutside(false)
            activity.lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) { store.delete(item.id) }
                    if (active(target)) {
                        if (selection == item.id) selection = null
                        expanded = null
                        pendingDelete = null
                        if (keyboardActions) {
                            keyboardActions = false
                            list.setItemsCanFocus(false)
                            list.requestFocus()
                        }
                        reload()
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { if (active(target)) {
                    working = false; status.visibility = View.VISIBLE; status.text = problem(error); buttons()
                    close.isEnabled = true
                    target.setCancelable(true); target.setCanceledOnTouchOutside(true)
                } }
            }
        }
        fun showActions(item: SavedPresetStore.Preset) = expand(if (expanded == item.id) null else item.id)
        qrMenu.setOnClickListener {
            if (!canAct()) return@setOnClickListener
            it.haptic()
            target.dismiss()
            scanRecipe()
        }
        reload = {
            // An empty read may complete before launch returns. Register ownership before
            // starting it, so only the current reload can unlock the sheet.
            val previous = listJob
            val readTask = activity.lifecycleScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val loaded = withContext(listReadDispatcher) { measured("store read and names") {
                        val presets = store.list()
                        presets to presets.associate { item ->
                            // Unknown future snapshots remain listable and deletable.
                            item.id to try { RecipeSummary.read(activity, item.parameters()) }
                            catch (_: SavedPresetStore.Failure) { null }
                        }
                    } }
                    if (!active(target) || mode != "import" || listJob !== coroutineContext[Job]) return@launch
                    measured("list bind") {
                        retryingRead = false
                        items = loaded.first
                        if (items.none { it.id == selection }) selection = null
                        summaries = loaded.second
                        list.adapter = object : BaseAdapter() {
                            override fun getCount() = items.size
                            override fun getItem(position: Int) = items[position]
                            override fun getItemId(position: Int) = position.toLong()
                            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                                (convertView as? RecipeRow ?: RecipeRow(activity)).apply {
                                    val item = items[position]
                                    lead.bind(item.name, summaries[item.id])
                                    more.contentDescription = text(R.string.recipe_more, item.name)
                                    more.setOnClickListener { it.haptic(); showActions(item) }
                                    more.isFocusable = false
                                    setChecked(selection == item.id)
                                    this.actions(
                                        expanded == item.id, pendingDelete == item.id, item.name, keyboardActions,
                                        onShare = { if (expanded == item.id && pendingDelete == null) share(item) },
                                        onDelete = { if (expanded == item.id) expand(item.id, confirm = true) },
                                        onCancel = { if (pendingDelete == item.id) expand(item.id) },
                                        onConfirm = { delete(item) }
                                    )
                                    accessibilityDelegate = object : View.AccessibilityDelegate() {
                                        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                                            super.onInitializeAccessibilityNodeInfo(host, info)
                                            info.isCheckable = true
                                            info.isChecked = selection == item.id
                                            info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.recipe_action_share, text(R.string.preset_qr_share)))
                                            info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.recipe_action_delete, text(R.string.saved_preset_delete)))
                                        }
                                        override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean = when (action) {
                                            R.id.recipe_action_share -> { share(item); true }
                                            R.id.recipe_action_delete -> expand(item.id, confirm = true)
                                            else -> super.performAccessibilityAction(host, action, args)
                                        }
                                    }
                                }
                        }
                        if (selection != null) list.setItemChecked(items.indexOfFirst { it.id == selection }, true)
                        status.visibility = View.GONE
                        if (items.isEmpty()) {
                            placeholder.removeAllViews()
                            placeholder.addView(ScrollView(activity).apply {
                                isFillViewport = true
                                addView(DuskEmptyState(activity, DuskEmptyState.Scene.RECIPES))
                            }, FrameLayout.LayoutParams(-1, -1))
                        }
                    }
                    expanded?.let { id ->
                        val index = items.indexOfFirst { it.id == id }
                        if (index >= 0) list.setSelection(index) else expanded = null
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { if (active(target) && mode == "import" && listJob === coroutineContext[Job]) {
                    items = emptyList(); summaries = emptyMap(); list.adapter = null
                    placeholder.removeAllViews()
                    val errorBody = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER
                        addView(StillLifeView(activity, StillLifeView.Scene.RECIPES))
                        addView(TextView(activity).apply {
                            text = text(R.string.recipe_read_failed)
                            setPadding(0,dp(8),0,dp(if (retryingRead) 0 else 18))
                            textSize = 18f; setTextColor(FilmroomPalette.ink)
                            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                        })
                        if (retryingRead) addView(TextView(activity).apply {
                            text = text(R.string.recipe_read_help); textSize = 13f
                            setTextColor(FilmroomPalette.muted); gravity = Gravity.CENTER
                            setPadding(0, dp(6), 0, dp(18))
                        })
                        addView(Button(activity).apply {
                            tag = "recipe-retry"
                            text = text(R.string.raw_restore_retry_action); isAllCaps = false
                            background = sheetSurface(context, 0xff343434.toInt())
                            setTextColor(FilmroomPalette.ink)
                            minHeight = dp(48)
                            setOnClickListener {
                                if (working || !active(target)) return@setOnClickListener
                                it.haptic(); isEnabled = false
                                retryingRead = true
                                showMessage(text(R.string.saved_preset_loading))
                                reload()
                            }
                        })
                    }
                    placeholder.addView(ScrollView(activity).apply {
                        isFillViewport = true; addView(errorBody)
                    }, FrameLayout.LayoutParams(-1, -1))
                } }
                finally { if (dialog === target && mode == "import" && listJob === coroutineContext[Job]) {
                    working = false; buttons()
                    close.isEnabled = true
                    target.setCancelable(true); target.setCanceledOnTouchOutside(true)
                } }
            }
            listJob = readTask
            previous?.cancel()
            readTask.start()
        }
        list.setOnItemClickListener { _, _, position, _ ->
            if (canAct()) {
                val id = items.getOrNull(position)?.id
                if (id != null && id != selection) list.haptic()
                selection = id
                if (expanded != null) expand(null) else buttons()
            }
        }
        list.setOnItemLongClickListener { _, _, position, _ -> items.getOrNull(position)?.let(::showActions) ?: false }
        list.setOnKeyListener { _, code, event ->
            if (event.action == KeyEvent.ACTION_UP && (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_F10 && event.isShiftPressed)) {
                val index = list.selectedItemPosition.takeIf { it >= 0 } ?: list.checkedItemPosition
                val anchor = list.getChildAt(index - list.firstVisiblePosition)
                items.getOrNull(index)?.let { if (anchor != null) expand(it.id, keyboard = true) else false } ?: false
            } else false
        }
        fun finishSave(saved: Boolean) {
            nameField?.finishRecipeTyping()
            nameField = null
            displayList(saved || list.adapter == null)
        }
        fun beginSave(draft: String) {
            listJob?.cancel()
            listJob = null
            expanded = null
            pendingDelete = null
            save(target, draft, ::finishSave)
        }
        target.navigateUp = {
            when {
                working -> true
                shareJob != null -> { shareJob?.cancel(); true }
                mode == "save" -> { finishSave(false); true }
                pendingDelete != null -> expand(expanded)
                expanded != null -> expand(null)
                else -> false
            }
        }
        displayList = { refresh ->
            mode = "import"
            if (refresh) {
                // Never reattach stale rows or the old empty state after a write. A null adapter
                // also tells a subsequent save/cancel that the pending read still needs to run.
                list.adapter = null
                items = emptyList()
                summaries = emptyMap()
                showMessage(text(R.string.saved_preset_loading))
            }
            target.page(R.string.saved_preset_import, body, R.string.saved_preset_apply,
                neutral = R.string.saved_preset_save_current, actions = actions)
            styleSave()
            keyboardActions = false
            list.setItemsCanFocus(false)
            if (list.adapter != null) (list.adapter as BaseAdapter).notifyDataSetChanged()
            target.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                if (!canAct()) return@setOnClickListener
                if (!unchanged()) {
                    if (items.isEmpty()) showMessage(text(R.string.saved_preset_stale))
                    else { status.visibility = View.VISIBLE; status.text = text(R.string.saved_preset_stale) }
                    return@setOnClickListener
                }
                beginSave("")
            }
            target.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!canAct() || pendingDelete != null) return@setOnClickListener
                val item = selected() ?: return@setOnClickListener
                if (!unchanged()) { RecipeLog(RecipeAction.APPLY, correlation = RecipeCorrelation.forApply(item.id)).end(Outcome.FAILED, RecipeReason.STALE); status.visibility = View.VISIBLE; status.text = text(R.string.saved_preset_stale); return@setOnClickListener }
                working = true; buttons()
                listJob = activity.lifecycleScope.launch {
                    val log = RecipeLog(RecipeAction.APPLY, correlation = RecipeCorrelation.forApply(item.id))
                    try {
                        log.at(RecipeStep.PARAMETERS)
                        val parameters = withContext(Dispatchers.IO) { measured("apply parse and stocks") { item.parameters().also(::validateStocks) } }
                        if (!active(target)) { log.end(Outcome.CANCELLED, RecipeReason.INACTIVE); return@launch }
                        log.at(RecipeStep.COMMIT)
                        if (unchanged() && apply(checkNotNull(source), checkNotNull(baseline), parameters)) {
                            target.window?.decorView?.takeIf(View::hasWindowFocus)?.haptic(Haptic.CONFIRM)
                            log.end(Outcome.SUCCESS)
                            target.dismiss()
                        }
                        else { log.end(Outcome.FAILED, RecipeReason.STALE); status.visibility = View.VISIBLE; status.text = text(R.string.saved_preset_stale) }
                    } catch (cancelled: CancellationException) { log.failed(cancelled); throw cancelled }
                    catch (error: Exception) { log.failed(error); if (active(target)) { status.visibility = View.VISIBLE; status.text = problem(error) } }
                    finally { if (dialog === target) { working = false; buttons() } }
                }
            }
            buttons()
            // Do not block the opening call on cold I/O.
            if (refresh) list.postOnAnimation { if (canAct()) reload() }
        }
        if (saveDraft != null) beginSave(saveDraft) else displayList(true)
    }

    private fun unchanged() = state().let { it.editable && !it.compositionEditing && it.photo?.cacheKey == source && it.parameters == baseline }
    private fun validateStocks(parameters: EditorState) {
        val rows = org.json.JSONObject(activity.assets.open("engine-data/profile_catalog.json").bufferedReader().use { it.readText() }).getJSONArray("profiles")
        if (!dev.filmroom.model.StockSelectionValidation.isSupported(parameters, rows))
            throw SavedPresetStore.Failure(SavedPresetStore.Problem.INCOMPATIBLE)
    }
    private fun track(target: RecipeSheet) {
        dialog = target
        working = false
        target.setOnDismissListener { if (dialog === target) clear() }
    }

    private fun clear() {
        nameField?.takeIf { it.isAttachedToWindow }?.finishRecipeTyping()
        dialog?.navigateUp = null
        dialog = null
        listJob?.cancel()
        listJob = null
        shareJob?.cancel()
        shareJob = null
        expanded = null
        chooserPending = false
        mode = null
        nameField = null
        working = false
    }

    fun capture(): Bundle? {
        if (dialog?.isShowing != true || working) return null
        return Bundle().apply {
            putString("mode", mode); putString("source", source); putString("baseline", baseline?.let { SavedPresetStore.snapshot(it) })
            putString("name", nameField?.text?.toString()); putString("selection", selection)
            // Restoring a list must never replay a share, even after a configuration change.
            putString("expanded", expanded)
        }
    }
    fun restore(saved: Bundle) {
        val expected = runCatching { EditorState.fromJson(saved.getString("baseline") ?: return) }.getOrNull() ?: return
        if (state().photo?.cacheKey != saved.getString("source") || state().parameters != expected) return
        open(saved.getString("selection"), saved.getString("expanded"),
            saveDraft = if (saved.getString("mode") == "save") saved.getString("name").orEmpty() else null)
    }
    fun close() {
        val target = dialog
        clear()
        target?.dismiss()
    }
    private fun problem(error: Exception) = text(when ((error as? SavedPresetStore.Failure)?.problem) {
        SavedPresetStore.Problem.INVALID_NAME -> R.string.saved_preset_invalid_name
        SavedPresetStore.Problem.DUPLICATE_NAME -> R.string.saved_preset_duplicate_name
        SavedPresetStore.Problem.FULL -> R.string.saved_preset_full
        SavedPresetStore.Problem.INCOMPATIBLE -> R.string.saved_preset_incompatible
        SavedPresetStore.Problem.UNREADABLE -> R.string.saved_preset_unreadable
        else -> R.string.saved_preset_write_failed
    })
}
