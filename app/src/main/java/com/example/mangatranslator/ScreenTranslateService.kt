package com.example.mangatranslator

import android.annotation.SuppressLint
import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.*
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.*
import kotlin.math.abs

class ScreenTranslateService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "stop"
        /** Màn hình chính dùng để đổi nút Bắt đầu / Dừng. */
        var isRunning = false
            private set
        var onRunningChanged: (() -> Unit)? = null
        private const val CHANNEL = "manga_translate"
        private const val NOTIF_ID = 1
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var wm: WindowManager
    private var projection: MediaProjection? = null
    private var capturer: ScreenCapturer? = null
    private var ocr: JapaneseOcr? = null
    private var translator: TextTranslator? = null
    private var vision: GeminiVisionTranslator? = null
    private var hybrid: GeminiHybridTranslator? = null

    private var bubble: TextView? = null
    private lateinit var bubbleParams: WindowManager.LayoutParams
    private var resultView: View? = null
    private var menuView: View? = null
    private val handler = Handler(Looper.getMainLooper())
    private var busy = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        startForegroundCompat()

        if (projection == null) {
            val code = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
            val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
                intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
            else @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)
            if (data == null) { stopSelf(); return START_NOT_STICKY }

            val mpm = getSystemService(MediaProjectionManager::class.java)
            val proj = mpm.getMediaProjection(code, data)
            projection = proj
            isRunning = true
            onRunningChanged?.invoke()
            capturer = ScreenCapturer(this, proj) { scope.launch { stopSelf() } }
            val sp = getSharedPreferences(Prefs.NAME, MODE_PRIVATE)
            BubbleOps.RIGHT_TO_LEFT = sp.getBoolean(Prefs.RTL, true)
            ocr = JapaneseOcr(DebugDump(this), sp.getString(Prefs.SOURCE, "ja")!!)
            translator = createTranslator()
            showBubble()
        }
        return START_NOT_STICKY
    }

    private fun createTranslator(): TextTranslator {
        val p = getSharedPreferences(Prefs.NAME, MODE_PRIVATE)
        val target = p.getString(Prefs.TARGET, "vi")!!
        val src = p.getString(Prefs.SOURCE, "ja")!!
        vision = null
        hybrid = null
        return when (p.getString(Prefs.ENGINE, "mlkit")) {
            "cloud" -> GoogleCloudTranslator(p.getString(Prefs.API_KEY, "")!!, target, src)
            // Đọc ảnh bằng Gemini; nếu lỗi sẽ quay về OCR + dịch offline
            "gemini_vision" -> {
                vision = GeminiVisionTranslator(
                    p.getString(Prefs.GEMINI_KEY, "")!!,
                    p.getString(Prefs.GEMINI_MODEL, Prefs.DEFAULT_GEMINI_MODEL)!!,
                    target,
                    src
                )
                MlKitTranslator(target, src)
            }
            // Kết hợp: app tìm vị trí chữ, Gemini đọc + dịch ảnh cắt từng khung; lỗi thì dịch offline từ OCR
            "gemini_hybrid" -> {
                hybrid = GeminiHybridTranslator(
                    p.getString(Prefs.GEMINI_KEY, "")!!,
                    p.getString(Prefs.GEMINI_MODEL, Prefs.DEFAULT_GEMINI_MODEL)!!,
                    target,
                    ocr?.debug,
                    src
                )
                MlKitTranslator(target, src)
            }
            "gemini" -> FallbackTranslator(
                GeminiTranslator(
                    p.getString(Prefs.GEMINI_KEY, "")!!,
                    p.getString(Prefs.GEMINI_MODEL, Prefs.DEFAULT_GEMINI_MODEL)!!,
                    target,
                    src
                ),
                MlKitTranslator(target, src)
            ) { why -> toast("Gemini lỗi → dịch offline. ($why)") }
            else -> MlKitTranslator(target, src)
        }
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Dịch manga", NotificationManager.IMPORTANCE_LOW)
        )
        val stopIntent = PendingIntent.getService(
            this, 0, Intent(this, ScreenTranslateService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_translate)
            .setContentTitle("Manga Dịch đang chạy")
            .setContentText("Bấm nút 訳 trên màn hình để dịch")
            .addAction(0, "Dừng", stopIntent)
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        ServiceCompat.startForeground(this, NOTIF_ID, notif, type)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showBubble() {
        val d = resources.displayMetrics.density
        val size = (56 * d).toInt()
        val view = TextView(this).apply {
            foreground = getDrawable(R.drawable.ic_stat_translate)
            foregroundGravity = Gravity.CENTER
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xE012897C.toInt())
            }
        }
        bubbleParams = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = (8 * d).toInt(); y = (200 * d).toInt() }

        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0; var startY = 0
        var touchX = 0f; var touchY = 0f
        var moved = false
        var longPressed = false
        // Bấm giữ (không kéo) -> mở menu chọn ngôn ngữ
        val longPress = Runnable {
            if (!moved) {
                longPressed = true
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                showMenu()
            }
        }
        view.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = bubbleParams.x; startY = bubbleParams.y
                    touchX = e.rawX; touchY = e.rawY; moved = false; longPressed = false
                    handler.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - touchX; val dy = e.rawY - touchY
                    if (abs(dx) > slop || abs(dy) > slop) { moved = true; handler.removeCallbacks(longPress) }
                    if (moved) {
                        bubbleParams.x = startX + dx.toInt()
                        bubbleParams.y = startY + dy.toInt()
                        wm.updateViewLayout(v, bubbleParams)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPress)
                    if (!moved && !longPressed) onBubbleClick()
                }
                MotionEvent.ACTION_CANCEL -> handler.removeCallbacks(longPress)
            }
            true
        }
        wm.addView(view, bubbleParams)
        bubble = view
    }

    /** Menu bấm giữ: chọn ngôn ngữ dịch ra + ngôn ngữ gốc của truyện, áp dụng ngay không cần mở lại app. */
    private fun showMenu() {
        if (busy) { toast("Đang dịch, thử lại sau khi xong"); return }
        hideMenu()
        val sp = getSharedPreferences(Prefs.NAME, MODE_PRIVATE)
        val menu = QuickMenu.build(
            this, sp.getString(Prefs.TARGET, "vi")!!, sp.getString(Prefs.SOURCE, "ja")!!,
            onTarget = { applyLanguage(target = it) },
            onSource = { applyLanguage(source = it) },
            debugZip = sp.getBoolean(Prefs.DEBUG_ZIP, true),
            onDebugZip = { on ->
                sp.edit().putBoolean(Prefs.DEBUG_ZIP, on).apply()
                hideMenu()
                toast(if (on) "Đã bật lưu zip kiểm tra" else "Đã tắt lưu zip kiểm tra")
            },
            onStop = { hideMenu(); stopSelf() }       // onDestroy sẽ gỡ nút, bản dịch và dừng chụp màn hình
        )
        // Chạm ra ngoài menu thì đóng
        menu.setOnTouchListener { _, e -> if (e.action == MotionEvent.ACTION_OUTSIDE) hideMenu(); false }

        val d = resources.displayMetrics.density
        val w = (QuickMenu.WIDTH_DP * d).toInt()
        val gap = (8 * d).toInt()
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        var x = bubbleParams.x + bubbleParams.width + gap            // ưu tiên bên phải nút
        if (x + w > screenW) x = (bubbleParams.x - gap - w).coerceAtLeast(0)
        val y = bubbleParams.y.coerceAtMost((screenH - (QuickMenu.HEIGHT_DP * d).toInt()).coerceAtLeast(0))
        val params = WindowManager.LayoutParams(
            w, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; this.x = x; this.y = y }
        wm.addView(menu, params)
        menuView = menu
    }

    private fun hideMenu() {
        menuView?.let { runCatching { wm.removeView(it) } }
        menuView = null
    }

    /** Lưu ngôn ngữ mới và dựng lại bộ OCR/bộ dịch tương ứng (bản dịch đang hiện, nếu có, là của ngôn ngữ cũ nên bỏ). */
    private fun applyLanguage(target: String? = null, source: String? = null) {
        hideMenu()
        if (busy) { toast("Đang dịch, thử lại sau khi xong"); return }
        val sp = getSharedPreferences(Prefs.NAME, MODE_PRIVATE)
        val oldTarget = sp.getString(Prefs.TARGET, "vi")!!
        val oldSource = sp.getString(Prefs.SOURCE, "ja")!!
        val newTarget = target ?: oldTarget
        val newSource = source ?: oldSource
        if (newTarget == oldTarget && newSource == oldSource) return

        sp.edit().putString(Prefs.TARGET, newTarget).putString(Prefs.SOURCE, newSource).apply()
        removeResult()
        translator?.close()
        if (newSource != oldSource) {
            ocr?.close()
            ocr = JapaneseOcr(DebugDump(this), newSource)
        }
        translator = createTranslator()
        toast("${SourceLang.name(newSource).replaceFirstChar { it.uppercase() }} → ${QuickMenu.targetName(newTarget)}")
    }

    private fun onBubbleClick() {
        if (busy) return
        if (resultView != null) { removeResult(); return }   // bấm lần nữa để tắt bản dịch
        busy = true
        scope.launch {
            try {
                bubble?.visibility = View.INVISIBLE            // ẩn nút để không lọt vào ảnh chụp
                delay(250)
                val bmp = capturer?.capture()
                bubble?.visibility = View.VISIBLE
                if (bmp == null) { toast("Không chụp được màn hình"); return@launch }

                bubble?.foreground = null
                bubble?.text = "…"
                val items = try { translatePage(bmp) } finally { bmp.recycle(); flushDebug() }
                val source = getSharedPreferences(Prefs.NAME, MODE_PRIVATE).getString(Prefs.SOURCE, "ja")!!
                if (items.isEmpty()) {
                    toast("Không thấy chữ ${SourceLang.name(source)} trong trang. " +
                        "Nếu truyện là ngôn ngữ khác, bấm giữ nút 訳 để đổi.")
                    return@launch
                }
                showResult(items)
                LanguageCheck.warning(items.map { it.first.text }, source)?.let { toast(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Lỗi: ${e.message}")
            } finally {
                busy = false
                bubble?.text = ""
                bubble?.foreground = getDrawable(R.drawable.ic_stat_translate)
                bubble?.visibility = View.VISIBLE
            }
        }
    }

    /** Chế độ đọc ảnh: Gemini làm hết. Lỗi (hoặc không bật chế độ này) thì OCR bằng ML Kit rồi dịch. */
    private suspend fun translatePage(bmp: Bitmap): List<Pair<TextBubble, String>> {
        vision?.let { v ->
            try {
                return v.translatePage(bmp)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Gemini (đọc ảnh) lỗi → dùng OCR + dịch offline. (${e.message})")
            }
        }
        val page = PageInfo(bmp.width, bmp.height, BubbleOps.RIGHT_TO_LEFT)
        val found = withContext(Dispatchers.Default) { ocr!!.recognize(bmp, columnBlocks = hybrid != null) }
        if (found.isEmpty()) return emptyList()
        hybrid?.let { h ->
            try {
                return h.translate(bmp, found)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ocr?.debug?.line("Gemini (kết hợp) lỗi → dịch offline từ OCR: ${e.message}")
                toast("Gemini (kết hợp) lỗi → dịch offline từ OCR. (${e.message})")
            }
        }
        return translateOffline(bmp, page)
    }

    /**
     * Dịch offline (ML Kit) từ kết quả OCR. Khác với Gemini (tự loại vùng không phải chữ truyện),
     * ở đây phải tự lọc: ColumnFinder tìm cột chữ theo hình học nên có thể trúng nét vẽ (áo choàng, dây
     * đai, thanh trạng thái...). Những vùng này OCR đọc ra rỗng, nếu cứ vẽ thì thành ô trắng đè lên tranh.
     * Chỉ xét văn bản, KHÔNG xét độ tin cậy.
     *
     * Khung đầu vào là khung ML Kit đã tách ([JapaneseOcr.offlineBubbles]): khung bị gộp quá lớn (nhiều cụm chữ,
     * nhiều cột xếp so le hoặc lẫn chữ ngang với chữ dọc) được tách lại theo từng cụm trước khi dịch, để bản dịch
     * không trộn chữ giữa các cột. Cũng vì vậy không dùng khối cột của chế độ Gemini kết hợp ở đây: khối cột
     * to hơn chữ thật và chữ của nó là chữ gợi ý ghép từ nhiều khung ML Kit.
     */
    private suspend fun translateOffline(bmp: Bitmap, page: PageInfo): List<Pair<TextBubble, String>> {
        val found = ocr!!.offlineBubbles()
        val readable = found.filter { b -> b.text.any { it.isLetterOrDigit() } }
        ocr?.debug?.saveAnnotated("98-offline-boxes", bmp, readable.mapIndexed { i, b -> "o${i + 1}" to b.rect })
        val dropped = found.size - readable.size
        if (dropped > 0) ocr?.debug?.line("Dịch offline: bỏ $dropped vùng OCR rỗng (không có chữ), giữ ${readable.size}")
        if (readable.isEmpty()) return emptyList()
        val translated = translator!!.translateBubbles(readable, page)
        // Bản dịch rỗng cũng bỏ (ô trắng không có chữ)
        return readable.zip(translated).filter { (_, vi) -> vi.isNotBlank() }
    }

    private fun showResult(items: List<Pair<TextBubble, String>>) {
        removeResult()
        val view = TranslationOverlayView(this, items) { removeResult() }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        wm.addView(view, params)
        resultView = view
        // Đưa nút 訳 lên trên lớp bản dịch
        bubble?.let { wm.removeView(it); wm.addView(it, bubbleParams) }
    }

    private fun removeResult() {
        resultView?.let { runCatching { wm.removeView(it) } }
        resultView = null
    }

    /** Ghi file debug (nếu công tắc đang bật) ở luồng nền, rồi báo đường dẫn + kích thước thật của file. */
    private suspend fun flushDebug() {
        val d = ocr?.debug ?: return
        val msg = withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) { d.flush() } ?: return
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        isRunning = false
        onRunningChanged?.invoke()
        scope.cancel()
        handler.removeCallbacksAndMessages(null)
        hideMenu()
        removeResult()
        bubble?.let { runCatching { wm.removeView(it) } }
        capturer?.release()
        projection?.stop()
        translator?.close()
        ocr?.close()
        super.onDestroy()
    }
}
