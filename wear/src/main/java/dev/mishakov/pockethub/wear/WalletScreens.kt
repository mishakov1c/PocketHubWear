package dev.mishakov.pockethub.wear

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.TouchDelegate
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Never put cards in activity state or intents. The authenticated replica is app-private. */
internal class WalletScreens(
    private val activity: Activity,
    link: PhoneLink = PlayPhoneLink(activity),
    storage: () -> WalletReplica = { WalletReplicaFile.appPrivate(activity) },
    storageExecutor: ((() -> Unit) -> Unit)? = null,
) {
    private val storageWorker = Executors.newSingleThreadExecutor()
    private val receiver = WalletReceiver(
        link,
        visible = { active && !suspended && activity.hasWindowFocus() &&
            !activity.isFinishing && !activity.isDestroyed },
        changed = ::receivePage,
        received = { count ->
            val message = if (count == 0) activity.getString(R.string.received_empty)
                else activity.getString(R.string.received_count, count)
            Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
        },
        storageProvider = storage,
        execute = storageExecutor ?: { storageWorker.execute(it) },
    )
    private val inbox get() = receiver.inbox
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

    // Kept for in-process validation and rendering tests only. External requests use WalletReceiver.
    internal fun acceptSnapshot(bytes: ByteArray): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (!receiver.acceptTestSnapshot(bytes)) return false
        scroll = 0
        if (active && !suspended) list()
        return true
    }

    fun open() {
        if (suspended || active) return
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        active = true
        list()
        receiver.restore()
    }

    /** Return false when the activity should replace this screen with home. */
    fun back(): Boolean {
        if (receiver.stage != WalletReceiver.Stage.IDLE) {
            receiver.close()
            list()
            return true
        }
        if (selected == null) return false
        list()
        return true
    }

    fun homeShown() {
        if (!active) return
        receiver.close()
        receiver.cancelRestore()
        forgetCode()
        active = false
        scroll = 0
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    fun onPause() {
        suspended = true
        receiver.close()
        receiver.cancelRestore()
        if (active) {
            forgetCode()
            activity.setContentView(R.layout.wallet_empty)
        }
    }

    fun onResume() {
        suspended = false
        if (active) {
            list()
            receiver.restoreIfUnloaded()
        }
    }

    fun destroy() {
        active = false
        receiver.close()
        receiver.cancelRestore()
        forgetCode()
        worker.shutdownNow()
        storageWorker.shutdown()
    }

    /** The receiver is enabled only on an explicit Wallet action, never on app launch. */
    fun receive() {
        if (!active || suspended || selected != null) return
        scroll = activity.findViewById<ScrollView>(R.id.wallet_scroll)?.scrollY ?: scroll
        receiver.discover()
    }

    fun focusLost() {
        if (receiver.stage == WalletReceiver.Stage.IDLE) return
        receiver.close()
        if (active && !suspended) list()
    }

    private fun receivePage() {
        if (!active || suspended) return
        val stage = receiver.stage
        if (stage == WalletReceiver.Stage.IDLE) {
            scroll = 0
            list()
            return
        }
        activity.setContentView(R.layout.wallet_receive)
        val name = receiver.phoneLabel.ifBlank { activity.getString(R.string.phone) }
        val message = when (stage) {
            WalletReceiver.Stage.LOOKING -> activity.getString(R.string.receive_looking)
            WalletReceiver.Stage.CONFIRM -> activity.getString(R.string.receive_consent, name)
            WalletReceiver.Stage.CONNECTING -> activity.getString(R.string.receive_opening)
            WalletReceiver.Stage.READY -> activity.getString(R.string.receive_waiting)
            WalletReceiver.Stage.UNAVAILABLE -> activity.getString(R.string.receive_unavailable)
            WalletReceiver.Stage.EXPIRED -> activity.getString(R.string.receive_expired)
            WalletReceiver.Stage.IDLE -> return
        }
        activity.requireViewById<TextView>(R.id.receive_message).apply {
            text = message
            // Only during the explicitly authorized two-minute window; detached on exit.
            keepScreenOn = stage == WalletReceiver.Stage.READY
        }
        val retry = stage == WalletReceiver.Stage.UNAVAILABLE || stage == WalletReceiver.Stage.EXPIRED
        activity.requireViewById<Button>(R.id.receive_action).apply {
            if (stage == WalletReceiver.Stage.CONFIRM || retry) {
                setText(if (retry) R.string.receive_retry else R.string.receive_allow)
                setOnClickListener { if (isAttachedToWindow) {
                    if (retry) receiver.discover() else receiver.confirm()
                } }
            } else visibility = View.GONE
        }
        activity.requireViewById<Button>(R.id.receive_cancel).setOnClickListener {
            if (it.isAttachedToWindow) {
                receiver.close()
                list()
            }
        }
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
            activity.requireViewById<TextView>(R.id.wallet_status).apply {
                if (receiver.localUnavailable) setText(R.string.wallet_storage_unavailable)
                setBackgroundResource(R.drawable.wallet_action)
                isFocusable = true
                setOnClickListener { if (it.isAttachedToWindow) receive() }
            }
            return
        }
        activity.setContentView(R.layout.wallet_list)
        activity.requireViewById<TextView>(R.id.title).apply {
            contentDescription = activity.getString(R.string.wallet_receive)
            // Expand the refresh target into the unused area above, not over the first card.
            addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                val parent = view.parent as? View ?: return@addOnLayoutChangeListener
                parent.touchDelegate = TouchDelegate(Rect(0, 0, parent.width, view.bottom), view)
            }
            isFocusable = true
            setOnClickListener { if (it.isAttachedToWindow) receive() }
        }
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
