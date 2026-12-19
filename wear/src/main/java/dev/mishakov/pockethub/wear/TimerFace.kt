package dev.mishakov.pockethub.wear

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import kotlin.math.roundToInt

/** One geometry for both timers. Text and controls share the inner circle, not its bounding square. */
internal class TimerFace(context: Context, attrs: AttributeSet) : ViewGroup(context, attrs) {
    private val track = context.getColor(R.color.outline)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val arc = RectF()
    private var accent = track
    private var sweep = 0f
    private var radius = 0f

    init {
        setWillNotDraw(false)
    }

    private var dimmed = false

    fun dim(details: Dim?, minute: Long) {
        if (details == null && !dimmed) return
        dimmed = details != null
        requireViewById<View>(R.id.actions).visibility = if (dimmed) INVISIBLE else VISIBLE
        // Move only during the minute updates; keep the display black and avoid static arcs.
        val shift = if (details?.burnIn == true) 2f * resources.displayMetrics.density else 0f
        val x = if (shift == 0f || minute % 2L == 0L) shift else -shift
        val y = if (shift == 0f || minute % 4L < 2L) shift else -shift
        for (id in intArrayOf(R.id.title, R.id.phase, R.id.clock, R.id.round)) {
            val text = requireViewById<TextView>(id)
            text.translationX = x
            text.translationY = y
            text.paint.isAntiAlias = details?.lowBit != true
            text.setTextColor(when {
                details?.lowBit == true -> Color.WHITE
                dimmed || id == R.id.round -> context.getColor(R.color.neutral)
                else -> Color.WHITE
            })
            text.invalidate()
        }
        invalidate()
    }

    fun display(sample: Reading, color: Int) {
        val duration = sample.phaseAgeMs + sample.remainingMs
        val angle = if (sample.finished || duration == 0L) 0f
            else 360f * sample.remainingMs / duration
        if (accent == color && sweep == angle) return
        accent = color
        sweep = angle
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        val diameter = minOf(w, h).toFloat()
        paint.strokeWidth = diameter * 0.043f
        val outer = diameter * 0.435f
        radius = outer - paint.strokeWidth
        val centerline = outer - paint.strokeWidth / 2f
        arc.set(w / 2f - centerline, h / 2f - centerline, w / 2f + centerline, h / 2f + centerline)

        fun fit(id: Int, width: Float, height: Float) {
            requireViewById<View>(id).measure(
                MeasureSpec.makeMeasureSpec(width.roundToInt(), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height.roundToInt(), MeasureSpec.EXACTLY)
            )
        }
        fit(R.id.title, radius, 0.21f * radius)
        fit(R.id.phase, 1.48f * radius, 0.21f * radius)
        fit(R.id.clock, 0.80f * diameter, 0.485f * radius)
        fit(R.id.round, 1.80f * radius, 0.215f * radius)
        measureChild(requireViewById<View>(R.id.actions), widthMeasureSpec, heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        fun place(id: Int, y: Int): Int {
            val child = requireViewById<View>(id)
            val x = (width - child.measuredWidth) / 2
            child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight)
            return child.bottom
        }
        val center = height / 2f
        var line = (center - 0.817f * radius).roundToInt()
        line = place(R.id.title, line)
        line = place(R.id.phase, line)
        line = place(R.id.clock, line)
        place(R.id.round, line)
        val actions = requireViewById<View>(R.id.actions)
        place(R.id.actions, (center + 0.59f * radius - actions.measuredHeight / 2f).roundToInt())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (dimmed) return
        paint.color = track
        canvas.drawOval(arc, paint)
        if (sweep > 0f) {
            paint.color = accent
            canvas.drawArc(arc, -90f, sweep, false, paint)
        }
    }
}
