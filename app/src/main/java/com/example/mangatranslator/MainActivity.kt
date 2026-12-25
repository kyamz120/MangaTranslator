package com.example.mangatranslator

import android.Manifest
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.SpannableString
import android.text.method.PasswordTransformationMethod
import android.text.style.ForegroundColorSpan
import android.text.style.ImageSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private companion object {
        val TEAL = 0xFF12897C.toInt()
        val TEAL_LIGHT = 0xFFE3F2EF.toInt()
        val INK = 0xFF1C2326.toInt()
        const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
    }

    private val prefs by lazy { getSharedPreferences(Prefs.NAME, MODE_PRIVATE) }
    private lateinit var langGroup: RadioGroup
    private lateinit var sourceGroup: RadioGroup
    private lateinit var rtlSwitch: SwitchCompat
    private lateinit var debugZipSwitch: SwitchCompat
    private lateinit var engineGroup: RadioGroup
    private lateinit var runButton: Button
    private lateinit var apiKeyInput: EditText
    private lateinit var geminiKeyInput: EditText
    private lateinit var geminiModelInput: EditText

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val data = res.data
            if (res.resultCode == RESULT_OK && data != null) {
                val intent = Intent(this, ScreenTranslateService::class.java)
                    .putExtra(ScreenTranslateService.EXTRA_RESULT_CODE, res.resultCode)
                    .putExtra(ScreenTranslateService.EXTRA_DATA, data)
                ContextCompat.startForegroundService(this, intent)
                toast("Đã bật! Mở app đọc manga rồi bấm nút 訳")
                moveTaskToBack(true)
            } else toast("Bạn cần cho phép chụp màn hình để dịch")
        }

    private val notifLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    /** Ngôn ngữ và công tắc zip có thể đã đổi từ menu bấm giữ nút 訳: đọc lại để màn hình cài đặt không ghi đè bằng giá trị cũ. */
    /** Một nút duy nhất: chưa chạy thì "Bắt đầu", đang chạy thì "Dừng". */
    private fun updateRunButton() {
        val on = ScreenTranslateService.isRunning
        val color = if (on) 0xFFD32F2F.toInt() else TEAL
        runButton.text = if (on) "Dừng" else "Bắt đầu"
        runButton.background = shape(color, 24, color)
        runButton.icon(if (on) R.drawable.ic_stop else R.drawable.ic_play, Color.WHITE)
    }

    /** Đặt icon sát chữ, cả cụm nằm giữa nút. */
    private fun Button.icon(res: Int, color: Int) {
        val d = getDrawable(res)!!.mutate().apply { setTint(color); setBounds(0, 0, dp(20), dp(20)) }
        val s = SpannableString("  $text")
        s.setSpan(ImageSpan(d, ImageSpan.ALIGN_BOTTOM), 0, 1, 0)
        isAllCaps = false
        text = s
    }

    override fun onPause() {
        ScreenTranslateService.onRunningChanged = null
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        ScreenTranslateService.onRunningChanged = { updateRunButton() }
        updateRunButton()
        syncRadio(langGroup, Prefs.TARGET, "vi")
        syncRadio(sourceGroup, Prefs.SOURCE, "ja")
        debugZipSwitch.isChecked = prefs.getBoolean(Prefs.DEBUG_ZIP, true)
    }

    private fun syncRadio(g: RadioGroup, key: String, default: String) {
        val v = prefs.getString(key, default)
        for (i in 0 until g.childCount) {
            val rb = g.getChildAt(i) as? RadioButton ?: continue
            if (rb.tag == v) { g.check(rb.id); break }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.WHITE
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR

        sourceGroup = chips(listOf(
            Triple("ja", "Tiếng Nhật", R.drawable.flag_jp),
            Triple("zh", "Tiếng Trung\n(giản thể)", R.drawable.flag_cn),
            Triple("zht", "Tiếng Trung\n(phồn thể)", R.drawable.flag_tw)
        ), prefs.getString(Prefs.SOURCE, "ja")!!)
        langGroup = chips(listOf(
            Triple("vi", "Tiếng Việt", R.drawable.flag_vn),
            Triple("en", "English", R.drawable.flag_gb)
        ), prefs.getString(Prefs.TARGET, "vi")!!)
        engineGroup = engines(prefs.getString(Prefs.ENGINE, "mlkit")!!)

        apiKeyInput = input(prefs.getString(Prefs.API_KEY, "")!!, true)
        geminiKeyInput = input(prefs.getString(Prefs.GEMINI_KEY, "")!!, true)
        geminiModelInput = input(prefs.getString(Prefs.GEMINI_MODEL, Prefs.DEFAULT_GEMINI_MODEL)!!, false)
        val cloudBox = field("Google Cloud API key", apiKeyInput, true)
        val geminiBox = column().apply {
            addView(field("Gemini API key (aistudio.google.com)", geminiKeyInput, true))
            addView(field("Tên model Gemini (dùng cho cả 2 chế độ Gemini)", geminiModelInput, false))
        }
        // Chỉ hiện ô nhập của bộ dịch đang chọn
        fun showFields() {
            val e = selected(engineGroup)
            cloudBox.visibility = if (e == "cloud") View.VISIBLE else View.GONE
            geminiBox.visibility = if (e.startsWith("gemini")) View.VISIBLE else View.GONE
        }
        engineGroup.setOnCheckedChangeListener { _, _ -> showFields() }
        showFields()

        val content = column().apply { setPadding(dp(16), dp(12), dp(16), dp(12)) }
        content.addView(TextView(this).apply {
            text = "Bấm “Bắt đầu”, cấp quyền hiển thị trên ứng dụng khác và quyền chụp màn hình.\n" +
                "Một nút tròn 訳 sẽ nổi trên màn hình: mở manga, bấm nút để dịch.\n" +
                "Chạm vào bản dịch để tắt."
            textSize = 14f
            setTextColor(0xFF0B5D54.toInt())
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = shape(TEAL_LIGHT, 16)
        }, spaced())

        // Hàng trên: hai ô ngang bằng nhau
        val row = LinearLayout(this)
        row.addView(card("Ngôn ngữ", sourceGroup),
            LinearLayout.LayoutParams(0, MATCH, 1f).apply { marginEnd = dp(6) })
        row.addView(card("Dịch sang", langGroup),
            LinearLayout.LayoutParams(0, MATCH, 1f).apply { marginStart = dp(6) })
        content.addView(row, spaced())

        content.addView(card("Bộ dịch", engineGroup, cloudBox, geminiBox), spaced())

        rtlSwitch = toggle("Đọc từ phải sang trái (manga). Tắt với manhua/webtoon đọc trái sang phải",
            prefs.getBoolean(Prefs.RTL, true))
        // Lưu ngay khi gạt, không cần bấm lại "Bắt đầu"
        debugZipSwitch = toggle("Lưu file zip kiểm tra (Download/MangaDebug) sau mỗi lần dịch",
            prefs.getBoolean(Prefs.DEBUG_ZIP, true))
        debugZipSwitch.setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean(Prefs.DEBUG_ZIP, on).apply() }

        val download = pill("Tải trước mô hình dịch offline", TEAL_LIGHT, TEAL) { downloadModel() }
        download.icon(R.drawable.ic_download, TEAL)
        content.addView(card("Tùy chọn", rtlSwitch, debugZipSwitch, download))

        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            elevation = dp(3).toFloat()
            addView(ImageView(context).apply { setImageResource(R.mipmap.ic_launcher) },
                LinearLayout.LayoutParams(dp(40), dp(40)))
            addView(TextView(context).apply {
                text = "Manga Dịch"
                textSize = 22f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(INK)
                setPadding(dp(14), 0, 0, 0)
            })
        }
        // Thanh nút cố định ở đáy, không bị cuộn mất
        runButton = pill("", TEAL, Color.WHITE) {
            if (ScreenTranslateService.isRunning) startService(
                Intent(this, ScreenTranslateService::class.java).setAction(ScreenTranslateService.ACTION_STOP))
            else start()
        }
        val actions = LinearLayout(this).apply {
            setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(runButton, LinearLayout.LayoutParams(MATCH, dp(48)))
        }
        updateRunButton()
        setContentView(column().apply {
            setBackgroundColor(0xFFF5F7F8.toInt())
            addView(header)
            addView(ScrollView(context).apply { addView(content) }, LinearLayout.LayoutParams(MATCH, 0, 1f))
            addView(actions)
        })

        if (Build.VERSION.SDK_INT >= 33) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun start() {
        savePrefs()
        if (selected(engineGroup) == "cloud" && apiKeyInput.text.isBlank()) {
            toast("Hãy nhập Google Cloud API key hoặc chọn bộ dịch khác"); return
        }
        if (selected(engineGroup).startsWith("gemini") && geminiKeyInput.text.isBlank()) {
            toast("Hãy nhập Gemini API key"); return
        }
        if (!Settings.canDrawOverlays(this)) {
            toast("Hãy bật “Hiển thị trên ứng dụng khác” rồi quay lại bấm Bắt đầu")
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun downloadModel() {
        savePrefs()
        lifecycleScope.launch {
            toast("Đang tải mô hình (~30 MB)…")
            val t = MlKitTranslator(selected(langGroup), selected(sourceGroup))
            try { t.ensureModel(); toast("Đã tải xong mô hình") }
            catch (e: Exception) { toast("Lỗi tải mô hình: ${e.message}") }
            finally { t.close() }
        }
    }

    private fun savePrefs() {
        prefs.edit()
            .putString(Prefs.TARGET, selected(langGroup))
            .putString(Prefs.SOURCE, selected(sourceGroup))
            .putBoolean(Prefs.RTL, rtlSwitch.isChecked)
            .putString(Prefs.ENGINE, selected(engineGroup))
            .putString(Prefs.API_KEY, apiKeyInput.text.toString().trim())
            .putString(Prefs.GEMINI_KEY, geminiKeyInput.text.toString().trim())
            .putString(Prefs.GEMINI_MODEL, geminiModelInput.text.toString().trim()
                .ifEmpty { Prefs.DEFAULT_GEMINI_MODEL })
            .apply()
    }

    private fun selected(g: RadioGroup): String =
        g.findViewById<RadioButton>(g.checkedRadioButtonId)?.tag as? String ?: ""

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun spaced() = LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(12) }

    private fun shape(fill: Int, radius: Int, stroke: Int = Color.TRANSPARENT) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        setStroke(dp(1), stroke)
    }

    private fun card(title: String, vararg children: View) = column().apply {
        setPadding(dp(12), dp(12), dp(12), dp(12))
        background = shape(Color.WHITE, 16, 0xFFE3E7E9.toInt())
        addView(TextView(context).apply {
            text = title
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(INK)
            setPadding(dp(4), 0, 0, dp(8))
        })
        children.forEach { addView(it) }
    }

    private fun radio(key: String, title: CharSequence) = RadioButton(this).apply {
        id = View.generateViewId()
        tag = key
        text = title
        textSize = 14f
        setTextColor(INK)
        buttonTintList = ColorStateList.valueOf(TEAL)
    }

    private fun RadioGroup.checkKey(current: String) {
        for (i in 0 until childCount) if (getChildAt(i).tag == current) check(getChildAt(i).id)
        if (checkedRadioButtonId == -1) check(getChildAt(0).id)
    }

    /** Các lựa chọn dạng ô bo tròn xếp dọc, ô đang chọn có nền và viền xanh. */
    private fun chips(options: List<Triple<String, String, Int>>, current: String) = RadioGroup(this).apply {
        options.forEach { (key, title, flag) ->
            val rb = radio(key, title).apply {
                setCompoundDrawablesRelativeWithIntrinsicBounds(flag, 0, 0, 0)
                compoundDrawablePadding = dp(6)
                background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_checked), shape(TEAL_LIGHT, 22, TEAL))
                    addState(intArrayOf(), shape(Color.WHITE, 22, 0xFFCFD6D9.toInt()))
                }
                minHeight = dp(46)
                setPadding(dp(2), dp(4), dp(6), dp(4))
            }
            addView(rb, RadioGroup.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(8) })
        }
        checkKey(current)
    }

    /** Danh sách bộ dịch: tên ở dòng trên, giải thích chữ nhỏ ở dòng dưới. */
    private fun engines(current: String) = RadioGroup(this).apply {
        listOf(
            Triple("gemini_hybrid", "Gemini kết hợp", "App tìm vị trí chữ, Gemini đọc + dịch từng khung; gửi ảnh cắt lên Google"),
            Triple("gemini_vision", "Gemini đọc ảnh", "Gửi cả ảnh chụp lên Google, Gemini tự tìm vị trí chữ"),
            Triple("mlkit", "Google Translate offline", "Miễn phí, ML Kit"),
            Triple("cloud", "Google Cloud Translation API", "Cần API key, dịch tốt hơn")
        ).forEach { (key, name, note) ->
            val label = SpannableString("$name\n$note").apply {
                setSpan(RelativeSizeSpan(0.86f), name.length, length, 0)
                setSpan(ForegroundColorSpan(0xFF66737A.toInt()), name.length, length, 0)
            }
            addView(radio(key, label).apply { setPadding(dp(4), dp(6), 0, dp(6)) },
                RadioGroup.LayoutParams(MATCH, WRAP))
        }
        checkKey(current)
    }

    private fun input(value: String, secret: Boolean) = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_TEXT or
            (if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else 0)
        setText(value)
        textSize = 15f
        setTextColor(INK)
        background = null
        setPadding(dp(12), dp(10), dp(8), dp(10))
    }

    /** Ô nhập có nhãn và viền; ô mật khẩu có nút con mắt để xem key. */
    private fun field(title: String, edit: EditText, secret: Boolean) = column().apply {
        setPadding(0, dp(8), 0, 0)
        addView(TextView(context).apply {
            text = title
            textSize = 12f
            setTextColor(0xFF66737A.toInt())
            setPadding(dp(4), 0, 0, dp(4))
        })
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = shape(Color.WHITE, 8, 0xFF9AA5AA.toInt())
            addView(edit, LinearLayout.LayoutParams(0, WRAP, 1f))
            if (secret) addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_eye)
                setColorFilter(0xFF66737A.toInt())
                contentDescription = "Hiện hoặc ẩn key"
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setOnClickListener {
                    val hidden = edit.transformationMethod != null
                    edit.transformationMethod =
                        if (hidden) null else PasswordTransformationMethod.getInstance()
                    edit.setSelection(edit.text.length)
                    setImageResource(if (hidden) R.drawable.ic_eye_off else R.drawable.ic_eye)
                }
            })
        })
    }

    /** Công tắc dùng chung cho mọi tuỳ chọn bật/tắt. */
    private fun toggle(label: String, on: Boolean) = SwitchCompat(this).apply {
        text = label
        textSize = 14f
        setTextColor(INK)
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(states, intArrayOf(TEAL, 0xFFF1F1F1.toInt()))
        trackTintList = ColorStateList(states, intArrayOf(0x8012897C.toInt(), 0x55000000))
        isChecked = on
        switchPadding = dp(12)
        setPadding(dp(4), dp(10), 0, dp(10))
    }

    private fun pill(t: String, fill: Int, textColor: Int, onClick: () -> Unit) = Button(this).apply {
        text = t
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(textColor)
        background = shape(fill, 24, if (fill == Color.WHITE) 0xFFCFD6D9.toInt() else fill)
        stateListAnimator = null
        setOnClickListener { onClick() }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
