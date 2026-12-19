package dev.mishakov.pockethub.wear

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.hypot
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [30, 35, 36], qualifiers = "ru-rRU-sw160dp-w160dp-h160dp-round-watch-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class WalletScreensTest {
    @Before fun enableSystemGestures() = enableWatchBack()

    private val secret = "  Синтетика 🚗\r\n"
    private val name = "Карта для проверки названия на круглом дисплее"

    private fun snapshot(
        version: Long, count: Int = 2, dense: Boolean = false, labels: List<String> = emptyList()
    ): ByteArray {
        val cards = JSONArray()
        repeat(count) { i ->
            cards.put(JSONObject().put("id", UUID(0L, i.toLong()).toString())
                .put("name", labels.getOrNull(i) ?: if (i == 0) name else "Test $i")
                .put("format", if (dense) "CODE128" else "QR")
                .put("payload", if (dense) "X".repeat(48) else secret))
        }
        return JSONObject().put("schemaVersion", 1).put("revision", version)
            .put("cards", cards).toString().encodeToByteArray()
    }

    private fun WearActivity.rows() = requireViewById<LinearLayout>(R.id.wallet_rows)
    private fun WearActivity.secure() =
        (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0

    private fun WearActivity.layoutRound(): View {
        val root = requireNotNull(requireViewById<ViewGroup>(android.R.id.content).getChildAt(0))
        val size = (resources.configuration.screenWidthDp * resources.displayMetrics.density).roundToInt()
        val spec = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
        root.measure(spec, spec)
        root.layout(0, 0, size, size)
        return root
    }

    private fun WearActivity.select(index: Int = 0): View {
        assertTrue(rows().getChildAt(index).performClick())
        requireNotNull(wallet.pending).get(10, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
        val view = layoutRound()
        shadowOf(Looper.getMainLooper()).idle()
        return view
    }

    @Test fun compactWalletShowsTwoWholeButtonsAndEmptyMessageAtLargeFont() {
        checkVisibleRows(listOf("Пекарня", "Супермаркет"), 1.3f)
    }

    @Test
    @Config(sdk = [35, 36], qualifiers = "ru-rRU-sw233dp-w233dp-h233dp-round-watch-xhdpi")
    fun largeWalletShowsThreeWholeButtonsOn466pxCircle() {
        checkVisibleRows(listOf("Пекарня", "Супермаркет", "Спорт"), 1f)
    }

    private fun checkVisibleRows(labels: List<String>, font: Float) {
        val scale = RuntimeEnvironment.getFontScale()
        RuntimeEnvironment.setFontScale(font)
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        try {
            with(controller.get()) {
                requireViewById<Button>(R.id.wallet).performClick()
                layoutRound()
                val status = requireViewById<TextView>(R.id.wallet_status)
                assertFalse((status.parent as ScrollView).canScrollVertically(1))
                assertTrue(wallet.acceptSnapshot(snapshot(1, count = labels.size, labels = labels)))
                layoutRound()
                val viewport = requireViewById<ScrollView>(R.id.wallet_scroll)
                assertFalse(viewport.canScrollVertically(1))
                labels.forEachIndexed { index, text ->
                    val row = rows().getChildAt(index) as Button
                    assertEquals(text, row.text.toString())
                    assertEquals(1, row.lineCount)
                    assertTrue(row.height >= 48 * resources.displayMetrics.density)
                    assertTrue(row.bottom <= viewport.height)
                }
                assertTrue(wallet.acceptSnapshot(snapshot(2, dense = true)))
                select()
                layoutRound()
                val fallback = requireViewById<TextView>(R.id.wallet_status)
                assertEquals(getString(R.string.wallet_unavailable), fallback.text)
                assertFalse((fallback.parent as ScrollView).canScrollVertically(1))
            }
        } finally {
            controller.pause().stop().destroy()
            RuntimeEnvironment.setFontScale(scale)
        }
    }

    @Test fun listOnlyExposesNamesLargeFontFitsAndPauseDoesNotRevealTheCodeAgain() {
        val scale = RuntimeEnvironment.getFontScale()
        RuntimeEnvironment.setFontScale(1.3f)
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        try {
            with(controller.get()) {
                assertNull(findViewById<View>(R.id.wallet_rows))
                assertTrue(requireViewById<Button>(R.id.wallet).performClick())
                assertTrue(wallet.acceptSnapshot(snapshot(1, count = 24)))
                assertEquals(24, rows().childCount)
                assertTrue(secure())
                val root = layoutRound()
                val visible = requireViewById<ScrollView>(R.id.wallet_scroll)
                assertTrue(hypot(visible.width.toDouble(), visible.height.toDouble()) < root.width)
                assertTrue(visible.canScrollVertically(1))
                val header = requireViewById<TextView>(R.id.title)
                assertEquals(header.text.length, requireNotNull(header.layout).getLineEnd(0))
                assertEquals(0, header.layout.getEllipsisCount(0))
                assertTrue(header.bottom <= visible.top)
                assertTrue(hypot(root.width / 2.0 - header.left, root.height / 2.0 - header.top) < root.width / 2.0)
                val first = rows().getChildAt(0) as Button
                assertEquals(name, first.text.toString())
                assertTrue(first.height >= 48 * resources.displayMetrics.density)
                assertTrue(first.lineCount > 1)
                assertEquals(name.length, requireNotNull(first.layout).getLineEnd(first.lineCount - 1))
                assertFalse(first.isSaveEnabled)
                assertEquals("Test 23", (rows().getChildAt(23) as Button).text.toString())
                val code = select()
                assertTrue(code is CodeView)
                assertTrue(secure())
                assertFalse(code.isSaveEnabled)
                assertEquals(getString(R.string.wallet_dismiss), code.contentDescription)
                assertFalse(code.contentDescription.contains(secret))
                controller.pause()
                assertFalse(code.isAttachedToWindow)
                controller.resume()
                assertEquals(24, rows().childCount)
                watchBack()
                assertFalse(secure())
                assertNotNull(findViewById<View>(R.id.wallet))
            }
        } finally {
            controller.pause().stop().destroy()
            RuntimeEnvironment.setFontScale(scale)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-sw192dp-w192dp-h192dp-round-watch-xhdpi")
    fun tapOrBackReturnsToListAndNewerEmptySnapshotHidesCodeImmediately() {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        with(controller.get()) {
            requireViewById<Button>(R.id.wallet).performClick()
            assertTrue(wallet.acceptSnapshot(snapshot(1)))
            assertEquals("Wallet", requireViewById<TextView>(R.id.title).text.toString())
            assertTrue(select(1).performClick())
            assertEquals(2, rows().childCount)
            assertTrue(select() is CodeView)
            watchBack()
            val old = select()
            assertTrue(old.isAttachedToWindow)
            assertFalse(wallet.acceptSnapshot(snapshot(1, count = 0)))
            assertTrue(old.isAttachedToWindow)
            assertTrue(wallet.acceptSnapshot(snapshot(2, count = 0)))
            assertFalse(old.isAttachedToWindow)
            assertEquals(getString(R.string.wallet_empty), requireViewById<TextView>(R.id.wallet_status).text)
        }
        controller.pause().stop().destroy()
    }

    @Test fun denseBarcodeHasExplicitFallbackAndNeverDisplaysPartialData() {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        with(controller.get()) {
            requireViewById<Button>(R.id.wallet).performClick()
            assertTrue(wallet.acceptSnapshot(snapshot(1, dense = true)))
            select()
            val status = requireViewById<TextView>(R.id.wallet_status)
            assertEquals(getString(R.string.wallet_unavailable), status.text)
            assertTrue(status.performClick())
            assertEquals(2, rows().childCount)
        }
        controller.pause().stop().destroy()
    }

    @Test
    fun buttonToNativeCanvasAndBackDecodesExactPhoneLiteral() {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        with(controller.get()) {
            requireViewById<Button>(R.id.wallet).performClick()
            assertTrue(wallet.acceptSnapshot(snapshot(1)))
            val view = select(1)
            assertTrue(view is CodeView)
            val (w, h) = view.width to view.height
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            assertTrue(pixels.all { it == android.graphics.Color.BLACK || it == android.graphics.Color.WHITE })
            val source = RGBLuminanceSource(w, h, pixels)
            val decoded = MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(source)))
            assertTrue(decoded.text == secret)
            watchBack()
            view.draw(Canvas(bitmap))
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            assertTrue(pixels.all { it == android.graphics.Color.WHITE })
            bitmap.recycle()
        }
        controller.pause().stop().destroy()
    }

    @Test
    @Config(sdk = [35, 36], qualifiers = "ru-rRU-sw233dp-w233dp-h233dp-round-watch-xhdpi")
    fun cancelledGestureRetainsCodeAndCommittedGestureClosesItOn466pxCircle() {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        with(controller.get()) {
            requireViewById<Button>(R.id.wallet).performClick()
            assertTrue(wallet.acceptSnapshot(snapshot(1)))
            val active = select()
            assertTrue(active is CodeView)
            assertEquals(466, active.width)
            watchBack(cancel = true)
            assertTrue(active.isAttachedToWindow)
            assertTrue(secure())
            watchBack()
            assertFalse(active.isAttachedToWindow)
            assertEquals(2, rows().childCount)
        }
        controller.pause().stop().destroy()
    }

    @Test fun replacementBeforePostedResultCannotResurrectRemovedCode() {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        with(controller.get()) {
            requireViewById<Button>(R.id.wallet).performClick()
            assertTrue(wallet.acceptSnapshot(snapshot(1)))
            rows().getChildAt(0).performClick()
            requireNotNull(wallet.pending).get(10, TimeUnit.SECONDS)
            assertTrue(wallet.acceptSnapshot(snapshot(2, count = 0)))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(getString(R.string.wallet_empty), requireViewById<TextView>(R.id.wallet_status).text)
        }
        controller.pause().stop().destroy()
    }
}
