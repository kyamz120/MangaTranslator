package com.example.mangatranslator

import android.Manifest
import android.content.Intent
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

    private val prefs by lazy { getSharedPreferences(Prefs.NAME, MODE_PRIVATE) }
    private lateinit var langGroup: RadioGroup
    private lateinit var sourceGroup: RadioGroup
    private lateinit var rtlCheck: CheckBox
    private lateinit var debugZipSwitch: SwitchCompat
    private lateinit var engineGroup: RadioGroup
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
    override fun onResume() {
        super.onResume()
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
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        root.addView(TextView(this).apply {
            text = "Bấm “Bắt đầu”, cấp quyền hiển thị trên ứng dụng khác và quyền chụp màn hình. " +
                "Một nút tròn 訳 sẽ nổi trên màn hình: mở manga, bấm nút để dịch. " +
                "Chạm vào bản dịch để tắt."
            setPadding(0, 0, 0, pad)
        })

        root.addView(label("Ngôn ngữ truyện:"))
        sourceGroup = radioGroup(
            listOf("ja" to "Tiếng Nhật", "zh" to "Tiếng Trung giản thể"),
            prefs.getString(Prefs.SOURCE, "ja")!!
        )
        root.addView(sourceGroup)
        rtlCheck = CheckBox(this).apply {
            text = "Đọc từ phải sang trái (manga). Bỏ chọn với manhua/webtoon đọc trái sang phải"
            isChecked = prefs.getBoolean(Prefs.RTL, true)
        }
        root.addView(rtlCheck)

        root.addView(label("Dịch sang:"))
        langGroup = radioGroup(
            listOf("vi" to "Tiếng Việt", "en" to "English"),
            prefs.getString(Prefs.TARGET, "vi")!!
        )
        root.addView(langGroup)

        root.addView(label("Bộ dịch:"))
        engineGroup = radioGroup(
            listOf(
                "gemini_hybrid" to "Gemini kết hợp (app tìm vị trí chữ, Gemini đọc + dịch từng khung; gửi ảnh cắt lên Google)",
                "gemini_vision" to "Gemini đọc ảnh (gửi cả ảnh chụp lên Google, Gemini tự tìm vị trí chữ)",
                "mlkit" to "Google Translate offline (miễn phí, ML Kit)",
                "cloud" to "Google Cloud Translation API (cần API key, dịch tốt hơn)"
            ),
            prefs.getString(Prefs.ENGINE, "mlkit")!!
        )
        root.addView(engineGroup)

        apiKeyInput = EditText(this).apply {
            hint = "Google Cloud API key"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.getString(Prefs.API_KEY, ""))
        }
        root.addView(apiKeyInput)

        geminiKeyInput = EditText(this).apply {
            hint = "Gemini API key (aistudio.google.com)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.getString(Prefs.GEMINI_KEY, ""))
        }
        root.addView(geminiKeyInput)
        root.addView(label("Tên model Gemini (tự chọn, dùng cho cả 2 chế độ Gemini):"))
        geminiModelInput = EditText(this).apply {
            hint = "Model Gemini"
            setText(prefs.getString(Prefs.GEMINI_MODEL, Prefs.DEFAULT_GEMINI_MODEL))
        }
        root.addView(geminiModelInput)

        // Lưu ngay khi gạt, không cần bấm lại "Bắt đầu"
        debugZipSwitch = SwitchCompat(this).apply {
            text = "Lưu file zip kiểm tra (Download/MangaDebug) sau mỗi lần dịch"
            isChecked = prefs.getBoolean(Prefs.DEBUG_ZIP, true)
            setPadding(0, pad / 2, 0, pad / 2)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean(Prefs.DEBUG_ZIP, on).apply() }
        }
        root.addView(debugZipSwitch)

        root.addView(button("Tải trước mô hình dịch offline") { downloadModel() })
        root.addView(button("Bắt đầu") { start() })
        root.addView(button("Dừng") {
            startService(Intent(this, ScreenTranslateService::class.java)
                .setAction(ScreenTranslateService.ACTION_STOP))
        })

        setContentView(ScrollView(this).apply { addView(root) })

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
            .putBoolean(Prefs.RTL, rtlCheck.isChecked)
            .putString(Prefs.ENGINE, selected(engineGroup))
            .putString(Prefs.API_KEY, apiKeyInput.text.toString().trim())
            .putString(Prefs.GEMINI_KEY, geminiKeyInput.text.toString().trim())
            .putString(Prefs.GEMINI_MODEL, geminiModelInput.text.toString().trim()
                .ifEmpty { Prefs.DEFAULT_GEMINI_MODEL })
            .apply()
    }

    private fun selected(g: RadioGroup): String =
        g.findViewById<RadioButton>(g.checkedRadioButtonId)?.tag as? String ?: ""

    private fun radioGroup(options: List<Pair<String, String>>, current: String) =
        RadioGroup(this).apply {
            options.forEach { (key, title) ->
                val rb = RadioButton(context).apply { id = View.generateViewId(); text = title; tag = key }
                addView(rb)
                if (key == current) check(rb.id)
            }
            if (checkedRadioButtonId == -1) check(getChildAt(0).id)
        }

    private fun label(t: String) = TextView(this).apply { text = t; textSize = 16f }
    private fun button(t: String, onClick: () -> Unit) =
        Button(this).apply { text = t; setOnClickListener { onClick() } }
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
