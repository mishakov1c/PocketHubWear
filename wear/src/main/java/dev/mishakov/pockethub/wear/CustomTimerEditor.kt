package dev.mishakov.pockethub.wear

import android.app.Activity
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Local draft editor, never a second timer or a source of alarm callbacks. */
internal class CustomTimerEditor(
    private val activity: Activity,
    private val returnToPresets: (TimerKind) -> Unit,
    private val startTimer: (TimerPlan) -> Unit
) {
    private var draft: TimerPlan? = null
    private var editing: CustomTimerField? = null
    private var input: EditText? = null
    private var page: ScrollView? = null
    private var listOffset = 0

    val active get() = draft != null

    fun open(kind: TimerKind) {
        close()
        draft = CustomPresets.read(activity, kind)
        showFields()
    }

    fun close() {
        if (input != null) hideKeyboard()
        draft = null
        editing = null
        input = null
        page = null
        listOffset = 0
    }

    fun back(): Boolean {
        val plan = draft ?: return false
        if (editing != null) {
            hideKeyboard()
            showFields()
        } else {
            close()
            returnToPresets(plan.kind)
        }
        return true
    }

    fun saveState(out: Bundle) {
        val plan = draft ?: return
        out.putString(DRAFT, CustomPresets.encode(plan))
        out.putString(FIELD, editing?.name)
        out.putString(VALUE, input?.text?.toString())
        out.putInt(OFFSET, if (editing == null) page?.scrollY ?: 0 else listOffset)
    }

    fun restoreState(state: Bundle, kind: TimerKind) {
        val plan = CustomPresets.decode(kind, state.getString(DRAFT)) ?: return
        draft = plan
        listOffset = state.getInt(OFFSET).coerceAtLeast(0)
        val field = CustomTimerField.fields(kind).firstOrNull { it.name == state.getString(FIELD) }
        if (field == null) showFields() else showValue(field, state.getString(VALUE))
    }

    private fun showFields() {
        val plan = checkNotNull(draft)
        input = null
        editing = null
        val panel = installPage(widthDp = 120)
        heading(panel, activity.getString(R.string.custom_heading, activity.getString(plan.kind.label())))
        panel.addView(button(R.id.custom_start, activity.getString(R.string.custom_start), emphasized = true) {
            if (draft !== plan) return@button
            CustomPresets.save(activity, plan)
            close()
            startTimer(plan)
        })
        for (field in CustomTimerField.fields(plan.kind)) {
            val label = activity.getString(field.label)
            val n = field.value(plan)
            val value = if (n == 0) activity.getString(R.string.custom_off) else activity.getString(field.unit, n)
            val row = button(field.id, activity.getString(R.string.custom_row, label, value)) {
                if (draft !== plan || editing != null) return@button
                listOffset = page?.scrollY ?: 0
                showValue(field)
            }
            row.contentDescription = activity.getString(R.string.custom_field_value, label, value)
            panel.addView(row)
        }
        panel.addView(button(R.id.custom_save, activity.getString(R.string.custom_save)) {
            if (draft !== plan) return@button
            CustomPresets.save(activity, plan)
            close()
            returnToPresets(plan.kind)
        })
        page?.let { scroll -> scroll.post { scroll.scrollTo(0, listOffset) } }
    }

    private fun showValue(field: CustomTimerField, restored: String? = null) {
        val plan = checkNotNull(draft)
        editing = field
        val panel = installPage(widthDp = 134)
        val label = activity.getString(field.label)
        heading(panel, label).labelFor = R.id.custom_value
        val bounds = activity.getString(if (field.optional) R.string.custom_optional_range else R.string.custom_range,
            activity.getString(field.unit, field.range.first), activity.getString(field.unit, field.range.last))
        val range = TextView(activity).apply {
            id = R.id.custom_range
            text = bounds
            textSize = 13f
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setTextColor(activity.getColor(R.color.neutral))
            setPadding(0, 0, 0, dp(4))
        }
        panel.addView(range, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT))

        val steps = LinearLayout(activity).apply {
            gravity = Gravity.CENTER
            orientation = LinearLayout.HORIZONTAL
        }
        val value = EditText(activity).apply {
            id = R.id.custom_value
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(48))
            gravity = Gravity.CENTER
            textSize = 16f
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setSingleLine(true)
            setSelectAllOnFocus(true)
            setPadding(0, 0, 0, 0)
            setTextColor(activity.getColor(android.R.color.white))
            filters = arrayOf(InputFilter.LengthFilter(4))
            setText(restored ?: field.value(plan).toString())
        }
        input = value
        fun number() = value.text.toString().toIntOrNull()?.takeIf(field::valid)
        fun applyValue() {
            if (draft !== plan || input !== value) return
            val selected = number()
            if (selected == null) {
                range.text = activity.getString(R.string.custom_invalid, bounds)
                return
            }
            draft = field.set(plan, selected)
            hideKeyboard()
            showFields()
        }
        fun change(delta: Int) {
            if (draft !== plan || input !== value) return
            value.setText(field.step(number() ?: field.value(plan), delta).toString())
            range.text = bounds
        }
        fun adjust(id: Int, glyph: String, description: Int, delta: Int) =
            button(id, glyph, widthDp = 48) { change(delta) }.apply {
                contentDescription = activity.getString(description, label)
            }
        steps.addView(adjust(R.id.custom_minus, "−", R.string.custom_decrease, -1))
        steps.addView(value)
        steps.addView(adjust(R.id.custom_plus, "+", R.string.custom_increase, 1))
        panel.addView(steps)
        panel.addView(button(R.id.custom_confirm, activity.getString(R.string.custom_confirm), emphasized = true) {
            applyValue()
        })
        value.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) false else { applyValue(); true }
        }
    }

    private fun hideKeyboard() {
        activity.window.insetsController?.hide(WindowInsets.Type.ime())
    }

    private fun dp(n: Int) = (n * activity.resources.displayMetrics.density).roundToInt()

    private fun installPage(widthDp: Int): LinearLayout {
        val configuration = activity.resources.configuration
        val diameter = minOf(configuration.screenWidthDp, configuration.screenHeightDp).coerceAtLeast(widthDp + 8)
        // Keep a tap target's entire width in the usable chord of a round screen.
        val inset = if (!configuration.isScreenRound) 6 else
            ceil((diameter - sqrt((diameter * diameter - widthDp * widthDp).toDouble())) / 2.0).toInt() + 2
        val panel = LinearLayout(activity).apply {
            gravity = Gravity.CENTER
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(2))
        }
        val scroll = ScrollView(activity).apply {
            id = R.id.custom_scroll
            setBackgroundResource(R.drawable.wear_ring)
            setPadding(0, dp(inset), 0, dp(inset))
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            isFocusableInTouchMode = true
            addView(panel, FrameLayout.LayoutParams(dp(widthDp), FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        }
        activity.setContentView(scroll)
        scroll.requestFocus()
        page = scroll
        return panel
    }

    private fun heading(panel: LinearLayout, title: String): TextView = TextView(activity).apply {
        id = R.id.custom_heading
        isAccessibilityHeading = true
        text = title
        textSize = 14f
        gravity = Gravity.CENTER
        setTextColor(activity.getColor(R.color.accent))
        setPadding(0, 0, 0, dp(4))
        panel.addView(this, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun button(id: Int, caption: String, widthDp: Int? = null, emphasized: Boolean = false,
                       click: () -> Unit): Button = Button(activity).apply {
        this.id = id
        val width = widthDp?.let(::dp) ?: LinearLayout.LayoutParams.MATCH_PARENT
        layoutParams = LinearLayout.LayoutParams(width, dp(48)).apply { topMargin = dp(2) }
        setBackgroundResource(R.drawable.action)
        setTextColor(activity.getColor(if (emphasized) android.R.color.black else android.R.color.white))
        if (emphasized) backgroundTintList = ColorStateList.valueOf(activity.getColor(R.color.accent))
        minWidth = 0
        minHeight = 0
        isAllCaps = false
        maxLines = 2
        gravity = Gravity.CENTER
        setAutoSizeTextTypeUniformWithConfiguration(11, 16, 1, TypedValue.COMPLEX_UNIT_SP)
        setPadding(dp(2), 0, dp(2), 0)
        text = caption
        setOnClickListener { click() }
    }

    private companion object {
        const val DRAFT = "custom_timer_draft"
        const val FIELD = "custom_timer_field"
        const val VALUE = "custom_timer_value"
        const val OFFSET = "custom_timer_offset"
    }
}
