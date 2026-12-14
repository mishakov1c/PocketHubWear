package dev.mishakov.pockethub.wear

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Activity-local only. No exported receiver or intent extra: the future trusted phone
 * bridge must supply a complete snapshot on the main thread, never an individual code.
 */
internal class WalletScreens(private val activity: Activity) {
    private val inbox = FavoritesInbox()
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var selected: Any? = null
    private var code: CodeView? = null
    private var suspended = false
    private var scroll = 0

    var active = false
        private set
    var pending: Future<*>? = null
        private set

    fun acceptSnapshot(bytes: ByteArray): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (!inbox.accept(bytes)) return false
        scroll = 0
        if (active && !suspended) list()
        return true
    }

    fun open() {
        if (suspended || active) return
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        active = true
        list()
    }

    /** Return false when the activity should replace this screen with home. */
    fun back(): Boolean {
        if (selected == null) return false
        list()
        return true
    }

    fun homeShown() {
        if (!active) return
        forgetCode()
        active = false
        scroll = 0
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    fun onPause() {
        suspended = true
        if (active) {
            forgetCode()
            activity.setContentView(R.layout.wallet_empty)
        }
    }

    fun onResume() {
        suspended = false
        if (active) list()
    }

    fun destroy() {
        forgetCode()
        worker.shutdownNow()
    }

    private fun forgetCode() {
        selected = null
        pending?.cancel(false)
        pending = null
        code?.erase()
        code = null
    }

    private fun list() {
        forgetCode()
        if (!active || suspended) return
        val rows = inbox.rows()
        if (rows.isEmpty()) {
            activity.setContentView(R.layout.wallet_empty)
            return
        }
        activity.setContentView(R.layout.wallet_list)
        val viewport = activity.requireViewById<ScrollView>(R.id.wallet_scroll)
        val entries = activity.requireViewById<LinearLayout>(R.id.wallet_rows)
        rows.forEach { row ->
            val button = activity.layoutInflater.inflate(R.layout.wallet_row, entries, false) as Button
            button.text = row.title
            button.setOnClickListener {
                if (active && !suspended && selected == null && it.isAttachedToWindow) {
                    scroll = viewport.scrollY
                    select(row)
                }
            }
            entries.addView(button)
        }
        if (scroll != 0) viewport.post { viewport.scrollTo(0, scroll) }
    }

    private fun select(row: FavoriteRow) {
        inbox.showOnTap(row) { format, payload ->
            val request = Any()
            selected = request
            activity.setContentView(R.layout.wallet_empty)
            activity.requireViewById<TextView>(R.id.wallet_status).setText(R.string.wallet_preparing)
            pending = worker.submit {
                val symbol = try {
                    WalletSymbol.encode(format, payload)
                } catch (_: Exception) {
                    // A writer exception can contain card data. Never forward it.
                    null
                }
                main.post {
                    if (selected !== request || !active || suspended) {
                        symbol?.clear()
                    } else {
                        pending = null
                        if (symbol == null) {
                            unavailable()
                        } else {
                            val view = CodeView(activity)
                            view.bind(symbol) { failed ->
                                if (code === failed) unavailable()
                            }
                            code = view
                            view.setOnClickListener { if (code === view) list() }
                            activity.setContentView(view)
                        }
                    }
                }
            }
        }
    }

    private fun unavailable() {
        code?.erase()
        code = null
        activity.setContentView(R.layout.wallet_empty)
        activity.requireViewById<TextView>(R.id.wallet_status).apply {
            setText(R.string.wallet_unavailable)
            setOnClickListener { list() }
        }
    }
}

/** No text, photos, clipping, smoothing or scaling by a canvas transform. */
internal class CodeView(context: Context) : View(context) {
    private var symbol: WalletSymbol? = null
    private var unavailable: ((CodeView) -> Unit)? = null
    private val ink = Paint().apply { color = Color.BLACK; isAntiAlias = false }
    private var area: SymbolArea? = null

    init {
        setBackgroundColor(Color.WHITE)
        isFocusable = true
        isSaveEnabled = false
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        importantForContentCapture = IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        contentDescription = context.getString(R.string.wallet_dismiss)
    }

    fun bind(value: WalletSymbol, onFailure: (CodeView) -> Unit) {
        check(!isAttachedToWindow && symbol == null)
        symbol = value
        unavailable = onFailure
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        area = symbol?.fit(w, h)
        if (w > 0 && h > 0 && area == null) {
            post { if (area == null && symbol != null) unavailable?.invoke(this) }
        }
    }

    override fun onDraw(canvas: Canvas) {
        val box = area ?: return
        symbol?.draw(box) { left, top, right, bottom ->
            canvas.drawRect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat(), ink)
        }
    }

    fun erase() {
        symbol?.clear()
        symbol = null
        unavailable = null
        area = null
        invalidate()
    }
}
