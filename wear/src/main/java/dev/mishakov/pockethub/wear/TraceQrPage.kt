// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.pockethub.wear

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlin.math.roundToInt

private const val QR_CHUNK = 80
private val traceField = Regex("(?:^| )([A-Za-z]+)=([0-9]{1,9})(?= |$)")

/** The first compact page is useful by itself. Remaining pages carry recent round-level cue marks. */
internal fun timerTraceQrPages(body: String): List<String> {
    val lines = body.lineSequence().filter { it.isNotBlank() }.take(560).toList()
    val ticks = lines.filter { " TICK kind=TABATA " in it }
    fun values(line: String) = traceField.findAll(line).associate { it.groupValues[1] to it.groupValues[2].toInt() }
    val times = ticks.map(::values)
    val worst = times.maxByOrNull { it["late"] ?: 0 }.orEmpty()
    val lateness = worst["late"] ?: 0
    val cpuLate = times.maxOfOrNull { it["cpuLate"] ?: 0 } ?: 0
    val starts = lines.count { " AUDIO " in it && " start " in it }
    val heads = lines.count { " END " in it && (" marker " in it || it.endsWith(" consumed")) }
    val failed = lines.count { " failed=" in it || "short-or-unreported" in it }
    val stale = lines.count { " SKIP " in it && "stale" in it }
    val overview = "T${ticks.size} A$starts H$heads F$failed S$stale\nL$lateness D$cpuLate R${worst["r"] ?: 0} @${(worst["t"] ?: 0) / 100}"
    val details = ticks.takeLast(40).joinToString(" ") { line ->
        fun field(name: String) = line.substringAfter("$name=", "-").substringBefore(' ')
        "${field("phase").take(1)}${field("r")}:${field("left")}/${field("cue").take(2)}+${field("late")}"
    }
    return listOf(overview) + details.chunked(QR_CHUNK)
}

/** Pure sizing policy shared by real rendering and tests. Safe circular inset, not native dialog padding. */
internal data class TraceQrGeometry(val side: Int, val centerX: Int, val centerY: Int, val diameter: Int) {
    companion object {
        fun from(width: Int, height: Int): TraceQrGeometry {
            val diameter = minOf(width, height)
            return TraceQrGeometry((diameter * .575).toInt(), width / 2,
                (height - diameter) / 2 + (diameter * .455).roundToInt(), diameter)
        }
    }
}

internal fun traceQrBitmap(payload: String, maxSide: Int): Bitmap? {
    if (maxSide <= 0) return null
    val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 1, 1,
        mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 4))
    val module = maxSide / matrix.width
    if (module < 1) return null
    val side = matrix.width * module
    val pixels = IntArray(side * side) { i ->
        if (matrix[(i % side) / module, (i / side) / module]) Color.BLACK else Color.WHITE
    }
    return Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
}

internal fun showTimerTraceQr(activity: Activity, body: String) =
    showAudioQrPages(activity, timerTraceQrPages(body), 2)

internal fun showWorkoutTraceQrSummary(activity: Activity, id: String, body: String) =
    showAudioQrPages(activity, listOf(workoutTraceQrSummary(id, body)), 3)

internal fun showWorkoutTraceQrDetails(activity: Activity, id: String, body: String) =
    showAudioQrPages(activity, listOf(workoutTraceQrSummary(id, body)) + workoutTraceQrDetails(body), 3)

private fun showAudioQrPages(activity: Activity, pages: List<String>, schema: Int) {
    Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen).apply {
        setContentView(TraceQrPage(activity, pages, schema) { dismiss() })
        show()
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }
}

private class TraceQrPage(
    context: Context,
    private val pages: List<String>,
    private val schema: Int,
    close: () -> Unit
) : ViewGroup(context) {
    private var page = 0
    private var lastSize = -1
    private val image = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = context.getString(R.string.audio_trace_qr)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }
    private val title = label("").apply {
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 13f)
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val prev = control("‹", context.getString(R.string.audio_trace_prev)) { select(page - 1) }
    private val exit = control("×", context.getString(android.R.string.cancel), close)
    private val next = control("›", context.getString(R.string.audio_trace_next)) { select(page + 1) }

    init {
        setBackgroundColor(Color.BLACK)
        listOf(image, title, prev, exit, next).forEach(::addView)
        select(0)
    }

    private fun label(value: String) = TextView(context).apply {
        text = value
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setSingleLine(true)
        includeFontPadding = false
    }

    private fun control(value: String, spokenLabel: String, action: () -> Unit) = label(value).apply {
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 28f)
        contentDescription = spokenLabel
        isFocusable = true
        setOnClickListener { action() }
    }

    private fun select(index: Int) {
        if (index !in pages.indices) return
        page = index
        title.text = "${page + 1}/${pages.size}"
        prev.visibility = if (page > 0) View.VISIBLE else View.INVISIBLE
        next.visibility = if (page + 1 < pages.size) View.VISIBLE else View.INVISIBLE
        lastSize = -1
        requestLayout()
    }

    private fun exact(size: Int) = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec)
        val height = MeasureSpec.getSize(heightSpec)
        setMeasuredDimension(width, height)
        val geometry = TraceQrGeometry.from(width, height)
        val d = geometry.diameter
        if (lastSize != geometry.side) {
            val packet = "PHW-AUDIO $schema ${page + 1}/${pages.size}\n${pages[page]}"
            image.setImageBitmap(traceQrBitmap(packet, geometry.side))
            lastSize = geometry.side
        }
        image.measure(exact(geometry.side), exact(geometry.side))
        title.measure(exact(d / 2), exact(d / 8))
        val controlSize = minOf(d / 4, (48 * resources.displayMetrics.density).roundToInt())
        listOf(prev, exit, next).forEach { it.measure(exact(controlSize), exact(controlSize)) }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val geometry = TraceQrGeometry.from(width, height)
        val d = geometry.diameter
        val yOffset = (height - d) / 2
        fun position(child: View, x: Int, y: Int) {
            val x0 = x - child.measuredWidth / 2
            val y0 = y - child.measuredHeight / 2
            child.layout(x0, y0, x0 + child.measuredWidth, y0 + child.measuredHeight)
        }
        position(image, geometry.centerX, geometry.centerY)
        position(title, geometry.centerX, yOffset + (d * .086).roundToInt())
        val controlY = yOffset + (d * .84).roundToInt()
        position(prev, geometry.centerX - d / 4, controlY)
        position(exit, geometry.centerX, controlY)
        position(next, geometry.centerX + d / 4, controlY)
    }
}
