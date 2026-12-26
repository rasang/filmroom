package dev.filmroom.presets

import android.content.res.ColorStateList
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.presentSheet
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
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import dev.filmroom.EditorUiState
import dev.filmroom.R
import dev.filmroom.i18n.L10n
import dev.filmroom.model.EditorState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Dialog drafts are not edits. Only the explicit Apply button calls the editor's atomic update. */
internal class SavedPresetDialogs(
    private val activity: ComponentActivity,
    private val state: () -> EditorUiState,
    private val apply: (String, EditorState, EditorState) -> Boolean,
    private val showReadable: (AlertDialog) -> Unit,
    private val scanRecipe: () -> Unit = {},
) {
    private val store = SavedPresetStore(activity)
    private var dialog: AlertDialog? = null
    private var confirmation: AlertDialog? = null
    private var mode: String? = null
    private var source: String? = null
    private var baseline: EditorState? = null
    private var nameField: EditText? = null
    private var selection: String? = null
    private var working = false
    private var listJob: Job? = null
    private var actionMenu: AlertDialog? = null
    private var shareDialog: PresetQrShareDialog? = null
    private var returnToList = false
    private var nextDialog: (() -> Unit)? = null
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
    private fun canOpen(): Boolean = dialog == null && state().let { it.editable && !it.compositionEditing }

    fun save(draft: String = "", returnToRecipes: Boolean = false) {
        if (!canOpen()) return
        val current = state()
        source = current.photo!!.cacheKey
        baseline = current.parameters
        mode = "save"
        returnToList = returnToRecipes
        val input = EditText(activity).apply {
            recipeField()
            tag = "saved-preset-name"
            hint = text(R.string.saved_preset_name)
            contentDescription = hint
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSingleLine(true)
            setText(draft)
            setSelection(length())
        }
        nameField = input
        val scope = TextView(activity).apply {
            text = text(R.string.saved_preset_scope)
            textSize = 13f
            setTextColor(FilmroomPalette.muted)
            visibility = View.GONE
        }
        val hint = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(activity).apply {
                text = text(R.string.recipe_save_brief)
                textSize = 13f
                setTextColor(FilmroomPalette.muted)
            }, LinearLayout.LayoutParams(0, -2, 1f))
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
            addView(input, LinearLayout.LayoutParams(-1, -2))
            addView(hint, LinearLayout.LayoutParams(-1, -2))
            addView(scope, LinearLayout.LayoutParams(-1, -2))
        }
        val target = AlertDialog.Builder(activity)
            .setNegativeButton(text(R.string.saved_preset_cancel), null)
            .setPositiveButton(text(R.string.saved_preset_save), null).create()
        track(target)
        target.presentSheet(text(R.string.saved_preset_save), body)
        target.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (working || !active(target)) return@setOnClickListener
            val name = try { SavedPresetStore.cleanName(input.text.toString()) }
            catch (error: SavedPresetStore.Failure) { RecipeLog(RecipeAction.SAVE).failed(error); input.error = problem(error); return@setOnClickListener }
            if (!unchanged()) { RecipeLog(RecipeAction.SAVE).end(Outcome.FAILED, RecipeReason.STALE); input.error = text(R.string.saved_preset_stale); return@setOnClickListener }
            val parameters = checkNotNull(baseline)
            working = true
            target.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
            target.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
            target.setCancelable(false); target.setCanceledOnTouchOutside(false)
            activity.lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) { store.save(name, parameters) }
                    if (active(target)) {
                        target.window?.decorView?.takeIf(View::hasWindowFocus)?.haptic(Haptic.CONFIRM)
                        Toast.makeText(activity, text(R.string.saved_preset_saved), Toast.LENGTH_SHORT).show()
                        target.dismiss()
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { if (active(target)) input.error = problem(error) }
                finally { if (dialog === target) {
                    working = false
                    target.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                    target.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true
                    target.setCancelable(true); target.setCanceledOnTouchOutside(true)
                } }
            }
        }
    }

    fun open(selectedId: String? = null, sharedId: String? = null) = measured("dialog create") {
        if (!canOpen()) return@measured
        val current = state()
        source = current.photo!!.cacheKey
        baseline = current.parameters
        mode = "import"
        returnToList = false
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
        val list = ListView(activity).apply {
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
                val cap = dp(296)
                val available = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) cap
                    else minOf(MeasureSpec.getSize(heightMeasureSpec), cap)
                // Keep a stable reading viewport for long lists, but don't leave a large void below one row.
                val mode = if (list.count in 1..3) MeasureSpec.AT_MOST else MeasureSpec.EXACTLY
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(available, mode))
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
        val target = AlertDialog.Builder(activity)
            .setNeutralButton(text(R.string.saved_preset_save_current), null)
            .setPositiveButton(text(R.string.saved_preset_apply), null).create()
        track(target)
        target.presentSheet(text(R.string.saved_preset_import), body, headerAction = actions)
        close.setOnClickListener { it.haptic(); target.cancel() }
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
        var summaries = emptyMap<String, RecipeSummary?>()
        fun lead(item: SavedPresetStore.Preset) = RecipeLead(activity).apply { bind(item.name, summaries[item.id]) }
        fun updateBackdrop() {
            target.window?.decorView?.alpha = if (shareDialog != null || confirmation != null || actionMenu != null) 0f else 1f
        }
        var items = emptyList<SavedPresetStore.Preset>()
        var restoreShare = sharedId
        fun selected() = items.firstOrNull { it.id == selection }
        fun buttons() {
            // Scanning and saving do not need the list read to finish.
            qrMenu.isEnabled = !working
            target.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = !working && selected() != null
            target.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = !working
        }
        fun share(item: SavedPresetStore.Preset) {
            if (working || !active(target) || confirmation != null || shareDialog != null) return
            actionMenu?.dismiss()
            shareDialog = PresetQrShareDialog(activity, showReadable) {
                shareDialog = null; updateBackdrop()
            }.also { it.show(item) }
            updateBackdrop()
        }
        var retryingRead = false
        lateinit var reload: () -> Unit
        fun delete(item: SavedPresetStore.Preset) {
            if (working || !active(target) || confirmation != null || shareDialog != null) return
            val details = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(lead(item), LinearLayout.LayoutParams(-1, -2))
                addView(TextView(activity).apply {
                    text = text(R.string.saved_preset_delete_question, item.name)
                    setTextColor(FilmroomPalette.ink); textSize = 15f
                    setPadding(0, 0, 0, dp(14))
                })
            }
            val confirm = AlertDialog.Builder(activity)
                .setNegativeButton(text(R.string.saved_preset_cancel), null)
                .setPositiveButton(text(R.string.saved_preset_delete), null).create()
            confirmation = confirm
            confirm.setOnDismissListener { if (confirmation === confirm) confirmation = null; updateBackdrop() }
            confirm.presentSheet(item.name, details)
            confirm.window?.setDimAmount(0f)
            updateBackdrop()
            confirm.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!active(target) || confirmation !== confirm || !confirm.isShowing || working) return@setOnClickListener
                working = true; buttons(); confirm.dismiss()
                close.isEnabled = false
                target.setCancelable(false); target.setCanceledOnTouchOutside(false)
                activity.lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) { store.delete(item.id) }
                        if (active(target)) { if (selection == item.id) selection = null; reload() }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) { if (active(target)) {
                        working = false; status.visibility = View.VISIBLE; status.text = problem(error); buttons()
                        close.isEnabled = true
                        target.setCancelable(true); target.setCanceledOnTouchOutside(true)
                    } }
                }
            }
        }
        fun showActions(item: SavedPresetStore.Preset): Boolean {
            if (working || !active(target) || confirmation != null || shareDialog != null || actionMenu != null) return false
            val popup = AlertDialog.Builder(activity)
                .setNegativeButton(text(R.string.saved_preset_cancel), null).create()
            fun action(id: Int, title: Int, icon: Int, perform: () -> Unit) = Button(activity).apply {
                this.id = id
                text = text(title); textSize = 15f; isAllCaps = false
                setTextColor(FilmroomPalette.ink); background = null
                minHeight = dp(62)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), 0, dp(10))
                compoundDrawablePadding = dp(12)
                setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, R.drawable.ic_recipe_next, 0)
                compoundDrawableTintList = ColorStateList.valueOf(FilmroomPalette.muted)
                setOnClickListener {
                    if (actionMenu !== popup || !popup.isShowing || working || !active(target)) return@setOnClickListener
                    it.haptic()
                    actionMenu = null
                    popup.dismiss()
                    perform()
                }
            }
            val options = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(lead(item), LinearLayout.LayoutParams(-1, -2))
                addView(action(R.id.recipe_action_share, R.string.preset_qr_share, R.drawable.ic_recipe_scan) { share(item) }, LinearLayout.LayoutParams(-1, -2))
                addView(View(activity).apply { setBackgroundColor(0x10ffffff) }, LinearLayout.LayoutParams(-1, 1))
                addView(action(R.id.recipe_action_delete, R.string.recipe_delete, R.drawable.ic_recipe_trash) { delete(item) }, LinearLayout.LayoutParams(-1, -2))
                setPadding(0, 0, 0, dp(12))
            }
            popup.setOnDismissListener { if (actionMenu === popup) actionMenu = null; updateBackdrop() }
            actionMenu = popup
            popup.presentSheet(item.name, options)
            popup.window?.setDimAmount(0f)
            updateBackdrop()
            return true
        }
        qrMenu.setOnClickListener {
            if (working || !active(target) || shareDialog != null || confirmation != null) return@setOnClickListener
            it.haptic()
            target.dismiss()
            scanRecipe()
        }
        reload = {
            listJob?.cancel()
            listJob = activity.lifecycleScope.launch {
                try {
                    val loaded = withContext(Dispatchers.IO) { measured("store read and names") {
                        val presets = store.list()
                        presets to presets.associate { item ->
                            // Unknown future snapshots remain listable and deletable.
                            item.id to try { RecipeSummary.read(activity, item.parameters()) }
                            catch (_: SavedPresetStore.Failure) { null }
                        }
                    } }
                    if (!active(target)) return@launch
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
                                            R.id.recipe_action_delete -> { delete(item); true }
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
                    restoreShare?.let { id -> restoreShare = null; items.firstOrNull { it.id == id }?.let(::share) }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { if (active(target)) {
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
                finally { if (dialog === target) {
                    working = false; buttons()
                    close.isEnabled = true
                    target.setCancelable(true); target.setCanceledOnTouchOutside(true)
                } }
            }
        }
        list.setOnItemClickListener { _, _, position, _ ->
            if (!working) {
                val id = items.getOrNull(position)?.id
                if (id != null && id != selection) list.haptic()
                selection = id
                buttons()
            }
        }
        list.setOnItemLongClickListener { _, _, position, _ -> items.getOrNull(position)?.let(::showActions) ?: false }
        list.setOnKeyListener { _, code, event ->
            if (event.action == KeyEvent.ACTION_UP && (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_F10 && event.isShiftPressed)) {
                val index = list.selectedItemPosition.takeIf { it >= 0 } ?: list.checkedItemPosition
                val anchor = list.getChildAt(index - list.firstVisiblePosition)
                items.getOrNull(index)?.let { if (anchor != null) showActions(it) else false } ?: false
            } else false
        }
        target.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            if (working || !active(target)) return@setOnClickListener
            if (!unchanged()) {
                if (items.isEmpty()) showMessage(text(R.string.saved_preset_stale))
                else { status.visibility = View.VISIBLE; status.text = text(R.string.saved_preset_stale) }
                return@setOnClickListener
            }
            nextDialog = { save(returnToRecipes = true) }
            target.dismiss()
        }
        target.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (working || !active(target)) return@setOnClickListener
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
        // Defer cold I/O until the next UI frame rather than running it in the opening call.
        // Do not depend on onDraw: an obscured/paused window may never draw.
        list.postOnAnimation { if (active(target)) reload() }

    }

    private fun unchanged() = state().let { it.editable && !it.compositionEditing && it.photo?.cacheKey == source && it.parameters == baseline }
    private fun validateStocks(parameters: EditorState) {
        val rows = org.json.JSONObject(activity.assets.open("engine-data/profile_catalog.json").bufferedReader().use { it.readText() }).getJSONArray("profiles")
        if (!dev.filmroom.model.StockSelectionValidation.isSupported(parameters, rows))
            throw SavedPresetStore.Failure(SavedPresetStore.Problem.INCOMPATIBLE)
    }
    private fun track(target: AlertDialog) {
        dialog = target
        working = false
        target.setOnDismissListener {
            if (dialog === target) {
                val next = nextDialog
                nextDialog = null
                val backToList = returnToList && unchanged() && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && !activity.isFinishing && !activity.isDestroyed
                returnToList = false
                listJob?.cancel(); listJob = null
                actionMenu?.dismiss(); actionMenu = null
                shareDialog?.close(); shareDialog = null
                confirmation?.dismiss(); confirmation = null; dialog = null; mode = null; nameField = null; working = false
                if (!activity.isFinishing && !activity.isDestroyed && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    if (next != null) next() else if (backToList) open()
                }
            }
        }
    }
    fun capture(): Bundle? {
        if (dialog?.isShowing != true || working) return null
        return Bundle().apply {
            putString("mode", mode); putString("source", source); putString("baseline", baseline?.let { SavedPresetStore.snapshot(it) })
            putString("name", nameField?.text?.toString()); putString("selection", selection)
            putBoolean("returnToList", returnToList); putString("shareId", shareDialog?.presetId)
        }
    }
    fun restore(saved: Bundle) {
        val expected = runCatching { EditorState.fromJson(saved.getString("baseline") ?: return) }.getOrNull() ?: return
        if (state().photo?.cacheKey != saved.getString("source") || state().parameters != expected) return
        when (saved.getString("mode")) { "save" -> save(saved.getString("name").orEmpty(), saved.getBoolean("returnToList")); "import" -> open(saved.getString("selection"), saved.getString("shareId")) }
    }
    fun close() { nextDialog = null; returnToList = false; listJob?.cancel(); actionMenu?.dismiss(); shareDialog?.close(); shareDialog = null; confirmation?.dismiss(); confirmation = null; dialog?.dismiss(); dialog = null }
    private fun problem(error: Exception) = text(when ((error as? SavedPresetStore.Failure)?.problem) {
        SavedPresetStore.Problem.INVALID_NAME -> R.string.saved_preset_invalid_name
        SavedPresetStore.Problem.DUPLICATE_NAME -> R.string.saved_preset_duplicate_name
        SavedPresetStore.Problem.FULL -> R.string.saved_preset_full
        SavedPresetStore.Problem.INCOMPATIBLE -> R.string.saved_preset_incompatible
        SavedPresetStore.Problem.UNREADABLE -> R.string.saved_preset_unreadable
        else -> R.string.saved_preset_write_failed
    })
}
