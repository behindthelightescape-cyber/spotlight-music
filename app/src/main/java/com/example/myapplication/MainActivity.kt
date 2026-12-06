package com.example.myapplication

import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.setPadding
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.*
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.URL
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import android.media.AudioManager

// --- 資料模型 ---
data class Script(
    val id: String = UUID.randomUUID().toString(),
    var name: String,
    var description: String,
    val scenes: MutableList<Scene>,
    var welcomeMusic: AudioItem? = null
)

data class Scene(
    val id: String = UUID.randomUUID().toString(),
    var title: String,
    var description: String = "",
    val bgmList: MutableList<AudioItem>,
    val sfxList: MutableList<AudioItem>
)

data class AudioItem(
    val id: String = UUID.randomUUID().toString(),
    var name: String,
    var uriString: String?,
    val icon: String = "🎵",
    var volume: Float = 0.5f,
    var autoNext: Boolean = false, // 預設為 false (保持原本的循環播放)
    var useSpecificVolume: Boolean = false,
    var instantPlay: Boolean = false
)
// --- 線上音樂庫資料模型 ---
data class CloudBgm(
    val song_id: String,
    val name: String,
    val url: String,
    val format: String,
    val file_size: Long,
    val auto_next: Boolean = false,
    val use_specific_volume: Boolean = false,
    val volume: Float = 1.0f,
    val song_order: Int = 0
)
data class CloudSfx(
    val song_id: String,
    val name: String,
    val url: String,
    val format: String,
    val file_size: Long,
    val icon: String = "⚡",
    val song_order: Int = 0
)
data class CloudScene(
    val id: String,
    val title: String,
    val description: String = "",
    val bgm: List<CloudBgm> = emptyList(),
    val sfx: List<CloudSfx> = emptyList()
)
data class CloudScript(
    val id: String,
    val name: String,
    val description: String = "",
    val scenes: List<CloudScene> = emptyList()
)
data class CloudCatalogResponse(
    val success: Boolean,
    val scripts: List<CloudScript> = emptyList()
)

class MainActivity : AppCompatActivity() {

    private val APP_VERSION = "v4.7.0"
    private val MAX_SFX_PER_SCENE = 20   // SFX 格子上限，防止大量 View 拖垮老手機
    private var logoResId: Int = 0   // 快取 logo drawable ID，避免每次 render 都做 reflection lookup
    // --- 核心變數 ---
    private var activeSfxPlayer: android.media.MediaPlayer? = null
    private var playingSfxItemId: String? = null   // 記錄正在播放的 SFX id，供 renderUI() 後恢復按鈕顏色

    // --- Ducking 閃避效果變數 ---
    private var isDucking = false // 是否正在讓路給音效
    private var mediaController: MediaController? = null
    private var scripts = mutableListOf<Script>()
    private var filteredScripts = mutableListOf<Script>()

    private var globalOpeningSong: AudioItem? = null

    private var currentView = "LIST"
    private var viewingScript: Script? = null
    private var viewingSceneIndex = -1
    private var isSidebarOpen = false

    private var playingScriptId: String? = null
    private var playingSceneIndex = -2
    private var playingBgmIndex = -1
    private var isPlaying = false
    private var isPlayingOpening = false

    private var blockingDialog: AlertDialog? = null

    private var sfxVolume = 1.0f
    private lateinit var audioManager: AudioManager
    private var bgmVolume = 1.0f

    private val handler = Handler(Looper.getMainLooper())
    private var isDraggingSeekBar = false
    private var seekSuppressUntil = 0L      // seekTo() 後暫時抑制進度更新，避免 ExoPlayer 非同步回報舊位置
    private var pendingSeekMs = -1L         // seekTo() 的目標位置，suppress 期間主動釘住 seekbar 在此位置
    private var playPauseButton: ImageView? = null               // 直接更新播放鍵，避免整個 renderUI()
    private var playerTrackNameView: TextView? = null            // 直接更新曲名文字，避免整個 renderUI()
    private var bgmPlaylistLayout: LinearLayout? = null          // 直接更新歌單 highlight，避免整個 renderUI()
    private var scriptListContainerRef: LinearLayout? = null     // 直接更新劇本卡片區，搜尋時不重建整頁
    private var dashboardRootRef: FrameLayout? = null            // sidebar overlay 用，避免開關 sidebar 重建整頁
    private var sidebarScrimRef: View? = null                    // sidebar scrim 參考，closeSidebar 移除用
    private var sidebarViewRef: View? = null                     // sidebar ScrollView 參考，closeSidebar 移除用
    private var pendingFadeIn = false                            // STATE_READY 後才 fadeIn，消除切歌 loading 靜音
    private val saveDebounceRunnable = Runnable { saveData() }   // 備忘欄防抖動存檔
    private val searchDebounceRunnable = Runnable { filterScripts(); refreshScriptList() } // 搜尋防抖動
    private var updateProgressRunnable: Runnable? = null
    private var progressSeekBar: SeekBar? = null
    private var timeTextView: TextView? = null

    private var volumeAnimator: ValueAnimator? = null
    private lateinit var prefs: SharedPreferences
    private val gson = Gson()
    private lateinit var rootContainer: FrameLayout
    private var searchKeyword = ""

    private var backgroundLogoView: ImageView? = null

    private var onAudioPickedAction: ((AudioItem) -> Unit)? = null
    // --- 驗證相關變數 (新增) ---
    private val PREF_IS_ACTIVATED = "is_device_activated_v1" // 儲存狀態的 Key
    private val OFFICIAL_SERIAL_CODE = "130538456" // ⬅️ 在這裡設定你的正確序號
    private val UPDATE_CHECK_URL = "https://raw.githubusercontent.com/behindthelightescape-cyber/spotlight-music/main/version.json"
    private val CLOUD_CATALOG_URL = "https://hub.spotlightlarp.com/api/spotlight/audio/catalog"
    private var isDownloadingUpdate = false
    private var transferServerSocket: ServerSocket? = null


    // ──────────────────────
    // Launchers (匯出入)
    // ──────────────────────
    private val exportFullPackage = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        uri?.let { exportFullZip(it) }
    }

    private val importFullPackage = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { importFullZip(it) }
    }

    private val exportJsonLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri?.let {
            val json = gson.toJson(scripts)  // main thread 序列化，避免 IO thread 讀 scripts 時的競態
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    contentResolver.openOutputStream(it)?.use { stream ->
                        stream.write(json.toByteArray())
                    }
                    withContext(Dispatchers.Main) { showToast("純 JSON 匯出成功") }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) { showToast("匯出失敗") }
                }
            }
        }
    }

    private val importJsonLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let {
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val imported = contentResolver.openInputStream(it)?.use { stream ->
                        val json = stream.reader().readText()
                        gson.fromJson<MutableList<Script>>(json, object : TypeToken<MutableList<Script>>() {}.type)
                    }
                    if (imported != null) {
                        imported.forEach { script ->
                            script.welcomeMusic?.let { fixAudioPath(it) }
                            script.scenes.forEach { scene ->
                                scene.bgmList.forEach { fixAudioPath(it) }
                                scene.sfxList.forEach { fixAudioPath(it) }
                            }
                        }
                        withContext(Dispatchers.Main) {
                            scripts.clear()
                            scripts.addAll(imported)
                            saveData()
                            cleanupOrphanAudioFiles()
                            filterScripts()
                            renderUI()
                            showToast("純 JSON 匯入成功")
                        }
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) { showToast("匯入失敗") }
                }
            }
        }
    }

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        result.contents?.let { downloadAndMergeFromServer(it) }
    }

    // ──────────────────────
    // 優化版選歌：背景複製 + 進度條
    // ──────────────────────
    private val pickAudio = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) {
            onAudioPickedAction = null
            return@registerForActivityResult
        }

        val processingDialog = AlertDialog.Builder(this)
            .setMessage("正在處理音訊檔案...")
            .setCancelable(false)
            .create()
        processingDialog.window?.setBackgroundDrawable(createDialogBg())
        processingDialog.show()

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (e: Exception) { e.printStackTrace() }

                val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
                val random = (100..999).random()
                var ext = "mp3"
                contentResolver.getType(uri)?.let { mime ->
                    if (mime.contains("wav")) ext = "wav"
                    else if (mime.contains("ogg")) ext = "ogg"
                    else if (mime.contains("m4a")) ext = "m4a"
                }
                val fileName = "audio_${timeStamp}_$random.$ext"

                val audioDir = File(filesDir, "audio")
                audioDir.mkdirs()
                val targetFile = File(audioDir, fileName)

                contentResolver.openInputStream(uri)?.use { input ->
                    targetFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }

                // WAV 自動轉 AAC，減少日後播放時的 prepare() 時間
                val finalFile = if (ext == "wav") {
                    withContext(Dispatchers.Main) {
                        processingDialog.setMessage("正在壓縮 WAV → AAC，請稍候...")
                    }
                    val m4aFile = File(targetFile.parent, "${targetFile.nameWithoutExtension}.m4a")
                    if (transcodeToAAC(targetFile, m4aFile)) {
                        targetFile.delete()
                        m4aFile
                    } else {
                        targetFile  // 轉檔失敗就保留原始 WAV
                    }
                } else {
                    targetFile
                }

                var displayName = "未命名音訊"
                contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx != -1) displayName = cursor.getString(idx).substringBeforeLast(".")
                    }
                }

                val internalUri = Uri.fromFile(finalFile).toString()
                val newItem = AudioItem(name = displayName, uriString = internalUri)

                withContext(Dispatchers.Main) {
                    processingDialog.dismiss()
                    onAudioPickedAction?.invoke(newItem)
                    onAudioPickedAction = null
                    saveData()
                    renderUI()
                    showToast("已加入: $displayName")
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    processingDialog.dismiss()
                    showToast("處理失敗：${e.message}")
                    onAudioPickedAction = null
                }
            }
        }
    }

    object Colors {
        // String 常數保留給 createBg() 等接受字串的地方
        const val BG_DARK = "#0B0F19"
        const val BG_CARD = "#161E2E"
        const val BG_PANEL = "#111827"
        const val PRIMARY = "#6366F1"
        const val PRIMARY_DARK = "#4338CA"
        const val ACCENT = "#F59E0B"
        const val TEXT_MAIN = "#F3F4F6"
        const val TEXT_SUB = "#9CA3AF"
        const val DANGER = "#EF4444"
        // 預先解析的 Int，供 setTextColor() / setColor() 直接使用，避免每次 renderUI() 重複解析
        val BG_DARK_INT     = Color.parseColor(BG_DARK)
        val BG_CARD_INT     = Color.parseColor(BG_CARD)
        val BG_PANEL_INT    = Color.parseColor(BG_PANEL)
        val PRIMARY_INT     = Color.parseColor(PRIMARY)
        val PRIMARY_DARK_INT= Color.parseColor(PRIMARY_DARK)
        val ACCENT_INT      = Color.parseColor(ACCENT)
        val TEXT_MAIN_INT   = Color.parseColor(TEXT_MAIN)
        val TEXT_SUB_INT    = Color.parseColor(TEXT_SUB)
        val DANGER_INT      = Color.parseColor(DANGER)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("SpotlightData_V14", Context.MODE_PRIVATE)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        // 確保 audio 資料夾存在
        File(filesDir, "audio").mkdirs()

        loadData()


        rootContainer = FrameLayout(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#111827"), Color.parseColor("#000000"))
            )
        }

        backgroundLogoView = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                gravity = Gravity.CENTER
            }
            logoResId = resources.getIdentifier("logo", "drawable", packageName)  // 快取，後續 render 直接用
            if (logoResId != 0) {
                setImageResource(logoResId)
            } else {
                setImageResource(android.R.drawable.ic_media_play)
                setColorFilter(Color.GRAY)
            }


            alpha = 0.15f

        }

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        setContentView(rootContainer)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isSidebarOpen) { closeSidebar(); return }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()  // 交還系統預設行為（離開 App）
            }
        })

        val isActivated = prefs.getBoolean(PREF_IS_ACTIVATED, false)

        if (isActivated) {
            renderUI() // 已驗證，正常進入
            checkForUpdate()
        } else {
            renderActivationUI() // 未驗證，顯示輸入序號畫面
        }
        // --- 修改結束 ---
    }

    // ──────────────────────
    // 高效能匯出 (Store Mode + ProgressDialog)
    // ──────────────────────
    private fun exportFullZip(uri: Uri) {
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            progress = 0
            setPadding(50, 20, 50, 0)
            progressTintList = ColorStateList.valueOf(Colors.ACCENT_INT)
        }
        val progressText = TextView(this).apply {
            text = "準備中..."
            gravity = Gravity.CENTER
            setTextColor(Color.GRAY)
            setPadding(0, 10, 0, 40)
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this.context).apply {
                text = "正在打包母檔 (含音樂)"
                textSize = 18f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(0, 50, 0, 30)
                typeface = Typeface.DEFAULT_BOLD
            })
            addView(progressBar)
            addView(progressText)
        }

        val dialog = AlertDialog.Builder(this)
            .setView(layout)
            .setCancelable(false)
            .create()
        dialog.window?.setBackgroundDrawable(createDialogBg())
        dialog.show()

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val audioDir = File(filesDir, "audio")
                val allFiles = if (audioDir.exists()) audioDir.listFiles() else null
                val totalFilesCount = (allFiles?.size ?: 0) + 1 // +1 是 scripts.json
                var processedCount = 0

                contentResolver.openOutputStream(uri)?.use { outputStream ->
                    val bufferedOut = BufferedOutputStream(outputStream)
                    ZipOutputStream(bufferedOut).use { zipOut ->
                        // 關鍵：Level 0 不壓縮，極速打包
                        zipOut.setLevel(0)

                        // A. 寫入 scripts.json
                        val jsonStr = gson.toJson(scripts)
                        zipOut.putNextEntry(ZipEntry("scripts.json"))
                        zipOut.write(jsonStr.toByteArray())
                        zipOut.closeEntry()

                        processedCount++
                        withContext(Dispatchers.Main) {
                            progressBar.progress = (processedCount * 100 / totalFilesCount)
                            progressText.text = "正在寫入資料庫..."
                        }

                        // B. 寫入音訊
                        allFiles?.forEach { file ->
                            zipOut.putNextEntry(ZipEntry("audio/${file.name}"))
                            file.inputStream().use { input ->
                                input.copyTo(zipOut)
                            }
                            zipOut.closeEntry()

                            processedCount++
                            // 降低 UI 刷新頻率
                            if (processedCount % 5 == 0 || processedCount == totalFilesCount) {
                                withContext(Dispatchers.Main) {
                                    val percent = (processedCount * 100 / totalFilesCount)
                                    progressBar.progress = percent
                                    progressText.text = "已打包 $processedCount / $totalFilesCount 首歌"
                                }
                            }
                        }
                    }
                }

                withContext(Dispatchers.Main) {
                    dialog.dismiss()
                    showToast("✅ 匯出完成！\n共打包 ${processedCount} 個檔案")
                }

            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    dialog.dismiss()
                    if (e.message?.contains("ENOSPC") == true) {
                        showToast("❌ 匯出失敗：手機儲存空間不足")
                    } else {
                        showToast("❌ 匯出失敗：${e.message}")
                    }
                }
            }
        }
    }

    // ──────────────────────
    // 安全匯入 (背景解壓 + 自動路徑修復)
    // ──────────────────────
    private fun importFullZip(uri: Uri) {
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            setPadding(50, 20, 50, 0)
            progressTintList = ColorStateList.valueOf(Colors.PRIMARY_INT)
        }
        val progressText = TextView(this).apply {
            text = "正在分析檔案..."
            gravity = Gravity.CENTER
            setTextColor(Color.GRAY)
            setPadding(0, 10, 0, 40)
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this.context).apply {
                text = "正在匯入還原"
                textSize = 18f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(0, 50, 0, 30)
                typeface = Typeface.DEFAULT_BOLD
            })
            addView(progressBar)
            addView(progressText)
        }

        val dialog = AlertDialog.Builder(this)
            .setView(layout)
            .setCancelable(false)
            .create()
        dialog.window?.setBackgroundDrawable(createDialogBg())
        dialog.show()

        lifecycleScope.launch(Dispatchers.IO) {
            val tempZip = File(cacheDir, "import_temp.zip")
            try {
                // A. 複製到 Cache
                withContext(Dispatchers.Main) { progressText.text = "正在讀取備份檔..." }
                contentResolver.openInputStream(uri)?.use { input ->
                    tempZip.outputStream().use { output -> input.copyTo(output) }
                }

                // B. 解壓縮
                withContext(Dispatchers.Main) {
                    progressText.text = "正在解壓縮音訊..."
                    progressBar.isIndeterminate = false
                    progressBar.max = 100
                }

                var count = 0
                ZipInputStream(tempZip.inputStream().buffered()).use { zipIn ->
                    var entry: ZipEntry?
                    while (zipIn.nextEntry.also { entry = it } != null) {
                        val entryName = entry!!.name
                        val targetFile = when {
                            entryName == "scripts.json" -> File(filesDir, "scripts.json")
                            entryName.startsWith("audio/") -> {
                                // 只取純檔名，防止 ZIP 條目含 "../" 逃出目錄
                                val name = File(entryName.removePrefix("audio/")).name
                                val dir = File(filesDir, "audio").apply { mkdirs() }
                                if (name.isNotEmpty()) File(dir, name) else null
                            }
                            else -> null
                        }

                        targetFile?.let { file ->
                            file.outputStream().buffered().use { out ->
                                zipIn.copyTo(out)
                            }
                        }
                        zipIn.closeEntry()
                        count++

                        if (count % 10 == 0) {
                            withContext(Dispatchers.Main) {
                                progressText.text = "已處理 $count 個檔案..."
                                progressBar.progress = (count % 100)
                            }
                        }
                    }
                }

                // C. 讀取並修復路徑 (Fix Paths)
                withContext(Dispatchers.Main) { progressText.text = "正在重建資料庫..." }

                val scriptsFile = File(filesDir, "scripts.json")
                if (scriptsFile.exists()) {
                    val jsonStr = scriptsFile.readText()
                    val importedScripts = gson.fromJson<MutableList<Script>>(jsonStr, object : TypeToken<MutableList<Script>>() {}.type)

                    if (importedScripts != null) {
                        // 核心邏輯：將舊路徑指針修正為新手機路徑
                        importedScripts.forEach { script ->
                            script.welcomeMusic?.let { fixAudioPath(it) }
                            script.scenes.forEach { scene ->
                                scene.bgmList.forEach { fixAudioPath(it) }
                                scene.sfxList.forEach { fixAudioPath(it) }
                            }
                        }
                        // scripts 必須在 main thread 修改，避免 UI 同時讀取造成 ConcurrentModificationException
                        withContext(Dispatchers.Main) {
                            scripts.clear()
                            scripts.addAll(importedScripts)
                            saveData()
                            cleanupOrphanAudioFiles()
                            filterScripts()
                            renderUI()
                            dialog.dismiss()
                            showToast("✅ 還原成功！\n共還原 $count 個檔案")
                        }
                        return@launch
                    }
                }

                withContext(Dispatchers.Main) {
                    dialog.dismiss()
                    showToast("❌ 匯入失敗：找不到有效的劇本資料")
                }

            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    dialog.dismiss()
                    showToast("❌ 匯入失敗：${e.message}")
                }
            } finally {
                if (tempZip.exists()) tempZip.delete()
            }
        }
    }

    private fun fixAudioPath(item: AudioItem) {
        val uriStr = item.uriString
        if (uriStr.isNullOrEmpty()) return
        try {
            // 從舊 URI 解析檔名
            val oldUri = Uri.parse(uriStr)
            val filename = oldUri.lastPathSegment ?: return
            // 建立新手機的路徑
            val newFile = File(File(filesDir, "audio"), filename)
            // 更新
            item.uriString = Uri.fromFile(newFile).toString()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // --- 這裡往下就是你原本習慣的 UI 與邏輯代碼 ---

    override fun onStart() {
        super.onStart()
        val sessionToken = SessionToken(this, ComponentName(this, SimpleMusicService::class.java))
        val controllerFuture = MediaController.Builder(this, sessionToken).buildAsync()
        controllerFuture.addListener({
            mediaController = controllerFuture.get()


            mediaController?.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    this@MainActivity.isPlaying = isPlaying
                    if (isPlaying) startProgressUpdater() else stopProgressUpdater()
                    // 只更新播放/暫停按鈕圖示，不整個重建 UI（對老舊手機影響最大）
                    val showPause = isPlaying && when {
                        viewingSceneIndex >= 0 -> isPlayingMatch(viewingScript?.id ?: "", viewingSceneIndex)
                        else -> playingSceneIndex == -1 && playingScriptId == viewingScript?.id && !isPlayingOpening
                    }
                    playPauseButton?.setImageResource(
                        if (showPause) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
                    )
                    // LIST 頁 mini player 不含播放狀態資訊，isPlaying 改變時不需要重建
                }
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (currentView == "DASHBOARD") updateProgressUI()

                    // 切歌 loading 修正：等播放器真正 Ready 後再 fadeIn，消除 buffering 期間的靜音空白
                    if (playbackState == Player.STATE_READY && pendingFadeIn) {
                        pendingFadeIn = false
                        fadeIn()
                    }

                    if (isPlayingOpening && playbackState == Player.STATE_ENDED) {
                        isPlayingOpening = false
                        viewingSceneIndex = 0

                        blockingDialog?.dismiss()
                        blockingDialog = null

                        runOnUiThread {
                            renderUI()
                            val script = viewingScript
                            if (script != null && script.scenes.isNotEmpty() && script.scenes[0].bgmList.isNotEmpty()) {
                                playMusic(script.id, 0, 0)
                                showToast("演出開始：第一幕")
                            } else {
                                showToast("演出開始 (第一幕無音樂)")
                            }
                        }
                    } else if (!isPlayingOpening && playbackState == Player.STATE_ENDED) {
                    // else if 避免開場曲結束時同一個 STATE_ENDED 同時觸發兩個分支

                        // 注意：REPEAT_MODE_ONE 的歌由 ExoPlayer 自動循環，正常不會觸發 STATE_ENDED
                        // 手動 seekTo(0)+play() 已移除——切歌時的誤觸會造成新歌死循環

                        // 延遲執行，讓播放器喘口氣
                        handler.postDelayed({
                            // 🛡️ 保護 1：如果 App 已經關閉或銷毀，就不要執行，防止閃退
                            if (isFinishing || isDestroyed) return@postDelayed

                            try {
                                // 🛡️ 保護 2：用 try-catch 包裹所有邏輯
                                if (playingScriptId != null && playingSceneIndex != -1 && playingBgmIndex != -1) {

                                    val script = scripts.find { it.id == playingScriptId }
                                    val scene = script?.scenes?.getOrNull(playingSceneIndex)
                                    val finishedSong = scene?.bgmList?.getOrNull(playingBgmIndex)

                                    if (finishedSong?.autoNext == true) {

                                        if (playingBgmIndex < (scene.bgmList.size - 1)) {
                                            // 切換下一首
                                            playMusic(
                                                playingScriptId!!,
                                                playingSceneIndex,
                                                playingBgmIndex + 1
                                            )
                                            // Optional: showToast("自動播放下一首")
                                        } else {
                                            // 切換下一幕（從播放中的幕次往下推，而不是從 viewingSceneIndex）
                                            goNextScene(script!!, playingSceneIndex)
                                            showToast("本幕結束，切換至下一幕")
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                e.printStackTrace()
                                // 這裡可以選擇不跳 Toast，以免干擾體驗，但至少不會閃退
                                println("AutoSwitch Error: ${e.message}")
                            }
                        }, 500)
                    }
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    if (currentView == "DASHBOARD") refreshTrackSelection()
                }
            })
            if (mediaController?.isPlaying == true) {
                isPlaying = true
                startProgressUpdater()
            }
        }, MoreExecutors.directExecutor())
    }

    override fun onStop() {
        super.onStop()
        stopProgressUpdater()
        mediaController?.release()
        mediaController = null
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        volumeAnimator?.cancel()
        blockingDialog?.dismiss()
        blockingDialog = null
        val player = activeSfxPlayer
        activeSfxPlayer = null
        try { if (player?.isPlaying == true) player.stop(); player?.release() } catch (_: Exception) {}
        stopTransferServer()
    }

    private fun getCurrentBgmItem(): AudioItem? {
        if (isPlayingOpening) return globalOpeningSong
        if (playingSceneIndex == -1 && playingScriptId != null) {
            return scripts.find { it.id == playingScriptId }?.welcomeMusic
        }
        if (playingScriptId == null) return null
        val script = scripts.find { it.id == playingScriptId } ?: return null
        val scene = script.scenes.getOrNull(playingSceneIndex) ?: return null
        return scene.bgmList.getOrNull(playingBgmIndex)
    }



    private fun startProgressUpdater() {
        stopProgressUpdater()
        updateProgressRunnable = object : Runnable {
            override fun run() {
                updateProgressUI()
                handler.postDelayed(this, 500)
            }
        }
        handler.post(updateProgressRunnable!!)
    }

    private fun stopProgressUpdater() {
        updateProgressRunnable?.let { handler.removeCallbacks(it) }
        updateProgressRunnable = null
    }

    private fun updateProgressUI() {
        if (isDraggingSeekBar || currentView != "DASHBOARD") return
        mediaController?.let { player ->
            var total = player.duration
            if (total == C.TIME_UNSET) total = 0L

            val suppressing = System.currentTimeMillis() < seekSuppressUntil
            val current = if (suppressing && pendingSeekMs >= 0) {
                // Suppress 期間：釘住目標位置，讓 seekbar 不跳回舊位置
                pendingSeekMs
            } else {
                pendingSeekMs = -1L   // Suppress 結束，恢復正常
                player.currentPosition
            }

            if (total > 0) {
                progressSeekBar?.max = total.toInt()
                progressSeekBar?.progress = current.toInt()
            }
            timeTextView?.text = "${formatTime(current)} / ${formatTime(total)}"
        }
    }

    private fun formatTime(ms: Long): String {
        if (ms <= 0) return "00:00"
        val minutes = TimeUnit.MILLISECONDS.toMinutes(ms)
        val seconds = TimeUnit.MILLISECONDS.toSeconds(ms) % 60
        return String.format("%02d:%02d", minutes, seconds)
    }



    private fun saveData() {
        val editor = prefs.edit()
            .putString("scripts_data", gson.toJson(scripts))
            .putFloat("bgm_volume", bgmVolume)
        if (globalOpeningSong != null)
            editor.putString("global_opening_song", gson.toJson(globalOpeningSong))
        else
            editor.remove("global_opening_song")
        editor.apply()
    }

    private fun loadData() {
        bgmVolume = prefs.getFloat("bgm_volume", 1.0f)
        val json = prefs.getString("scripts_data", null)
        if (json != null) {
            try {
                scripts = gson.fromJson(json, object : TypeToken<MutableList<Script>>() {}.type)
            } catch (e: Exception) { scripts = mutableListOf() }
        }
        if (scripts.isEmpty()) {
            scripts.add(Script(name = "範例劇本", description = "歡迎使用", scenes = mutableListOf(
                Scene(title = "第一幕：開場", bgmList = mutableListOf(), sfxList = mutableListOf())
            )))
            saveData()
        }

        val globalJson = prefs.getString("global_opening_song", null)
        if (globalJson != null) {
            try {
                globalOpeningSong = gson.fromJson(globalJson, AudioItem::class.java)
            } catch (e: Exception) {}
        }

        filterScripts()
    }

    private fun filterScripts() {
        filteredScripts = if (searchKeyword.isEmpty()) scripts.toMutableList()
        else scripts.filter { it.name.contains(searchKeyword, true) }.toMutableList()
    }

    /** 收集所有 Script 中實際被引用的音檔路徑（在 main thread 呼叫） */
    private fun collectReferencedAudioPaths(): Set<String> {
        val paths = mutableSetOf<String>()
        fun ref(item: AudioItem?) {
            item?.uriString?.let { Uri.parse(it).path }?.let { paths.add(it) }
        }
        ref(globalOpeningSong)
        scripts.forEach { script ->
            ref(script.welcomeMusic)
            script.scenes.forEach { scene ->
                scene.bgmList.forEach { ref(it) }
                scene.sfxList.forEach { ref(it) }
            }
        }
        return paths
    }

    /** 刪除 filesDir/audio/ 中不再被任何 Script 引用的孤兒音檔（在 main thread 呼叫，IO 在背景執行） */
    private fun cleanupOrphanAudioFiles() {
        val referencedPaths = collectReferencedAudioPaths()  // main thread snapshot
        lifecycleScope.launch(Dispatchers.IO) {
            val audioDir = File(filesDir, "audio")
            audioDir.listFiles()?.forEach { file ->
                if (file.absolutePath !in referencedPaths) file.delete()
            }
        }
    }
    // ──────────────────────
    // 無線傳輸
    // ──────────────────────

    private fun generateQrBitmap(content: String, sizePx: Int): Bitmap {
        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        for (x in 0 until sizePx) {
            for (y in 0 until sizePx) {
                bmp.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
        return bmp
    }

    private fun getLocalIpAddress(): String? = getLocalIpCandidates().firstOrNull()

    /** 所有可能讓同網段手機連進來的 IPv4（WiFi / 熱點優先，排除行動數據、VPN） */
    private fun getLocalIpCandidates(): List<String> {
        return try {
            fun rank(name: String) = when {
                name.startsWith("wlan") || name.startsWith("swlan") ||
                    name.startsWith("ap") || name.startsWith("softap") -> 0
                name.startsWith("eth") || name.startsWith("rndis") || name.startsWith("usb") -> 1
                name.startsWith("rmnet") || name.startsWith("ccmni") ||
                    name.startsWith("tun") || name.startsWith("dummy") || name.startsWith("p2p") -> 3
                else -> 2
            }
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && rank(it.name) < 3 }
                .sortedBy { rank(it.name) }
                .flatMap { it.inetAddresses.toList() }
                .filter { it is Inet4Address && it.isSiteLocalAddress }
                .mapNotNull { it.hostAddress }
                .distinct()
        } catch (_: Exception) { emptyList() }
    }

    private fun collectAudioPathsForScripts(selectedScripts: List<Script>): Set<String> {
        val paths = mutableSetOf<String>()
        fun ref(item: AudioItem?) {
            item?.uriString?.let { Uri.parse(it).path }?.let { paths.add(it) }
        }
        selectedScripts.forEach { script ->
            ref(script.welcomeMusic)
            script.scenes.forEach { scene ->
                scene.bgmList.forEach { ref(it) }
                scene.sfxList.forEach { ref(it) }
            }
        }
        return paths
    }

    private fun buildSelectedScriptsZip(selectedScripts: List<Script>): File {
        val zipFile = File(cacheDir, "transfer_out.zip")
        val audioPaths = collectAudioPathsForScripts(selectedScripts)
        ZipOutputStream(zipFile.outputStream().buffered()).use { zipOut ->
            zipOut.setLevel(0)
            val jsonStr = gson.toJson(selectedScripts)
            zipOut.putNextEntry(ZipEntry("scripts.json"))
            zipOut.write(jsonStr.toByteArray())
            zipOut.closeEntry()
            audioPaths.forEach { path ->
                val file = File(path)
                if (file.exists()) {
                    zipOut.putNextEntry(ZipEntry("audio/${file.name}"))
                    file.inputStream().use { it.copyTo(zipOut) }
                    zipOut.closeEntry()
                }
            }
        }
        return zipFile
    }

    private fun startZipServer(zipFile: File): Int {
        transferServerSocket?.close()
        val ss = ServerSocket(0).also { transferServerSocket = it }
        val port = ss.localPort
        Thread {
            try {
                while (!ss.isClosed) {
                    val client = ss.accept()
                    Thread {
                        try {
                            client.use {
                                val reader = client.getInputStream().bufferedReader()
                                while (reader.readLine()?.isNotEmpty() == true) {}
                                val out = client.getOutputStream().buffered()
                                val len = zipFile.length()
                                out.write("HTTP/1.1 200 OK\r\nContent-Type: application/zip\r\nContent-Disposition: attachment; filename=\"transfer.zip\"\r\nContent-Length: $len\r\nConnection: close\r\n\r\n".toByteArray())
                                zipFile.inputStream().buffered().use { it.copyTo(out) }
                                out.flush()
                            }
                        } catch (_: Exception) {}
                    }.start()
                }
            } catch (_: Exception) {}
        }.start()
        return port
    }

    private fun stopTransferServer() {
        transferServerSocket?.close()
        transferServerSocket = null
        File(cacheDir, "transfer_out.zip").delete()
    }

    private fun showWifiSendDialog(preselectedScript: Script? = null) {
        val selectedIds = mutableSetOf<String>()
        preselectedScript?.let { selectedIds.add(it.id) }

        val dialog = AlertDialog.Builder(this).create()
        dialog.window?.setBackgroundDrawable(createDialogBg())

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 50, 40, 40)

            addView(TextView(context).apply {
                text = "選擇要傳送的劇本"
                textSize = 20f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 30)
            })

            val scroll = ScrollView(context).apply {
                layoutParams = LinearLayout.LayoutParams(-1, 800)
            }
            val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            scripts.forEach { script ->
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(10, 18, 10, 18)
                    gravity = Gravity.CENTER_VERTICAL
                }
                val cb = CheckBox(context).apply {
                    isChecked = script.id in selectedIds
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) selectedIds.add(script.id) else selectedIds.remove(script.id)
                    }
                }
                val nameView = TextView(context).apply {
                    text = script.name
                    textSize = 16f
                    setTextColor(Color.WHITE)
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = 16 }
                    setOnClickListener { cb.isChecked = !cb.isChecked }
                }
                row.addView(cb)
                row.addView(nameView)
                list.addView(row)
            }
            scroll.addView(list)
            addView(scroll)

            addView(TextView(context).apply {
                text = "開始傳送"
                textSize = 18f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = createBg("#10B981", 20f)
                setPadding(0, 35, 0, 35)
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = 30 }
                setOnClickListener {
                    val selected = scripts.filter { it.id in selectedIds }
                    if (selected.isEmpty()) { showToast("請至少選擇一個劇本"); return@setOnClickListener }
                    dialog.dismiss()
                    doStartSendServer(selected)
                }
            })
        }
        dialog.setView(container)
        dialog.show()
    }

    private fun doStartSendServer(selectedScripts: List<Script>) {
        val progressText = TextView(this).apply {
            text = "正在打包..."
            gravity = Gravity.CENTER
            setTextColor(Color.GRAY)
            setPadding(0, 20, 0, 40)
        }
        val loadingDialog = AlertDialog.Builder(this)
            .setView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(60, 60, 60, 40)
                addView(ProgressBar(context).apply {
                    isIndeterminate = true
                    progressTintList = ColorStateList.valueOf(Colors.ACCENT_INT)
                })
                addView(progressText)
            })
            .setCancelable(false)
            .create()
        loadingDialog.window?.setBackgroundDrawable(createDialogBg())
        loadingDialog.show()

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val zipFile = buildSelectedScriptsZip(selectedScripts)
                val port = startZipServer(zipFile)
                val ips = getLocalIpCandidates()
                val ip = ips.firstOrNull()
                withContext(Dispatchers.Main) {
                    loadingDialog.dismiss()
                    if (ip == null) {
                        stopTransferServer()
                        showToast("❌ 無法取得 WiFi IP，請確認已連上 WiFi 或開啟熱點")
                        return@withContext
                    }
                    showTransferServerDialog(ips, port, selectedScripts.size, zipFile.length())
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    loadingDialog.dismiss()
                    showToast("❌ 打包失敗：${e.message}")
                }
            }
        }
    }

    /** POST JSON，回傳 (HTTP 狀態碼, 解析後的 JSON 物件；非 JSON 則為 null) */
    private fun postJson(url: String, body: Map<String, Any?>): Pair<Int, com.google.gson.JsonObject?> {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.connectTimeout = 15000
            conn.readTimeout = 30000
            conn.outputStream.use { it.write(Gson().toJson(body).toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText() ?: ""
            val obj = try {
                com.google.gson.JsonParser.parseString(text).takeIf { it.isJsonObject }?.asJsonObject
            } catch (_: Exception) { null }
            return code to obj
        } finally {
            conn.disconnect()
        }
    }

    private fun showTransferServerDialog(ips: List<String>, port: Int, scriptCount: Int, zipSize: Long) {
        val address = "${ips.first()}:$port"
        // QR 內含所有候選位址，接收端逐一嘗試
        val qrContent = ips.joinToString(",") { "$it:$port" }
        val sizeMB = String.format("%.1f", zipSize / 1024f / 1024f)

        val dialog = AlertDialog.Builder(this).create()
        dialog.window?.setBackgroundDrawable(createDialogBg())
        dialog.setCancelable(false)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 50, 40, 40)

            addView(TextView(context).apply {
                text = "傳送端已就緒"
                textSize = 20f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            })
            addView(TextView(context).apply {
                text = "$scriptCount 個劇本・$sizeMB MB"
                textSize = 14f
                setTextColor(Color.GRAY)
                gravity = Gravity.CENTER
                setPadding(0, 8, 0, 40)
            })
            addView(ImageView(context).apply {
                setImageBitmap(generateQrBitmap(qrContent, 400))
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = createBg("#FFFFFF", 16f)
                setPadding(24, 24, 24, 24)
                layoutParams = LinearLayout.LayoutParams(520, 520).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = 8
                    bottomMargin = 24
                }
            })
            addView(TextView(context).apply {
                text = "或手動輸入："
                setTextColor(Color.GRAY)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 12)
            })
            addView(TextView(context).apply {
                text = address
                textSize = 22f
                setTextColor(Colors.ACCENT_INT)
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
                setPadding(20, 24, 20, 24)
                background = createBg(Colors.BG_PANEL, 12f)
                setOnClickListener {
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("ip", address))
                    showToast("已複製")
                }
            })
            addView(TextView(context).apply {
                text = "（點擊可複製）"
                textSize = 12f
                setTextColor(Color.GRAY)
                gravity = Gravity.CENTER
                setPadding(0, 8, 0, 40)
            })
            addView(TextView(context).apply {
                text = "等待接收中..."
                textSize = 14f
                setTextColor(Color.GRAY)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 40)
            })
            addView(TextView(context).apply {
                text = "關閉傳送"
                textSize = 16f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = createBg(Colors.DANGER, 20f)
                setPadding(0, 25, 0, 25)
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                setOnClickListener {
                    stopTransferServer()
                    dialog.dismiss()
                }
            })
        }
        dialog.setView(container)
        dialog.setOnDismissListener { stopTransferServer() }
        dialog.show()
    }

    private fun showWifiReceiveDialog() {
        val dialog = AlertDialog.Builder(this).create()
        dialog.window?.setBackgroundDrawable(createDialogBg())

        val ipInput = EditText(this).apply {
            hint = "例：192.168.1.5:54321"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            background = createBg(Colors.BG_PANEL, 12f)
            setPadding(30, 25, 30, 25)
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 50, 40, 40)

            addView(TextView(context).apply {
                text = "無線接收劇本"
                textSize = 20f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 10)
            })
            addView(TextView(context).apply {
                text = "輸入 B 手機顯示的位址"
                textSize = 14f
                setTextColor(Color.GRAY)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 30)
            })
            addView(ipInput)
            addView(TextView(context).apply {
                text = "掃描 QR Code"
                textSize = 18f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = createBg("#0EA5E9", 20f)
                setPadding(0, 35, 0, 35)
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = 30 }
                setOnClickListener {
                    dialog.dismiss()
                    qrScanLauncher.launch(ScanOptions().apply {
                        setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                        setPrompt("掃描 B 手機上的 QR Code")
                        setBeepEnabled(false)
                        setOrientationLocked(false)
                    })
                }
            })
            addView(TextView(context).apply {
                text = "開始接收"
                textSize = 18f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = createBg(Colors.PRIMARY, 20f)
                setPadding(0, 35, 0, 35)
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = 16 }
                setOnClickListener {
                    val input = ipInput.text.toString().trim()
                    if (!input.contains(":")) { showToast("格式錯誤，請輸入 IP:Port"); return@setOnClickListener }
                    dialog.dismiss()
                    downloadAndMergeFromServer(input)
                }
            })
        }
        dialog.setView(container)
        dialog.show()
    }

    // ──────────────────────────────────────────────
    // 線上音樂庫
    // ──────────────────────────────────────────────

    private fun showPublishScriptDialog(script: Script) {
        val totalAudio = script.scenes.sumOf { it.bgmList.size + it.sfxList.size }
        val validAudio = script.scenes.sumOf { sc ->
            (sc.bgmList + sc.sfxList).count { isAudioFileValid(it) }
        }
        val missingCount = totalAudio - validAudio

        val msg = buildString {
            append("將「${script.name}」發布到線上音樂庫\n\n")
            append("• ${script.scenes.size} 個幕次\n")
            append("• $totalAudio 首音檔")
            if (missingCount > 0) append("（⚠ $missingCount 首檔案遺失，將跳過）")
            append("\n\n發布後其他裝置可從線上下載此劇本。")
        }

        showCustomDialog(
            "☁ 發布到雲端",
            TextView(this).apply { text = msg; setTextColor(Color.GRAY); textSize = 14f; setPadding(0, 20, 0, 0) },
            "確認發布",
            { publishScript(script) }
        )
    }

    private fun publishScript(script: Script) {
        val progressDialog = AlertDialog.Builder(this).create()
        progressDialog.window?.setBackgroundDrawable(createDialogBg())
        progressDialog.setCancelable(false)
        val progressText = TextView(this).apply {
            text = "準備發布..."
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(60, 60, 60, 60)
        }
        progressDialog.setView(progressText)
        progressDialog.show()

        val publishUrl = CLOUD_CATALOG_URL.replace("/catalog", "/publish")
        val uploadUrlApi      = CLOUD_CATALOG_URL.replace("/catalog", "/upload-url")
        val uploadCompleteApi = CLOUD_CATALOG_URL.replace("/catalog", "/upload-complete")

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                // 收集所有有效音檔（去重，同一檔案只上傳一次）
                val allItems = script.scenes.flatMap { sc ->
                    (sc.bgmList + sc.sfxList).filter { isAudioFileValid(it) }
                }.distinctBy { it.uriString }

                val total = allItems.size
                // 音檔路徑 uriString → cloud song_id（同一檔案在多個場景共用同一個 id）
                val cloudIdMap = mutableMapOf<String, String>()
                val failedUploads = mutableListOf<String>()

                allItems.forEachIndexed { idx, item ->
                    withContext(Dispatchers.Main) {
                        progressText.text = "上傳音檔 (${idx + 1}/$total)\n${item.name}"
                    }

                    val file = File(Uri.parse(item.uriString).path ?: return@forEachIndexed)
                    if (!file.exists()) return@forEachIndexed

                    val ext = file.extension.ifEmpty { "mp3" }
                    val mimeType = when (ext.lowercase()) {
                        "mp3" -> "audio/mpeg"
                        "m4a", "aac" -> "audio/mp4"
                        "ogg" -> "audio/ogg"
                        "wav" -> "audio/wav"
                        else -> "audio/mpeg"
                    }

                    // 三段式直傳：申請預簽名網址 → PUT 到雲端儲存（不經 Vercel，無 4.5MB 限制）→ 完成登記
                    try {
                        val fileSize = file.length()
                        if (fileSize > 50L * 1024 * 1024) {
                            throw Exception("檔案太大（%.1f MB，上限 50 MB）".format(fileSize / 1048576.0))
                        }

                        // Step 1：申請上傳許可
                        val (c1, ticket) = postJson(uploadUrlApi, mapOf(
                            "name" to item.name, "contentType" to mimeType, "size" to fileSize
                        ))
                        if (ticket?.get("success")?.asBoolean != true) {
                            throw Exception(ticket?.get("message")?.asString ?: "申請上傳失敗（HTTP $c1）")
                        }
                        val signedUrl = ticket.get("uploadUrl")?.asString ?: throw Exception("伺服器沒有回傳上傳網址")
                        val uploadId = ticket.get("uploadId")?.asString ?: throw Exception("伺服器沒有回傳 uploadId")

                        // Step 2：直接 PUT 檔案（串流送出，不整檔載入記憶體）
                        val put = URL(signedUrl).openConnection() as HttpURLConnection
                        put.requestMethod = ticket.get("method")?.asString ?: "PUT"
                        put.doOutput = true
                        put.connectTimeout = 30000
                        put.readTimeout = 120000
                        put.setFixedLengthStreamingMode(fileSize)
                        val headers = ticket.getAsJsonObject("headers")
                        if (headers != null) {
                            headers.entrySet().forEach { (k, v) -> put.setRequestProperty(k, v.asString) }
                        } else {
                            put.setRequestProperty("Content-Type", mimeType)
                        }
                        put.outputStream.use { out ->
                            file.inputStream().use { input ->
                                val buf = ByteArray(64 * 1024)
                                var sent = 0L
                                var lastPct = -1
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    sent += n
                                    val pct = (sent * 100 / fileSize).toInt()
                                    if (pct != lastPct && pct % 5 == 0) {
                                        lastPct = pct
                                        withContext(Dispatchers.Main) {
                                            progressText.text = "上傳音檔 (${idx + 1}/$total) $pct%\n${item.name}"
                                        }
                                    }
                                }
                            }
                        }
                        val putCode = put.responseCode
                        if (putCode !in 200..299) {
                            val err = put.errorStream?.bufferedReader()?.readText()?.take(80) ?: ""
                            put.disconnect()
                            throw Exception("傳送檔案失敗（HTTP $putCode）$err")
                        }
                        put.disconnect()

                        // Step 3：完成登記，取得 song_id
                        val (c3, done) = postJson(uploadCompleteApi, mapOf("uploadId" to uploadId, "name" to item.name))
                        val cloudSongId = done?.takeIf { it.get("success")?.asBoolean == true }
                            ?.getAsJsonObject("item")?.get("id")?.asString
                            ?: throw Exception(done?.get("message")?.asString ?: "完成登記失敗（HTTP $c3）")
                        cloudIdMap[item.uriString ?: item.id] = cloudSongId
                    } catch (e: Exception) {
                        failedUploads.add("${item.name}：${e.message}")
                    }
                }

                if (failedUploads.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        progressDialog.dismiss()
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("發布失敗：${failedUploads.size} 個音檔上傳失敗")
                            .setMessage(failedUploads.joinToString("\n"))
                            .setPositiveButton("確定", null)
                            .show()
                    }
                    return@launch
                }

                withContext(Dispatchers.Main) { progressText.text = "發布劇本結構..." }

                // 建立 publish payload
                val scenesJson = script.scenes.mapIndexed { scIdx, sc ->
                    val bgm = sc.bgmList.mapIndexed { idx, item ->
                        val cloudId = cloudIdMap[item.uriString ?: item.id] ?: return@mapIndexed null
                        mapOf(
                            "song_id" to cloudId,
                            "auto_next" to item.autoNext,
                            "use_specific_volume" to item.useSpecificVolume,
                            "volume" to item.volume,
                            "song_order" to idx
                        )
                    }.filterNotNull()
                    val sfx = sc.sfxList.mapIndexed { idx, item ->
                        val cloudId = cloudIdMap[item.uriString ?: item.id] ?: return@mapIndexed null
                        mapOf(
                            "song_id" to cloudId,
                            "icon" to item.icon,
                            "song_order" to idx
                        )
                    }.filterNotNull()
                    mapOf("title" to sc.title, "description" to sc.description, "bgm" to bgm, "sfx" to sfx)
                }

                val payload = mapOf(
                    "id" to script.id,
                    "name" to script.name,
                    "description" to script.description,
                    "scenes" to scenesJson
                )
                val payloadJson = Gson().toJson(payload)

                val pubConn = URL(publishUrl).openConnection() as HttpURLConnection
                pubConn.requestMethod = "POST"
                pubConn.doOutput = true
                pubConn.setRequestProperty("Content-Type", "application/json")
                pubConn.connectTimeout = 15000
                pubConn.readTimeout = 15000
                pubConn.outputStream.bufferedWriter().use { it.write(payloadJson) }

                val pubCode = pubConn.responseCode
                val pubBody = if (pubCode in 200..299)
                    pubConn.inputStream.bufferedReader().readText()
                else
                    pubConn.errorStream?.bufferedReader()?.readText() ?: ""
                pubConn.disconnect()

                val pubElement = try {
                    com.google.gson.JsonParser.parseString(pubBody)
                } catch (e: Exception) {
                    null
                }
                val pubResult = pubElement?.takeIf { it.isJsonObject }?.asJsonObject
                withContext(Dispatchers.Main) {
                    progressDialog.dismiss()
                    if (pubResult?.get("success")?.asBoolean == true) {
                        showToast("✓ 發布成功：${script.name}")
                    } else if (pubResult != null) {
                        showToast("發布失敗：${pubResult.get("message")?.asString ?: "未知錯誤"}")
                    } else {
                        val preview = pubBody.take(200)
                        showToast("發布失敗（伺服器回應格式錯誤，HTTP $pubCode）：$preview")
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    progressDialog.dismiss()
                    showToast("發布失敗：${e.message}")
                }
            }
        }
    }

    private fun showOnlineLibraryDialog() {
        val dialog = AlertDialog.Builder(this).create()
        dialog.window?.setBackgroundDrawable(createDialogBg())

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(60, 60, 60, 60)
        }

        val title = TextView(this).apply {
            text = "☁ 線上音樂庫"
            textSize = 20f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        container.addView(title)
        container.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 30) })

        val statusText = TextView(this).apply {
            text = "正在載入劇本清單..."
            textSize = 14f
            setTextColor(Color.GRAY)
            gravity = Gravity.CENTER
        }
        container.addView(statusText)

        // 搜尋欄
        val searchInput = EditText(this).apply {
            hint = "🔍 搜尋劇本..."
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            background = createBg(Colors.BG_CARD, 30f)
            setPadding(40, 25, 40, 25)
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 20 }
            visibility = View.GONE
        }
        container.addView(searchInput)

        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scrollView = ScrollView(this).apply {
            addView(listContainer)
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        container.addView(scrollView)
        container.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 30) })

        val downloadBtn = TextView(this).apply {
            text = "下載選取的劇本"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = createBg("#6366F1", 20f)
            setPadding(0, 35, 0, 35)
            layoutParams = LinearLayout.LayoutParams(-1, -2)
            isEnabled = false
            alpha = 0.5f
        }

        val cancelBtn = TextView(this).apply {
            text = "關閉"
            textSize = 14f
            setTextColor(Color.GRAY)
            gravity = Gravity.CENTER
            setPadding(0, 20, 0, 0)
            setOnClickListener { dialog.dismiss() }
        }

        container.addView(downloadBtn)
        container.addView(cancelBtn)

        val scrollWrapper = ScrollView(this).apply { addView(container) }
        dialog.setView(scrollWrapper)
        dialog.show()

        // 抓取 catalog
        val selectedIds = mutableSetOf<String>()
        var cloudScripts: List<CloudScript> = emptyList()

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val conn = URL(CLOUD_CATALOG_URL).openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                val json = conn.inputStream.bufferedReader().readText()
                conn.disconnect()
                val response = Gson().fromJson(json, CloudCatalogResponse::class.java)
                cloudScripts = response.scripts

                withContext(Dispatchers.Main) {
                    if (cloudScripts.isEmpty()) {
                        statusText.text = "目前線上沒有劇本"
                        return@withContext
                    }

                    fun renderList(keyword: String) {
                        val filtered = if (keyword.isBlank()) cloudScripts
                            else cloudScripts.filter { it.name.contains(keyword, ignoreCase = true) }

                        listContainer.removeAllViews()
                        statusText.text = if (keyword.isBlank())
                            "選擇要下載的劇本（共 ${cloudScripts.size} 個）"
                        else
                            "搜尋結果：${filtered.size} / ${cloudScripts.size} 個"

                        if (filtered.isEmpty()) {
                            listContainer.addView(TextView(this@MainActivity).apply {
                                text = "找不到符合的劇本"
                                setTextColor(Color.GRAY)
                                gravity = Gravity.CENTER
                                setPadding(0, 40, 0, 40)
                            })
                            return
                        }

                        filtered.forEach { cs ->
                            val alreadyOwned = scripts.any { it.id == cs.id }
                            val row = LinearLayout(this@MainActivity).apply {
                                orientation = LinearLayout.HORIZONTAL
                                setPadding(0, 20, 0, 20)
                                gravity = Gravity.CENTER_VERTICAL
                            }
                            val cb = CheckBox(this@MainActivity).apply {
                                isChecked = selectedIds.contains(cs.id)
                                buttonTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#6366F1"))
                                setOnCheckedChangeListener { _, checked ->
                                    if (checked) selectedIds.add(cs.id) else selectedIds.remove(cs.id)
                                    downloadBtn.isEnabled = selectedIds.isNotEmpty()
                                    downloadBtn.alpha = if (selectedIds.isNotEmpty()) 1f else 0.5f
                                }
                            }
                            val info = LinearLayout(this@MainActivity).apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                                setPadding(20, 0, 0, 0)
                            }
                            info.addView(TextView(this@MainActivity).apply {
                                text = cs.name
                                textSize = 15f
                                setTextColor(if (alreadyOwned) Color.parseColor("#6366F1") else Color.WHITE)
                                typeface = Typeface.DEFAULT_BOLD
                            })
                            info.addView(TextView(this@MainActivity).apply {
                                val total = cs.scenes.sumOf { it.bgm.size + it.sfx.size }
                                text = "${cs.scenes.size} 幕 · $total 首音檔${if (alreadyOwned) "（已擁有，下載將覆蓋）" else ""}"
                                textSize = 12f
                                setTextColor(Color.GRAY)
                            })
                            row.addView(cb)
                            row.addView(info)
                            listContainer.addView(row)
                            listContainer.addView(View(this@MainActivity).apply {
                                layoutParams = LinearLayout.LayoutParams(-1, 1)
                                setBackgroundColor(Color.parseColor("#1F2937"))
                            })
                        }
                    }

                    // 顯示搜尋欄，初始渲染
                    searchInput.visibility = View.VISIBLE
                    renderList("")

                    searchInput.addTextChangedListener(object : android.text.TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                        override fun afterTextChanged(s: android.text.Editable?) {
                            renderList(s?.toString() ?: "")
                        }
                    })

                    downloadBtn.setOnClickListener {
                        val toDownload = cloudScripts.filter { selectedIds.contains(it.id) }
                        if (toDownload.isEmpty()) return@setOnClickListener
                        dialog.dismiss()
                        downloadCloudScripts(toDownload)
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    statusText.text = "載入失敗：${e.message}"
                }
            }
        }
    }

    private fun downloadCloudScripts(cloudScripts: List<CloudScript>) {
        val progressDialog = AlertDialog.Builder(this).create()
        progressDialog.window?.setBackgroundDrawable(createDialogBg())
        progressDialog.setCancelable(false)

        val progressText = TextView(this).apply {
            text = "準備下載..."
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(60, 60, 60, 60)
        }
        progressDialog.setView(progressText)
        progressDialog.show()

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                // 計算總音檔數
                val allItems = cloudScripts.flatMap { cs ->
                    cs.scenes.flatMap { sc -> sc.bgm.map { it.url to it.name } + sc.sfx.map { it.url to it.name } }
                }
                var downloaded = 0

                // song_id → local file path cache（同一首歌只下載一次）
                val downloadedPaths = mutableMapOf<String, String>()

                fun getOrDownload(songId: String, url: String, ext: String): String? {
                    downloadedPaths[songId]?.let { return it }
                    return try {
                        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
                        val filename = "audio_${timestamp}_${(Math.random() * 999).toInt().toString().padStart(3, '0')}.$ext"
                        val destFile = File(filesDir, "audio/$filename")
                        destFile.parentFile?.mkdirs()

                        val conn = URL(url).openConnection() as HttpURLConnection
                        conn.connectTimeout = 15000
                        conn.readTimeout = 30000
                        conn.inputStream.use { input -> destFile.outputStream().use { output -> input.copyTo(output) } }
                        conn.disconnect()

                        val path = "file://${destFile.absolutePath}"
                        downloadedPaths[songId] = path
                        path
                    } catch (e: Exception) { null }
                }

                val newScripts = cloudScripts.map { cs ->
                    val scenes = cs.scenes.map { sc ->
                        withContext(Dispatchers.Main) {
                            progressText.text = "下載中：${cs.name} / ${sc.title}"
                        }

                        val bgmList = sc.bgm.mapNotNull { bgm ->
                            val path = getOrDownload(bgm.song_id, bgm.url, bgm.format.ifEmpty { "mp3" })
                            downloaded++
                            withContext(Dispatchers.Main) {
                                progressText.text = "下載中 ($downloaded/${allItems.size})\n${cs.name} / ${sc.title}"
                            }
                            if (path != null) AudioItem(
                                id = UUID.randomUUID().toString(),
                                name = bgm.name,
                                uriString = path,
                                icon = "🎵",
                                volume = bgm.volume,
                                autoNext = bgm.auto_next,
                                useSpecificVolume = bgm.use_specific_volume
                            ) else null
                        }.toMutableList()

                        val sfxList = sc.sfx.mapNotNull { sfx ->
                            val path = getOrDownload(sfx.song_id, sfx.url, sfx.format.ifEmpty { "mp3" })
                            downloaded++
                            withContext(Dispatchers.Main) {
                                progressText.text = "下載中 ($downloaded/${allItems.size})\n${cs.name} / ${sc.title}"
                            }
                            if (path != null) AudioItem(
                                id = UUID.randomUUID().toString(),
                                name = sfx.name,
                                uriString = path,
                                icon = sfx.icon.ifEmpty { "⚡" },
                                volume = 1.0f,
                                autoNext = false,
                                useSpecificVolume = false
                            ) else null
                        }.toMutableList()

                        Scene(
                            id = sc.id,
                            title = sc.title,
                            description = sc.description,
                            bgmList = bgmList,
                            sfxList = sfxList
                        )
                    }.toMutableList()

                    Script(
                        id = cs.id,
                        name = cs.name,
                        description = cs.description,
                        scenes = scenes
                    )
                }

                withContext(Dispatchers.Main) {
                    // 合併：以 id 為基準，已有的覆蓋，沒有的新增
                    newScripts.forEach { newScript ->
                        val existingIndex = scripts.indexOfFirst { it.id == newScript.id }
                        if (existingIndex >= 0) scripts[existingIndex] = newScript
                        else scripts.add(newScript)
                    }
                    cleanupOrphanAudioFiles()
                    saveData()
                    renderUI()
                    progressDialog.dismiss()
                    showToast("下載完成，共 ${newScripts.size} 個劇本")
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    progressDialog.dismiss()
                    showToast("下載失敗：${e.message}")
                }
            }
        }
    }

    private fun downloadAndMergeFromServer(ipPort: String) {
        val progressText = TextView(this).apply {
            text = "正在連線..."
            gravity = Gravity.CENTER
            setTextColor(Color.GRAY)
            setPadding(0, 10, 0, 40)
        }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            setPadding(50, 20, 50, 0)
            progressTintList = ColorStateList.valueOf(Colors.PRIMARY_INT)
        }
        val loadingDialog = AlertDialog.Builder(this)
            .setView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(this.context).apply {
                    text = "正在接收劇本"
                    textSize = 18f
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    setPadding(0, 50, 0, 30)
                    typeface = Typeface.DEFAULT_BOLD
                })
                addView(progressBar)
                addView(progressText)
            })
            .setCancelable(false)
            .create()
        loadingDialog.window?.setBackgroundDrawable(createDialogBg())
        loadingDialog.show()

        lifecycleScope.launch(Dispatchers.IO) {
            val tempZip = File(cacheDir, "wifi_import.zip")
            try {
                // A. 下載（QR 可能含多個候選位址，以逗號分隔，逐一嘗試）
                val candidates = ipPort.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                var conn: HttpURLConnection? = null
                for ((i, addr) in candidates.withIndex()) {
                    withContext(Dispatchers.Main) {
                        progressText.text = "正在連線 $addr" + if (candidates.size > 1) " (${i + 1}/${candidates.size})" else ""
                    }
                    val c = URL("http://$addr/transfer.zip").openConnection() as HttpURLConnection
                    c.connectTimeout = if (candidates.size > 1) 5_000 else 10_000
                    c.readTimeout = 120_000
                    try {
                        c.connect()
                        conn = c
                        break
                    } catch (e: Exception) {
                        c.disconnect()
                    }
                }
                if (conn == null) throw Exception(
                    "連不到傳送端（${candidates.joinToString()}）\n請確認兩台手機連同一個 WiFi，或接收端連上傳送端的熱點；場館公共 WiFi 常會封鎖手機互連"
                )
                if (conn.responseCode != 200) throw Exception("伺服器回應 ${conn.responseCode}")
                withContext(Dispatchers.Main) { progressText.text = "正在下載..." }
                conn.inputStream.use { input ->
                    tempZip.outputStream().buffered().use { input.copyTo(it) }
                }
                conn.disconnect()

                // B. 解壓縮
                withContext(Dispatchers.Main) { progressText.text = "正在解壓縮音訊..." }
                var importedScripts: MutableList<Script>? = null
                var count = 0
                ZipInputStream(tempZip.inputStream().buffered()).use { zipIn ->
                    var entry: ZipEntry?
                    while (zipIn.nextEntry.also { entry = it } != null) {
                        val name = entry!!.name
                        when {
                            name == "scripts.json" -> {
                                val bytes = java.io.ByteArrayOutputStream()
                                zipIn.copyTo(bytes)
                                importedScripts = gson.fromJson(bytes.toString("UTF-8"), object : TypeToken<MutableList<Script>>() {}.type)
                            }
                            name.startsWith("audio/") -> {
                                val fileName = File(name.removePrefix("audio/")).name
                                if (fileName.isNotEmpty()) {
                                    val dir = File(filesDir, "audio").apply { mkdirs() }
                                    File(dir, fileName).outputStream().buffered().use { zipIn.copyTo(it) }
                                }
                            }
                        }
                        zipIn.closeEntry()
                        count++
                    }
                }

                val received = importedScripts ?: throw Exception("找不到有效的劇本資料")

                // C. 修復路徑
                withContext(Dispatchers.Main) { progressText.text = "正在整合劇本..." }
                received.forEach { script ->
                    script.welcomeMusic?.let { fixAudioPath(it) }
                    script.scenes.forEach { scene ->
                        scene.bgmList.forEach { fixAudioPath(it) }
                        scene.sfxList.forEach { fixAudioPath(it) }
                    }
                }

                // D. Merge（跳過已存在的 ID，避免重複）
                val existingIds = scripts.map { it.id }.toSet()
                val newScripts = received.filter { it.id !in existingIds }

                withContext(Dispatchers.Main) {
                    scripts.addAll(newScripts)
                    saveData()
                    filterScripts()
                    renderUI()
                    loadingDialog.dismiss()
                    showToast("✅ 接收成功！新增 ${newScripts.size} 個劇本")
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    loadingDialog.dismiss()
                    showToast("❌ 接收失敗：${e.message}")
                }
            } finally {
                if (tempZip.exists()) tempZip.delete()
            }
        }
    }

    // ──────────────────────
    // 新增：序號驗證畫面
    // ──────────────────────
    private fun renderActivationUI() {
        rootContainer.removeAllViews()

        // 加入背景 Logo
        if (backgroundLogoView?.parent != null) {
            (backgroundLogoView?.parent as ViewGroup).removeView(backgroundLogoView)
        }
        rootContainer.addView(backgroundLogoView)

        val centerLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setPadding(60, 0, 60, 0)
        }

        // 標題
        centerLayout.addView(TextView(this).apply {
            text = "系統啟動驗證"
            textSize = 28f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 30)
        })

        centerLayout.addView(TextView(this).apply {
            text = "歡迎使用劇光燈無敵 DJ 控台\n初次使用請輸入授權序號"
            textSize = 14f
            setTextColor(Color.GRAY)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 60)
        })

        // 輸入框
        val input = EditText(this).apply {
            hint = "請輸入序號"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = Gravity.CENTER
            background = createBg(Colors.BG_CARD, 30f)
            setPadding(40, 40, 40, 40)
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 60
            }
        }
        centerLayout.addView(input)

        // 送出按鈕
        val submitBtn = TextView(this).apply {
            text = "啟動系統"
            textSize = 20f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = createGradientBg(Colors.PRIMARY, Colors.PRIMARY_DARK, 30f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 140)
            elevation = 20f

            setOnClickListener {
                val code = input.text.toString().trim()
                if (code == OFFICIAL_SERIAL_CODE) {
                    // 1. 驗證成功：隱藏鍵盤
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                    imm.hideSoftInputFromWindow(windowToken, 0)

                    // 2. 儲存狀態
                    prefs.edit().putBoolean(PREF_IS_ACTIVATED, true).apply()

                    // 3. 顯示歡迎訊息並進入
                    showToast("✅ 驗證成功，歡迎使用！")
                    renderUI()
                } else {
                    // 驗證失敗
                    showToast("❌ 序號錯誤，請重新輸入")
                    // 震動回饋 (簡單動畫效果)
                    input.startAnimation(android.view.animation.TranslateAnimation(0f, 20f, 0f, 0f).apply {
                        duration = 50
                        repeatCount = 5
                        repeatMode = android.view.animation.Animation.REVERSE
                    })
                }
            }
        }
        centerLayout.addView(submitBtn)

        // 聯絡/幫助文字
        centerLayout.addView(TextView(this).apply {
            text = "如遺失序號請聯繫喬巴"
            textSize = 12f
            setTextColor(Color.parseColor("#4B5563")) // 深灰色
            gravity = Gravity.CENTER
            setPadding(0, 40, 0, 0)
        })

        rootContainer.addView(centerLayout)
    }
    private fun renderUI() {
        playPauseButton = null        // 清除舊參考，避免更新已脫離的 View
        playerTrackNameView = null
        bgmPlaylistLayout = null
        scriptListContainerRef = null
        dashboardRootRef = null
        sidebarScrimRef = null
        sidebarViewRef = null
        isSidebarOpen = false         // 重建後 sidebar 必定不在畫面上，重置旗標
        isDraggingSeekBar = false     // 安全重置：避免舊 SeekBar 拖曳狀態殘留
        seekSuppressUntil = 0L
        pendingSeekMs = -1L
        rootContainer.removeAllViews()
        if (backgroundLogoView?.parent != null) {
            (backgroundLogoView?.parent as ViewGroup).removeView(backgroundLogoView)
        }
        rootContainer.addView(backgroundLogoView)
        if (currentView == "LIST") {
            renderScriptList()
        } else {
            renderDashboard()
        }
    }

    private fun renderScriptList() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 0)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        val headerLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 20, 0, 40)
        }
        val logoView = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(120, 120).apply { rightMargin = 30 }

            if (logoResId != 0) {
                setImageResource(logoResId)
            } else {
                setImageResource(android.R.drawable.ic_media_play)
                setColorFilter(Colors.PRIMARY_INT)
            }

            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        headerLayout.addView(logoView)

        val titleLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleLayout.addView(TextView(this).apply {
            text = "劇光燈無敵DJ控台"
            textSize = 22f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        })
        titleLayout.addView(TextView(this).apply {
            text = "獻給劇光燈的所有主持人"
            textSize = 12f
            setTextColor(Colors.TEXT_SUB_INT)
        })
        headerLayout.addView(titleLayout)

        val globalConfigBtn = TextView(this).apply {
            text = "🎵"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(20, 10, 20, 10)
            setOnClickListener { showGlobalOpeningDialog() }
        }
        headerLayout.addView(globalConfigBtn)

        val settingsBtn = TextView(this).apply {
            text = "⚙"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(20, 10, 20, 10)
            setOnClickListener { showBackupDialog() }
        }
        headerLayout.addView(settingsBtn)

        layout.addView(headerLayout)

        val toolsLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 30)
        }
        val searchInput = EditText(this).apply {
            hint = "🔍 搜尋劇本..."
            setHintTextColor(Colors.TEXT_SUB_INT)
            setTextColor(Color.WHITE)
            background = createBg(Colors.BG_CARD, 30f)
            setPadding(40, 30, 40, 30)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setText(searchKeyword)
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    searchKeyword = s.toString()
                    // 防抖動：停止輸入 300ms 後才重建列表，避免每個字都全量重建
                    handler.removeCallbacks(searchDebounceRunnable)
                    handler.postDelayed(searchDebounceRunnable, 300)
                }
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            })
        }
        toolsLayout.addView(searchInput)
        val addBtn = TextView(this).apply {
            text = "+"
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = createGradientBg(Colors.PRIMARY, Colors.PRIMARY_DARK, 30f)
            layoutParams = LinearLayout.LayoutParams(120, ViewGroup.LayoutParams.MATCH_PARENT).apply { leftMargin = 20 }
            setOnClickListener {
                val newScript = Script(name = "新劇本 ${scripts.size + 1}", description = "點擊編輯", scenes = mutableListOf(
                    Scene(title = "第一幕", bgmList = mutableListOf(), sfxList = mutableListOf())
                ))
                scripts.add(0, newScript)
                saveData()
                filterScripts()
                renderUI()
            }
        }
        toolsLayout.addView(addBtn)
        layout.addView(toolsLayout)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            isVerticalScrollBarEnabled = false
        }
        val listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scriptListContainerRef = listContainer

        filteredScripts.forEach { listContainer.addView(buildScriptCard(it)) }
        scroll.addView(listContainer)
        layout.addView(scroll)

        if (playingScriptId != null) {
            val miniTitle: String
            val miniSubtitle: String
            val pScript = scripts.find { it.id == playingScriptId }

            if (isPlayingOpening) {
                miniTitle = globalOpeningSong?.name ?: "開場曲"
                miniSubtitle = "正在遊戲開場..."
            } else if (playingSceneIndex == -1) {
                miniTitle = pScript?.welcomeMusic?.name ?: "迎賓曲"
                miniSubtitle = "開場模式"
            } else {
                val pScene = pScript?.scenes?.getOrNull(playingSceneIndex)
                val pSong = pScene?.bgmList?.getOrNull(playingBgmIndex)
                miniTitle = pSong?.name ?: "未知"
                miniSubtitle = "正在播放 • ${pScene?.title}"
            }

            val miniPlayer = LinearLayout(this).apply {
                background = createGradientBg(Colors.BG_CARD, Colors.BG_DARK, 0f)
                (background as GradientDrawable).cornerRadii = floatArrayOf(40f,40f,40f,40f,0f,0f,0f,0f)
                setPadding(50, 40, 50, 40)
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setOnClickListener {
                    viewingScript = pScript
                    viewingSceneIndex = playingSceneIndex
                    if (playingSceneIndex == -1 || isPlayingOpening) viewingSceneIndex = -1
                    currentView = "DASHBOARD"
                    renderUI()
                }
            }
            miniPlayer.addView(TextView(this).apply {
                text = "IIl."
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Colors.PRIMARY_INT)
                setPadding(0,0,30,0)
            })
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
            info.addView(TextView(this).apply { text = miniTitle; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD })
            info.addView(TextView(this).apply { text = miniSubtitle; textSize = 12f; setTextColor(Colors.TEXT_SUB_INT) })
            miniPlayer.addView(info)
            miniPlayer.addView(TextView(this).apply { text = "↑"; textSize = 24f; setTextColor(Colors.TEXT_SUB_INT) })
            layout.addView(miniPlayer)
        }
        rootContainer.addView(layout)
    }

    /** 搜尋時只重建劇本卡片區，不重建整頁（保留搜尋框 focus / 鍵盤） */
    private fun refreshScriptList() {
        val container = scriptListContainerRef ?: run { renderUI(); return }
        container.removeAllViews()
        filteredScripts.forEach { container.addView(buildScriptCard(it)) }
    }

    private fun buildScriptCard(script: Script): FrameLayout {
        val card = FrameLayout(this).apply {
            background = createBg(Colors.BG_CARD, 40f)
            setPadding(50, 50, 50, 50)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 30
            }
            foreground = createRipple()
            setOnClickListener {
                viewingScript = script
                viewingSceneIndex = -1
                currentView = "DASHBOARD"
                renderUI()
            }
        }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(TextView(this).apply {
            text = script.name
            textSize = 20f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        })
        val infoLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 15, 0, 0)
        }
        infoLayout.addView(createTag("${script.scenes.size} 幕"))
        infoLayout.addView(TextView(this).apply {
            text = script.description
            textSize = 13f
            setTextColor(Colors.TEXT_SUB_INT)
            setPadding(20, 0, 0, 0)
            maxLines = 1
        })
        content.addView(infoLayout)
        val menuBtn = TextView(this).apply {
            text = "⋮"
            textSize = 40f
            setTextColor(Colors.TEXT_SUB_INT)
            setPadding(20, 10, 20, 10)
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = -10
                rightMargin = -10
            }
            setOnClickListener { showScriptMenu(script) }
        }
        card.addView(content)
        card.addView(menuBtn)
        return card
    }

    // ==========================================
// [新增] 專屬於 SFX 的編輯視窗 (拔除自動播放功能)
// ==========================================
    private fun showEditSfxDialog(item: AudioItem, list: MutableList<AudioItem>) {
        val contentScroll = ScrollView(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, 0)
        }
        contentScroll.addView(content)

        // 1. 修改名稱
        content.addView(TextView(this).apply { text = "音效名稱"; setTextColor(Color.GRAY); textSize = 12f; setPadding(0,0,0,10) })
        val input = EditText(this).apply {
            setText(item.name)
            setTextColor(Color.WHITE)
            background = createBg("#374151", 10f)
            setPadding(30,20,30,20)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 40 }
        }
        content.addView(input)

        // 2. 個別音量控制 (保留這個，因為有的音效真的太大聲)
        val volContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createBg("#20374151", 15f)
            setPadding(20, 20, 20, 20)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 20 }
        }

        // 開關：是否指定音量
        val useVolSwitch = Switch(this).apply {
            text = "指定此音效預設音量"
            isChecked = item.useSpecificVolume
            setTextColor(if(isChecked) Color.WHITE else Color.GRAY)
            textSize = 16f

            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf(-android.R.attr.state_checked))
            thumbTintList = ColorStateList(states, intArrayOf(Color.parseColor("#F59E0B"), Color.GRAY)) // 用黃色區分 SFX
            trackTintList = ColorStateList(states, intArrayOf(Color.parseColor("#B45309"), Color.DKGRAY))
        }
        volContainer.addView(useVolSwitch)

        // 音量標題
        val volTitle = TextView(this).apply {
            text = if(item.useSpecificVolume) "音量: ${(item.volume * 100).toInt()}%" else "音量: 預設 (100%)"
            setTextColor(if(item.useSpecificVolume) Color.parseColor("#F59E0B") else Color.GRAY)
            textSize = 14f
            setPadding(10, 20, 0, 10)
        }
        volContainer.addView(volTitle)

        // 音量拉桿
        val volSeek = SeekBar(this).apply {
            max = 100
            progress = (item.volume * 100).toInt()
            isEnabled = item.useSpecificVolume

            progressTintList = ColorStateList.valueOf(Color.parseColor("#F59E0B")) // 黃色
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setPadding(20, 0, 20, 10)

            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, valp: Int, u: Boolean) {
                    if(u) {
                        volTitle.text = "音量: $valp%"
                        item.volume = valp / 100f
                    }
                }
                override fun onStartTrackingTouch(p0: SeekBar?) {}
                override fun onStopTrackingTouch(p0: SeekBar?) {}
            })
        }
        volContainer.addView(volSeek)

        // 開關連動邏輯
        useVolSwitch.setOnCheckedChangeListener { _, isChecked ->
            item.useSpecificVolume = isChecked
            volSeek.isEnabled = isChecked

            if (isChecked) {
                useVolSwitch.setTextColor(Color.WHITE)
                volTitle.text = "音量: ${volSeek.progress}%"
                volTitle.setTextColor(Color.parseColor("#F59E0B"))
                volSeek.progressTintList = ColorStateList.valueOf(Color.parseColor("#F59E0B"))
            } else {
                useVolSwitch.setTextColor(Color.GRAY)
                volTitle.text = "音量: 預設 (100%)"
                volTitle.setTextColor(Color.GRAY)
                volSeek.progressTintList = ColorStateList.valueOf(Color.GRAY)
            }
        }
        content.addView(volContainer)

        // ⚠️ 這裡完全不加 AutoNext 開關，杜絕後患 ⚠️

        showCustomDialog("編輯音效 (SFX)", contentScroll, "儲存", {
            item.name = input.text.toString()
            saveData()
            renderUI()
        }, "刪除") {
            showCustomDialog("刪除確認", TextView(this).apply {
                text = "確定要刪除 ${item.name} 嗎？"
                setTextColor(Color.GRAY)
                textSize = 16f
            }, "確定刪除", {
                list.remove(item)
                saveData()
                cleanupOrphanAudioFiles()
                renderUI()
            })
        }
    }
    private fun renderDashboard() {
        val script = viewingScript ?: return

        if (viewingSceneIndex == -1) {
            renderHouseOpenDashboard(script)
            return
        }

        // 使用 getOrNull + 自動重置，防止 autoNext 切幕時 viewingSceneIndex 超出不同劇本的場景數量
        val scene = script.scenes.getOrNull(viewingSceneIndex) ?: run {
            viewingSceneIndex = 0
            script.scenes[0]
        }

        val dashboardRoot = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        dashboardRootRef = dashboardRoot

        val mainContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.parseColor("#CC0B0F19"), Color.parseColor("#CC000000")))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(30, 20, 30, 20)
            gravity = Gravity.CENTER_VERTICAL
            background = createBg(Colors.BG_PANEL, 0f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        topBar.addView(TextView(this).apply {
            text = "☰"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(10,0,30,0)
            setOnClickListener { openSidebar(script) }
        })

        topBar.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })

        topBar.addView(TextView(this).apply {
            text = scene.title
            textSize = 18f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        })

        topBar.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })

        topBar.addView(TextView(this).apply {
            text = "⚙"
            textSize = 20f
            setTextColor(Color.WHITE)
            setPadding(30,0,10,0)
            setOnClickListener { showSceneOptionsDialog(script, scene) }
        })
        mainContent.addView(topBar)

        val scrollContent = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            isVerticalScrollBarEnabled = false
        }
        val contentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(30, 40, 30, 100)
        }

        val noteInput = EditText(this).apply {
            hint = "在此輸入各種備註、提示詞或筆記等..."
            setHintTextColor(Colors.TEXT_SUB_INT)
            setTextColor(Color.WHITE)
            textSize = 14f
            background = createBg(Colors.BG_CARD, 20f)
            setPadding(30, 30, 30, 30)
            minLines = 2
            maxLines = 5
            isVerticalScrollBarEnabled = true
            movementMethod = android.text.method.ScrollingMovementMethod.getInstance()

            setOnTouchListener { v, event ->
                v.parent.requestDisallowInterceptTouchEvent(true)
                if ((event.action and android.view.MotionEvent.ACTION_MASK) == android.view.MotionEvent.ACTION_UP) {
                    v.parent.requestDisallowInterceptTouchEvent(false)
                }
                false
            }

            inputType = EditorInfo.TYPE_CLASS_TEXT or EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE
            setText(scene.description)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 30
            }
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    scene.description = s.toString()
                    // 防抖動：停止打字 1 秒後才存，避免每個字都序列化整個 scripts
                    handler.removeCallbacks(saveDebounceRunnable)
                    handler.postDelayed(saveDebounceRunnable, 1000)
                }
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            })
        }
        contentContainer.addView(noteInput)

        val isThisScenePlaying = isPlayingMatch(script.id, viewingSceneIndex)
        val currentBgmName = if (isThisScenePlaying) scene.bgmList.getOrNull(playingBgmIndex)?.name ?: "準備就緒" else "等待播放"

        val playerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createBg("#1E1B4B", 50f).apply { setStroke(3, Color.parseColor("#4F46E5")) }
            setPadding(50, 50, 50, 50)
            elevation = 20f
        }
        val pcParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        pcParams.bottomMargin = 30
        playerCard.layoutParams = pcParams
        // 👆👆👆 補上這些 👆👆👆

        playerCard.addView(TextView(this).apply {
            text = currentBgmName
            textSize = 22f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
        }.also { playerTrackNameView = it })

        val progressLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 30, 0, 10)
        }
        progressSeekBar = SeekBar(this).apply {
            progressTintList = ColorStateList.valueOf(Color.parseColor("#4F46E5"))
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setPadding(30, 0, 30, 0)
            layoutParams = LinearLayout.LayoutParams(-1, -2)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        timeTextView?.text = "${formatTime(progress.toLong())} / ${formatTime(mediaController?.duration ?: 0)}"
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) { isDraggingSeekBar = true }
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    isDraggingSeekBar = false
                    seekBar?.let {
                        val targetMs = it.progress.toLong()
                        pendingSeekMs = targetMs
                        seekSuppressUntil = System.currentTimeMillis() + 2000L
                        mediaController?.seekTo(targetMs)
                    }
                }
            })
        }
        progressLayout.addView(progressSeekBar)

        timeTextView = TextView(this).apply {
            text = "00:00 / 00:00"
            textSize = 12f
            setTextColor(Colors.TEXT_SUB_INT)
            gravity = Gravity.END
            setPadding(0, 5, 30, 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        progressLayout.addView(timeTextView)
        playerCard.addView(progressLayout)

        updateProgressUI()
// ==========================================
        // [新版 UI] 1. 音樂音量 (軟體推桿) - 紫色
        // ==========================================
        val musicVolLayout = LinearLayout(this)
        musicVolLayout.orientation = LinearLayout.VERTICAL
        musicVolLayout.setPadding(0, 10, 0, 30)

        val musicSeek = SeekBar(this)
        musicSeek.layoutParams = LinearLayout.LayoutParams(-1, -2) // 寬度填滿
        musicSeek.max = 100
        musicSeek.progress = (bgmVolume * 100).toInt()
        musicSeek.progressTintList = ColorStateList.valueOf(Color.parseColor("#818CF8")) // 紫色
        musicSeek.thumbTintList = ColorStateList.valueOf(Color.WHITE)
        musicSeek.setPadding(30, 0, 30, 0) // 對齊上方進度條

        musicSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, valp: Int, fromUser: Boolean) {
                if (fromUser) {
                    bgmVolume = valp / 100f
                    updatePlayerVolume() // 即時調整

                    // 更新右下角文字
                    val parent = bar?.parent as ViewGroup
                    val label = parent.getChildAt(1) as TextView
                    label.text = "音樂音量 ${valp}%"
                }
            }
            override fun onStartTrackingTouch(p0: SeekBar?) {}
            override fun onStopTrackingTouch(p0: SeekBar?) {}
        })
        musicVolLayout.addView(musicSeek)

        val musicLabel = TextView(this)
        musicLabel.text = "音樂音量 ${(bgmVolume * 100).toInt()}%"
        musicLabel.setTextColor(Color.parseColor("#818CF8"))
        musicLabel.textSize = 12f
        val musicLabelParams = LinearLayout.LayoutParams(-2, -2)
        musicLabelParams.gravity = Gravity.END // 靠右
        musicLabelParams.rightMargin = 30
        musicLabel.layoutParams = musicLabelParams
        musicVolLayout.addView(musicLabel)

        playerCard.addView(musicVolLayout)

        // ==========================================
        // [新版 UI] 2. 播放控制按鈕 (中間)
        // ==========================================
        val ctrls = LinearLayout(this)
        ctrls.orientation = LinearLayout.HORIZONTAL
        ctrls.gravity = Gravity.CENTER
        ctrls.setPadding(0, 0, 0, 20)

        // 上一首
        val prevBtn = TextView(this)
        prevBtn.text = "⏮"
        prevBtn.textSize = 32f
        prevBtn.setTextColor(Color.WHITE)
        prevBtn.setPadding(30, 0, 30, 0)
        prevBtn.setOnClickListener { playPrev(scene) }
        ctrls.addView(prevBtn)

        // 播放/暫停
        val playPauseBtn = ImageView(this)
        val ppParams = LinearLayout.LayoutParams(180, 180)
        ppParams.setMargins(20, 0, 20, 0)
        playPauseBtn.layoutParams = ppParams
        playPauseBtn.background = createBg("#FFFFFF", 90f)
        playPauseBtn.elevation = 10f
        playPauseBtn.setPadding(50, 50, 50, 50)
        playPauseBtn.scaleType = ImageView.ScaleType.FIT_CENTER
        if (isPlaying && isThisScenePlaying) {
            playPauseBtn.setImageResource(android.R.drawable.ic_media_pause)
        } else {
            playPauseBtn.setImageResource(android.R.drawable.ic_media_play)
        }
        playPauseBtn.setColorFilter(Color.BLACK)
        playPauseBtn.setOnClickListener {
            val targetIdx = if (isPlayingMatch(script.id, viewingSceneIndex)) playingBgmIndex else 0
            if (scene.bgmList.isNotEmpty()) togglePlay(script.id, viewingSceneIndex, targetIdx)
            else showToast("請先新增音樂")
        }
        ctrls.addView(playPauseBtn)
        playPauseButton = playPauseBtn  // 供 onIsPlayingChanged 直接更新，不重建整個 UI

        // 下一首
        val nextBtn = TextView(this)
        nextBtn.text = "⏭"
        nextBtn.textSize = 32f
        nextBtn.setTextColor(Color.WHITE)
        nextBtn.setPadding(30, 0, 30, 0)
        nextBtn.setOnClickListener { playNext(scene) }
        ctrls.addView(nextBtn)

        playerCard.addView(ctrls)

        // ==========================================
        // [新版 UI] 3. 裝置總音量 (硬體 Master) - 灰色
        // ==========================================
        val sysVolLayout = LinearLayout(this)
        sysVolLayout.orientation = LinearLayout.VERTICAL
        sysVolLayout.setPadding(0, 10, 0, 20)

        val maxSys = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val curSys = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)

        val sysSeek = SeekBar(this)
        sysSeek.layoutParams = LinearLayout.LayoutParams(-1, -2)
        sysSeek.max = maxSys
        sysSeek.progress = curSys
        sysSeek.progressTintList = ColorStateList.valueOf(Color.GRAY) // 灰色
        sysSeek.thumbTintList = ColorStateList.valueOf(Color.LTGRAY)
        sysSeek.setPadding(30, 0, 30, 0)

        sysSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, valp: Int, fromUser: Boolean) {
                if (fromUser) {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, valp, 0)
                    val pct = (valp.toFloat() / maxSys * 100).toInt()
                    val parent = bar?.parent as ViewGroup
                    val label = parent.getChildAt(1) as TextView
                    label.text = "裝置總音量 $pct%"
                }
            }
            override fun onStartTrackingTouch(p0: SeekBar?) {}
            override fun onStopTrackingTouch(p0: SeekBar?) {}
        })
        sysVolLayout.addView(sysSeek)

        val sysLabel = TextView(this)
        val pct = (curSys.toFloat() / maxSys * 100).toInt()
        sysLabel.text = "裝置總音量 $pct%"
        sysLabel.setTextColor(Color.GRAY)
        sysLabel.textSize = 11f
        val sysLabelParams = LinearLayout.LayoutParams(-2, -2)
        sysLabelParams.gravity = Gravity.END
        sysLabelParams.rightMargin = 30
        sysLabel.layoutParams = sysLabelParams
        sysVolLayout.addView(sysLabel)



        playerCard.addView(sysVolLayout)

        // ==========================================
        // [新版 UI 結束]
        // ==========================================

        val nextSceneBtn = TextView(this)
        nextSceneBtn.text = "切換下一幕"
        nextSceneBtn.textSize = 16f
        nextSceneBtn.setTextColor(Color.WHITE)
        nextSceneBtn.gravity = Gravity.CENTER
        nextSceneBtn.typeface = Typeface.DEFAULT_BOLD
        // 使用漸層背景讓按鈕更顯眼
        nextSceneBtn.background = createGradientBg(Colors.PRIMARY, Colors.PRIMARY_DARK, 30f)

        val nsParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 120)
        nsParams.topMargin = 50 // 與上方音量條保持距離
        nextSceneBtn.layoutParams = nsParams

        nextSceneBtn.setOnClickListener { goNextScene(script) }
        playerCard.addView(nextSceneBtn)
        // 👆👆👆 [補回結束] 👆👆👆
        contentContainer.addView(playerCard)
        val trackHeaderLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(10, 60, 10, 20)
        }
        val leftHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        leftHeader.addView(TextView(this).apply { text = "TRACKS"; textSize = 12f; setTextColor(Colors.PRIMARY_INT); typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.1f })
        leftHeader.addView(TextView(this).apply { text = "本幕歌單"; textSize = 16f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD; setPadding(15,0,0,0) })
        trackHeaderLayout.addView(leftHeader)

        val sortTracksBtn = TextView(this).apply {
            text = "⇅"
            textSize = 18f
            setTextColor(Color.GRAY)
            setPadding(20, 10, 20, 10)
            setOnClickListener { showReorderTracksDialog(scene) }
        }
        trackHeaderLayout.addView(sortTracksBtn)
        contentContainer.addView(trackHeaderLayout)

        val playlistLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createBg(Colors.BG_CARD, 30f)
            setPadding(0, 20, 0, 20)
        }.also { bgmPlaylistLayout = it }
        populateBgmPlaylist(playlistLayout, scene, script, isThisScenePlaying)
        contentContainer.addView(playlistLayout)

        contentContainer.addView(createSectionHeader("SFX", "即時特效"))

        val sfxPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createBg(Colors.BG_CARD, 30f)
            setPadding(30, 30, 30, 30)
        }

        val grid = GridLayout(this).apply {
            columnCount = 4
            alignmentMode = GridLayout.ALIGN_MARGINS
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val screenWidth = resources.displayMetrics.widthPixels
        val btnSize = (screenWidth - 200) / 4

        // ==========================================
        // [C方案核心] 1. 第一格強制塞入「停止鍵」
        // ==========================================
// ==========================================
        // [C方案核心] 1. 第一格強制塞入「停止鍵」 (修正置中版)
        // ==========================================
        val stopBtn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER // 核心：讓裡面的小孩全部置中
            // 平常是暗紅色
            background = createBg(Colors.DANGER, 20f)
            layoutParams = GridLayout.LayoutParams().apply {
                width = btnSize; height = btnSize
                setMargins(10, 10, 10, 10)
            }

            // 點擊事件：強制煞車
            setOnClickListener {
                val player = activeSfxPlayer
                if (player != null) {
                    activeSfxPlayer = null  // 先 null，防止 completion listener 競態造成 double-release
                    playingSfxItemId = null
                    try {
                        if (player.isPlaying) player.stop()
                        player.release()
                    } catch (e: Exception) { e.printStackTrace() }

                    isDucking = false
                    updatePlayerVolume()

                    showToast("已停止音效")

                    // 視覺回饋：閃一下
                    alpha = 0.5f; animate().alpha(1f).duration = 200
                } else {
                    showToast("目前沒有播放音效")
                }
            }
        }

        // 直接把 TextView 加進 stopBtn，不要再包一層 Layout 了，減少變數
        stopBtn.addView(TextView(this).apply {
            text = "■"
            textSize = 32f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER // 文字內容置中
            // 寬度填滿，確保 gravity 生效
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })

        stopBtn.addView(TextView(this).apply {
            text = "停止"
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER // 文字內容置中
            setPadding(0, 5, 0, 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })

        // 把停止鍵加入 Grid
        grid.addView(stopBtn)




        // ==========================================
        // [C方案核心] 2. 渲染剩下的 SFX 按鈕
        // ==========================================
        scene.sfxList.forEach { sfx ->
            val btn = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = if (sfx.id == playingSfxItemId) createBg(Colors.ACCENT, 20f) else createBg("#374151", 20f)
                layoutParams = GridLayout.LayoutParams().apply {
                    width = btnSize; height = btnSize
                    setMargins(10, 10, 10, 10)
                }

                // 點擊事件：播放邏輯 (C方案：鎖定模式)
                setOnClickListener {
                    // [關鍵判斷] 如果現在有人在叫，就不准播！
                    if (activeSfxPlayer != null) {
                        showToast("❌ 請先按「停止」鍵！")

                        // 這裡可以做一個視覺效果，比如讓停止鍵震動一下，提示使用者去按它
                        stopBtn.animate().scaleX(1.1f).scaleY(1.1f).setDuration(100).withEndAction {
                            stopBtn.animate().scaleX(1f).scaleY(1f).setDuration(100)
                        }.start()
                        return@setOnClickListener
                    }

                    // 沒人在叫，才允許播放
                    if (sfx.uriString != null) {
                        try {
                            val mp = android.media.MediaPlayer()
                            activeSfxPlayer = mp  // 先鎖定，防止 prepare 期間重複點擊
                            mp.setDataSource(applicationContext, Uri.parse(sfx.uriString))
                            val finalVol = sfxVolume * sfx.volume
                            mp.setVolume(finalVol, finalVol)

                            mp.setOnPreparedListener { player ->
                                // 若 prepare 期間已被 stop 按鈕取消，就不要播放
                                if (activeSfxPlayer != player) { player.release(); return@setOnPreparedListener }
                                player.start()
                                playingSfxItemId = sfx.id
                                background = createBg(Colors.ACCENT, 20f)
                                isDucking = true
                                updatePlayerVolume()
                            }

                            mp.setOnCompletionListener { p ->
                                // 先 null 再 release，防止 stop 按鈕競態造成 double-release
                                activeSfxPlayer = null
                                playingSfxItemId = null
                                p.release()
                                runOnUiThread {
                                    isDucking = false
                                    updatePlayerVolume()
                                    background = createBg("#374151", 20f)
                                }
                            }

                            mp.setOnErrorListener { p, _, _ ->
                                activeSfxPlayer = null
                                playingSfxItemId = null
                                p.release()
                                runOnUiThread {
                                    isDucking = false
                                    updatePlayerVolume()
                                    background = createBg("#374151", 20f)
                                    showToast("播放失敗")
                                }
                                true
                            }

                            // prepareAsync 不阻塞 main thread，長音檔也不會崩潰
                            mp.prepareAsync()
                        } catch (e: Exception) {
                            try { activeSfxPlayer?.release() } catch (_: Exception) {}
                            activeSfxPlayer = null
                            playingSfxItemId = null
                            showToast("播放失敗")
                        }
                    }
                }

                // 👇 改成呼叫新的函式
                setOnLongClickListener { showEditSfxDialog(sfx, scene.sfxList); true }
            }

            val sfxValid = isAudioFileValid(sfx)
            val inner = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(-1, -1)
            }
            inner.addView(TextView(this).apply {
                text = if (sfxValid) sfx.icon else "⚠"
                textSize = 24f
                gravity = Gravity.CENTER
                if (!sfxValid) setTextColor(Color.parseColor("#F87171"))
            })
            inner.addView(TextView(this).apply {
                text = sfx.name
                textSize = 16f
                setTextColor(if (sfxValid) Color.parseColor("#D1D5DB") else Color.parseColor("#F87171"))
                maxLines = 1
                gravity = Gravity.CENTER
                setPadding(0,5,0,0)
            })
            btn.addView(inner)
            grid.addView(btn)
        }

        val atMax = scene.sfxList.size >= MAX_SFX_PER_SCENE
        val addSfxBtn = TextView(this).apply {
            text = if (atMax) "${MAX_SFX_PER_SCENE}/${MAX_SFX_PER_SCENE}" else "+"
            textSize = if (atMax) 13f else 24f
            setTextColor(if (atMax) Color.parseColor("#6B7280") else Colors.TEXT_SUB_INT)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f
                setStroke(2, Color.parseColor(if (atMax) "#374151" else "#4B5563"), 10f, 10f)
            }
            layoutParams = GridLayout.LayoutParams().apply {
                width = btnSize; height = btnSize
                setMargins(10, 10, 10, 10)
            }
            setOnClickListener {
                if (atMax) {
                    showToast("已達上限 ${MAX_SFX_PER_SCENE} 個音效")
                    return@setOnClickListener
                }
                onAudioPickedAction = { item ->
                    val sfxItem = item.copy(icon = "⚡", volume = 0.8f, useSpecificVolume = true)
                    scene.sfxList.add(sfxItem)
                    saveData()
                    renderUI()
                }
                pickAudio.launch(arrayOf("audio/*"))
            }
        }
        grid.addView(addSfxBtn)
        sfxPanel.addView(grid)
        contentContainer.addView(sfxPanel)

        scrollContent.addView(contentContainer)
        mainContent.addView(scrollContent)

        dashboardRoot.addView(mainContent)

        // ==========================================
// [新增] 專屬於 SFX 的編輯視窗 (拔除自動播放功能)
// ==========================================


        rootContainer.addView(dashboardRoot)
    }

    // 只重繪 BGM 歌單 + 曲名，不重建整個 Dashboard，用於切換播放曲目時
    private fun refreshTrackSelection() {
        val script = viewingScript ?: run { renderUI(); return }
        val scene = script.scenes.getOrNull(viewingSceneIndex) ?: run { renderUI(); return }
        val container = bgmPlaylistLayout ?: run { renderUI(); return }
        val nameView = playerTrackNameView ?: run { renderUI(); return }
        val isThisScenePlaying = isPlayingMatch(script.id, viewingSceneIndex)
        nameView.text = if (isThisScenePlaying) scene.bgmList.getOrNull(playingBgmIndex)?.name ?: "準備就緒" else "等待播放"
        populateBgmPlaylist(container, scene, script, isThisScenePlaying)
    }

    private fun populateBgmPlaylist(container: LinearLayout, scene: Scene, script: Script, isThisScenePlaying: Boolean) {
        container.removeAllViews()
        if (scene.bgmList.isEmpty()) {
            container.addView(TextView(this).apply {
                text = "+ 點此新增音樂"
                setTextColor(Colors.TEXT_SUB_INT)
                gravity = Gravity.CENTER
                setPadding(0, 60, 0, 60)
                setOnClickListener {
                    onAudioPickedAction = { item ->
                        scene.bgmList.add(item)
                        saveData()
                        renderUI()
                    }
                    pickAudio.launch(arrayOf("audio/*"))
                }
            })
        } else {
            scene.bgmList.forEachIndexed { index, bgm ->
                val isActive = isThisScenePlaying && playingBgmIndex == index
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(50, 35, 50, 35)
                    if (isActive) background = createBg("#1E1B4B", 0f)
                    setOnClickListener { playMusic(script.id, viewingSceneIndex, index) }
                    setOnLongClickListener { showEditItemDialog(bgm, scene.bgmList); true }
                }
                row.addView(TextView(this).apply {
                    text = (index + 1).toString().padStart(2, '0')
                    setTextColor(Color.parseColor(if (isActive) Colors.PRIMARY else Colors.TEXT_SUB))
                    typeface = Typeface.MONOSPACE
                    width = 90
                    textSize = 16f
                })
                val bgmValid = isAudioFileValid(bgm)
                row.addView(TextView(this).apply {
                    text = bgm.name
                    setTextColor(when {
                        !bgmValid -> Color.parseColor("#F87171")  // 紅：檔案失效
                        isActive  -> Colors.PRIMARY_INT
                        else      -> Color.WHITE
                    })
                    typeface = if (isActive) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    textSize = 18f
                })
                if (!bgmValid) {
                    row.addView(TextView(this).apply {
                        text = "⚠"
                        textSize = 14f
                        setTextColor(Color.parseColor("#F87171"))
                        setPadding(8, 0, 8, 0)
                    })
                }
                if (bgm.autoNext) {
                    row.addView(TextView(this).apply {
                        text = "➔"
                        textSize = 12f
                        setTextColor(Colors.ACCENT_INT)
                        setPadding(10, 0, 10, 0)
                    })
                }
                if (isActive) row.addView(TextView(this).apply { text = "🔊"; textSize = 16f })
                container.addView(row)
            }
            container.addView(TextView(this).apply {
                text = "+ Add Track"
                setTextColor(Colors.TEXT_SUB_INT)
                gravity = Gravity.CENTER
                setPadding(0, 30, 0, 10)
                setOnClickListener {
                    onAudioPickedAction = { item ->
                        scene.bgmList.add(item)
                        saveData()
                        renderUI()
                    }
                    pickAudio.launch(arrayOf("audio/*"))
                }
            })
        }
    }

    private fun renderHouseOpenDashboard(script: Script) {
        val root = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.parseColor("#CC0B0F19"), Color.parseColor("#CC000000")))
        }
        dashboardRootRef = root


        val uiContainer = LinearLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            orientation = LinearLayout.VERTICAL
        }
        root.addView(uiContainer)

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(30, 20, 30, 20)
            gravity = Gravity.CENTER_VERTICAL
            background = createBg(Colors.BG_PANEL, 0f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        topBar.addView(TextView(this).apply {
            text = "☰"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(10,0,30,0)
            setOnClickListener { openSidebar(script) }
        })
        topBar.addView(TextView(this).apply {
            text = "        開場模式"
            textSize = 20f
            setTextColor(Colors.ACCENT_INT)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            gravity = Gravity.CENTER
        })
        topBar.addView(TextView(this).apply {
            text = "第一幕"
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(30,0,10,0)
            setOnClickListener {
                viewingSceneIndex = 0
                renderUI()
                showToast("跳轉至第一幕")
            }
        })
        uiContainer.addView(topBar)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            setPadding(40, 40, 40, 40)
        }

        content.addView(TextView(this).apply {
            text = "LOBBY MUSIC (LOOP)"
            setTextColor(Color.GRAY)
            textSize = 12f
            setPadding(0,0,0,20)
            letterSpacing = 0.1f
        })

        val welcomeItem = script.welcomeMusic
        val isPlayingWelcome = playingSceneIndex == -1 && playingScriptId == script.id && !isPlayingOpening && isPlaying

        val playerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createBg("#1E1B4B", 50f).apply {
                if(isPlayingWelcome) setStroke(3, Color.parseColor("#4F46E5"))
                else setStroke(2, Color.parseColor("#374151"))
            }
            setPadding(50, 50, 50, 50)
            elevation = 20f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = 30 }
        }

        playerCard.addView(TextView(this).apply {
            text = welcomeItem?.name ?: "尚未設定迎賓曲"
            textSize = 22f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })

        val progressLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 30, 0, 10)
        }
        progressSeekBar = SeekBar(this).apply {
            progressTintList = ColorStateList.valueOf(Color.parseColor("#4F46E5"))
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setPadding(30, 0, 30, 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        timeTextView?.text = "${formatTime(progress.toLong())} / ${formatTime(mediaController?.duration ?: 0)}"
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) { isDraggingSeekBar = true }
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    isDraggingSeekBar = false
                    seekBar?.let {
                        val targetMs = it.progress.toLong()
                        pendingSeekMs = targetMs
                        seekSuppressUntil = System.currentTimeMillis() + 2000L
                        mediaController?.seekTo(targetMs)
                    }
                }
            })
        }
        progressLayout.addView(progressSeekBar)

        timeTextView = TextView(this).apply {
            text = "00:00 / 00:00"
            textSize = 12f
            setTextColor(Colors.TEXT_SUB_INT)
            gravity = Gravity.END
            setPadding(0, 5, 30, 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        progressLayout.addView(timeTextView)
        playerCard.addView(progressLayout)

        if(isPlayingWelcome) updateProgressUI()



// ==========================================
        // [修改] 第 0 頁音量控制：改為雙軌制
        // ==========================================

        // 1. 音樂音量 (軟體推桿) - 紫色
        // 控制 bgmVolume 與 mediaController
        val musicVolLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 10, 0, 10)
        }

        val musicSeek = SeekBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            max = 100
            progress = (bgmVolume * 100).toInt()
            progressTintList = ColorStateList.valueOf(Color.parseColor("#818CF8")) // 紫色
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setPadding(30, 0, 30, 0)

            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, valp: Int, fromUser: Boolean) {
                    if (fromUser) {
                        bgmVolume = valp / 100f
                        // 如果正在播放迎賓曲，即時調整音量
                        mediaController?.volume = bgmVolume

                        // 更新標籤文字
                        val parent = bar?.parent as ViewGroup
                        val label = parent.getChildAt(1) as TextView
                        label.text = "音樂音量 ${valp}%"
                    }
                }
                override fun onStartTrackingTouch(p0: SeekBar?) {}
                override fun onStopTrackingTouch(p0: SeekBar?) {}
            })
        }
        musicVolLayout.addView(musicSeek)

        val musicLabel = TextView(this).apply {
            text = "音樂音量 ${(bgmVolume * 100).toInt()}%"
            setTextColor(Color.parseColor("#818CF8"))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.END
                rightMargin = 30
            }
        }
        musicVolLayout.addView(musicLabel)
        playerCard.addView(musicVolLayout)

        // 2. 裝置總音量 (硬體 Master) - 灰色
        // 直接控制手機 AudioManager
        val sysVolLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 10, 0, 40) // 下方留點空間給播放按鈕
        }

        val maxSys = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val curSys = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)

        val sysSeek = SeekBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            max = maxSys
            progress = curSys
            progressTintList = ColorStateList.valueOf(Color.GRAY) // 灰色
            thumbTintList = ColorStateList.valueOf(Color.LTGRAY)
            setPadding(30, 0, 30, 0)

            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, valp: Int, fromUser: Boolean) {
                    if(fromUser) {
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, valp, 0)

                        val pct = (valp.toFloat() / maxSys * 100).toInt()
                        val parent = bar?.parent as ViewGroup
                        val label = parent.getChildAt(1) as TextView
                        label.text = "裝置總音量 $pct%"
                    }
                }
                override fun onStartTrackingTouch(p0: SeekBar?) {}
                override fun onStopTrackingTouch(p0: SeekBar?) {}
            })
        }
        sysVolLayout.addView(sysSeek)

        val sysLabel = TextView(this).apply {
            val pct = (curSys.toFloat() / maxSys * 100).toInt()
            text = "裝置總音量 $pct%"
            setTextColor(Color.GRAY)
            textSize = 11f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.END
                rightMargin = 30
            }
        }
        sysVolLayout.addView(sysLabel)
        playerCard.addView(sysVolLayout)

        // ==========================================
        // [結束] 音量控制區塊
        // ==========================================



        val playBtnContainer = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 20)
        }

        val playIcon = ImageView(this).apply {
            val size = 180
            layoutParams = LinearLayout.LayoutParams(size, size)
            background = createBg("#FFFFFF", size / 2f)
            elevation = 10f
            setPadding(50, 50, 50, 50)
            scaleType = ImageView.ScaleType.FIT_CENTER

            if (isPlayingWelcome) {
                setImageResource(android.R.drawable.ic_media_pause)
            } else {
                setImageResource(android.R.drawable.ic_media_play)
            }
            setColorFilter(Color.BLACK)

            setOnClickListener {
                if (welcomeItem == null) {
                    showToast("請先設定迎賓曲")
                } else {
                    val nowPlayingWelcome = playingSceneIndex == -1 && playingScriptId == script.id && !isPlayingOpening && mediaController?.isPlaying == true
                    if (nowPlayingWelcome) fadeOut { mediaController?.pause() }
                    else playWelcomeMusic(script)
                }
            }
        }
        playBtnContainer.addView(playIcon)
        playPauseButton = playIcon  // 供 onIsPlayingChanged 直接更新，不重建整個 UI
        playerCard.addView(playBtnContainer)

        content.addView(playerCard)

        val changeBtn = TextView(this).apply {
            text = "📂 更換迎賓曲"
            textSize = 16f
            setTextColor(Color.GRAY)
            gravity = Gravity.CENTER
            setPadding(20, 20, 20, 20)
            setOnClickListener {
                onAudioPickedAction = { item ->
                    script.welcomeMusic = item
                    script.welcomeMusic?.volume = 0.5f
                    saveData()
                    renderUI()
                }
                pickAudio.launch(arrayOf("audio/*"))
            }
        }
        content.addView(changeBtn)

        content.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) })

        content.addView(TextView(this).apply {
            text = "即將播放 (Next Track)"
            setTextColor(Color.GRAY)
            textSize = 12f
            gravity = Gravity.CENTER
        })

        val openingName = globalOpeningSong?.name ?: "尚未設定全域開場曲"
        content.addView(TextView(this).apply {
            text = openingName
            setTextColor(if(globalOpeningSong==null) Color.RED else Color.WHITE)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0,5,0,20)
        })

        val startBtnContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 220)
        }

        val startBtn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = createBg("#FCD34D", 30f)
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT).apply {
                setMargins(10, 10, 10, 10)
            }
            elevation = 20f

            setOnClickListener {
                if (globalOpeningSong == null) {
                    showToast("請先回首頁設定全域開場曲！")
                } else {
                    showStartShowConfirmDialog(script)
                }
            }
        }

        startBtn.addView(TextView(this).apply {
            text = "遊戲開始"
            textSize = 28f
            setTextColor(Color.BLACK)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })

        startBtn.addView(TextView(this).apply {
            text = "START GAME"
            textSize = 12f
            setTextColor(Color.BLACK)
            letterSpacing = 0.2f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = 5 }
        })

        startBtnContainer.addView(startBtn)
        content.addView(startBtnContainer)

        uiContainer.addView(content)

        rootContainer.addView(root)
    }

    private fun openSidebar(script: Script) {
        if (isSidebarOpen) return
        val root = dashboardRootRef ?: return
        isSidebarOpen = true
        val scrim = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            setBackgroundColor(Color.parseColor("#99000000"))
            setOnClickListener { closeSidebar() }
        }
        sidebarScrimRef = scrim
        root.addView(scrim)
        val sidebar = buildSidebarScrollView(script)
        sidebarViewRef = sidebar
        root.addView(sidebar)
    }

    private fun closeSidebar() {
        val root = dashboardRootRef ?: run { isSidebarOpen = false; return }
        sidebarScrimRef?.let { root.removeView(it) }
        sidebarViewRef?.let { root.removeView(it) }
        sidebarScrimRef = null
        sidebarViewRef = null
        isSidebarOpen = false
    }

    private fun buildSidebarScrollView(script: Script): ScrollView {
        return ScrollView(this).apply {
            background = createBg(Colors.BG_PANEL, 0f)
            val screenWidth = resources.displayMetrics.widthPixels
            layoutParams = FrameLayout.LayoutParams((screenWidth * 0.7).toInt(), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                gravity = Gravity.START
            }

            val listLayout = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, 20) }

            val sbHeader = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, 60, 0, 40)
            }
            val sbLogo = ImageView(context).apply {
                layoutParams = LinearLayout.LayoutParams(100, 100)
                if (logoResId != 0) setImageResource(logoResId)
                else { setImageResource(android.R.drawable.ic_media_play); setColorFilter(Color.GRAY) }
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            sbHeader.addView(sbLogo)
            listLayout.addView(sbHeader)

            val backToListBtn = TextView(context).apply {
                text = "← 回劇本列表"
                setTextColor(Color.WHITE)
                textSize = 16f
                gravity = Gravity.CENTER
                background = createBg("#374151", 20f)
                layoutParams = LinearLayout.LayoutParams(-1, 120).apply { setMargins(40, 0, 40, 30) }
                setOnClickListener { currentView = "LIST"; renderUI() }
            }
            listLayout.addView(backToListBtn)

            val houseOpenBtn = TextView(context).apply {
                text = "🏠 開場模式 (第 0 頁)"
                textSize = 16f
                setTextColor(if (viewingSceneIndex == -1) Colors.ACCENT_INT else Color.WHITE)
                gravity = Gravity.CENTER
                background = createBg("#374151", 20f)
                layoutParams = LinearLayout.LayoutParams(-1, 100).apply { setMargins(40, 0, 40, 30) }
                setOnClickListener { viewingSceneIndex = -1; renderUI() }
            }
            listLayout.addView(houseOpenBtn)

            val sortBtn = TextView(context).apply {
                text = "⇅ 調整幕次順序"
                textSize = 16f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = createBg("#374151", 20f)
                layoutParams = LinearLayout.LayoutParams(-1, 100).apply { setMargins(40, 0, 40, 30) }
                setOnClickListener { showReorderScenesDialog(script) }
            }
            listLayout.addView(sortBtn)

            listLayout.addView(TextView(context).apply {
                text = "提示：長按幕次即可更名"
                textSize = 12f
                setTextColor(Color.GRAY)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 10)
            })

            script.scenes.forEachIndexed { index, s ->
                val isActive = index == viewingSceneIndex
                val itemContainer = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundColor(if (isActive) Color.parseColor("#20312E81") else Color.TRANSPARENT)
                    setPadding(30, 20, 20, 20)
                    setOnClickListener { viewingSceneIndex = index; renderUI() }
                    setOnLongClickListener { showRenameSceneDialog(s); true }
                }
                val textPart = TextView(context).apply {
                    text = "Scene ${index + 1}\n${s.title}"
                    textSize = 18f
                    setTextColor(if (isActive) Colors.PRIMARY_INT else Color.GRAY)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                itemContainer.addView(textPart)
                val copyBtn = TextView(context).apply {
                    text = "⧉"
                    textSize = 18f
                    setTextColor(Color.GRAY)
                    setPadding(20, 20, 10, 20)
                    setOnClickListener {
                        val newBgm = s.bgmList.map { it.copy(id = UUID.randomUUID().toString()) }.toMutableList()
                        val newSfx = s.sfxList.map { it.copy(id = UUID.randomUUID().toString()) }.toMutableList()
                        val newScene = s.copy(id = UUID.randomUUID().toString(), title = "${s.title} (副本)", bgmList = newBgm, sfxList = newSfx)
                        script.scenes.add(index + 1, newScene)
                        saveData()
                        renderUI()
                        showToast("已複製幕次")
                    }
                }
                itemContainer.addView(copyBtn)
                listLayout.addView(itemContainer)
                listLayout.addView(View(context).apply {
                    layoutParams = LinearLayout.LayoutParams(-1, 1)
                    setBackgroundColor(Color.parseColor("#333333"))
                })
            }

            listLayout.addView(TextView(context).apply {
                text = "+ 新增幕次"
                gravity = Gravity.CENTER
                setPadding(20, 40, 20, 40)
                setTextColor(Color.GRAY)
                setOnClickListener {
                    script.scenes.add(Scene(title = "新場景", bgmList = mutableListOf(), sfxList = mutableListOf()))
                    saveData()
                    viewingSceneIndex = script.scenes.size - 1
                    renderUI()
                }
            })

            addView(listLayout)
        }
    }

    private fun showStartShowConfirmDialog(script: Script) {
        val dialog = AlertDialog.Builder(this).create()
        dialog.window?.setBackgroundDrawable(createDialogBg())
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)

        var testPlayer: android.media.MediaPlayer? = null
        var isTesting = false

        fun stopTestPlayer() {
            try {
                if (testPlayer?.isPlaying == true) testPlayer?.stop()
                testPlayer?.release()
                testPlayer = null
                isTesting = false
            } catch (e: Exception) { e.printStackTrace() }
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(50, 50, 50, 50)
            gravity = Gravity.CENTER_HORIZONTAL

            addView(TextView(context).apply {
                text = "確認開始"
                textSize = 24f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 10)
            })

            addView(TextView(context).apply {
                text = "即將播放：${globalOpeningSong?.name ?: "未知"}"
                textSize = 14f
                setTextColor(Color.LTGRAY)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 20)
            })

            val volLayout = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = createBg("#20374151", 20f)
                setPadding(30, 20, 30, 30)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(0, 0, 0, 40)
                }
            }

            // 讀取初始音量
            val startVol = if (globalOpeningSong?.useSpecificVolume == true) globalOpeningSong!!.volume else 1.0f

            val volTitle = TextView(context).apply {
                text = "開場軟體音量: ${(startVol * 100).toInt()}%"
                setTextColor(Color.parseColor("#FCD34D"))
                textSize = 14f
                setPadding(10, 0, 0, 10)
            }
            volLayout.addView(volTitle)

            val volSeek = SeekBar(context).apply {
                max = 100
                progress = (startVol * 100).toInt()
                progressTintList = ColorStateList.valueOf(Color.parseColor("#FCD34D"))
                thumbTintList = ColorStateList.valueOf(Color.WHITE)

                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, valp: Int, fromUser: Boolean) {
                        volTitle.text = "開場軟體音量: $valp%"
                        if (testPlayer != null && isTesting) {
                            val v = valp / 100f
                            try { testPlayer?.setVolume(v, v) } catch(e:Exception){}
                        }
                    }
                    override fun onStartTrackingTouch(p0: SeekBar?) {}
                    override fun onStopTrackingTouch(p0: SeekBar?) {}
                })
            }
            volLayout.addView(volSeek)

            // 測試按鈕區域 (用 Horizontal Layout 包起來，方便未來擴充)
            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = 20
                }
            }

            // ▶ 試聽按鈕
            val testBtn = TextView(context).apply {
                text = "▶ 試聽"
                textSize = 14f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = createBg("#4B5563", 15f)
                setPadding(0, 20, 0, 20)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = 10
                }
            }

            testBtn.setOnClickListener {
                if (isTesting) {
                    stopTestPlayer()
                    testBtn.text = "▶ 試聽"
                    testBtn.background = createBg("#4B5563", 15f)
                } else {
                    if (globalOpeningSong?.uriString != null) {
                        try {
                            stopTestPlayer()
                            val mp = android.media.MediaPlayer()
                            mp.setDataSource(context, Uri.parse(globalOpeningSong!!.uriString))
                            val v = volSeek.progress / 100f
                            mp.setVolume(v, v)
                            mp.setOnPreparedListener { player ->
                                if (testPlayer == player) player.start()
                            }
                            mp.setOnCompletionListener {
                                stopTestPlayer()
                                testBtn.text = "▶ 試聽"
                                testBtn.background = createBg("#4B5563", 15f)
                            }
                            mp.setOnErrorListener { _, _, _ ->
                                stopTestPlayer()
                                testBtn.text = "▶ 試聽"
                                testBtn.background = createBg("#4B5563", 15f)
                                true
                            }
                            testPlayer = mp
                            isTesting = true
                            testBtn.text = "⏹ 停止"
                            testBtn.background = createBg("#EF4444", 15f)
                            mp.prepareAsync()
                        } catch (e: Exception) {
                            stopTestPlayer()
                            showToast("試聽失敗")
                        }
                    } else {
                        showToast("未設定開場曲")
                    }
                }
            }
            btnRow.addView(testBtn)

            // 💾 儲存按鈕 (新功能)
            val saveBtn = TextView(context).apply {
                text = "💾 存音量"
                textSize = 14f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = createBg("#059669", 15f) // 綠色
                setPadding(0, 20, 0, 20)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = 10
                }

                setOnClickListener {
                    if (globalOpeningSong != null) {
                        // 1. 更新資料物件
                        globalOpeningSong!!.volume = volSeek.progress / 100f
                        globalOpeningSong!!.useSpecificVolume = true // 強制開啟「指定音量」

                        // 2. 寫入硬碟
                        saveData()

                        // 3. 回饋
                        showToast("✅ 音量已儲存：${volSeek.progress}%")

                        // 視覺回饋 (閃一下)
                        alpha = 0.5f
                        animate().alpha(1f).duration = 300
                    }
                }
            }
            btnRow.addView(saveBtn)

            volLayout.addView(btnRow)
            addView(volLayout)

            // GO 按鈕
            val btnSize = 240
            val goBtn = TextView(context).apply {
                text = "GO"
                textSize = 40f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Colors.DANGER_INT)
                    setStroke(8, Color.parseColor("#7F1D1D"))
                }
                layoutParams = LinearLayout.LayoutParams(btnSize, btnSize).apply {
                    setMargins(0, 0, 0, 30)
                }
                elevation = 30f

                setOnClickListener {
                    stopTestPlayer()
                    val finalVol = volSeek.progress / 100f
                    // 如果使用者剛剛有按儲存，這裡其實 redundant，但為了確保沒按儲存也能用當下調整的音量播，還是傳進去
                    playOpeningAndStart(script, finalVol)
                    dialog.dismiss()
                }
            }
            addView(goBtn)

            addView(TextView(context).apply {
                text = "取消"
                textSize = 16f
                setTextColor(Color.GRAY)
                setPadding(30, 20, 30, 20)
                setOnClickListener {
                    stopTestPlayer()
                    dialog.dismiss()
                }
            })
        }

        dialog.setView(container)
        dialog.setOnDismissListener { stopTestPlayer() }
        dialog.show()
    }
    private fun playWelcomeMusic(script: Script) {
        val item = script.welcomeMusic ?: return
        fadeOut {
            playingScriptId = script.id
            playingSceneIndex = -1
            isPlayingOpening = false

            if (item.useSpecificVolume) {
                bgmVolume = item.volume
            }

            if (item.uriString != null) {
                val metadata = MediaMetadata.Builder().setTitle(item.name).setArtist("迎賓模式").build()
                val mediaItem = MediaItem.Builder().setUri(Uri.parse(item.uriString)).setMediaMetadata(metadata).build()
                isDraggingSeekBar = false
                seekSuppressUntil = 0L
                progressSeekBar?.setOnSeekBarChangeListener(null)
                mediaController?.repeatMode = Player.REPEAT_MODE_ONE  // 先設模式再 setMediaItem
                mediaController?.setMediaItem(mediaItem)
                mediaController?.prepare()
                fadeIn()  // 統一使用 fadeIn()，尊重 isDucking 且與切歌淡入一致
            }
            renderUI()
        }
    }

    private fun playOpeningAndStart(script: Script,overrideVolume: Float? = null) {
        val item = globalOpeningSong ?: return
        if (item.uriString == null) {
            showToast("開場曲檔案路徑無效")
            return
        }

        if (blockingDialog != null && blockingDialog!!.isShowing) {
            // 防止重複開啟 loading dialog (如果有的話)
        } else {
            val dialog = AlertDialog.Builder(this).create()
            dialog.window?.setBackgroundDrawable(createDialogBg())
            dialog.setCancelable(false)
            dialog.setCanceledOnTouchOutside(false)

            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(80, 80, 80, 80)
                gravity = Gravity.CENTER

                addView(ProgressBar(context).apply {
                    indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
                    layoutParams = LinearLayout.LayoutParams(100, 100).apply { bottomMargin = 40 }
                })

                addView(TextView(context).apply {
                    text = "開場曲播放中..."
                    textSize = 24f
                    setTextColor(Color.WHITE)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                })

                addView(TextView(context).apply {
                    text = "請稍候，結束後將自動跳轉"
                    textSize = 14f
                    setTextColor(Color.GRAY)
                    gravity = Gravity.CENTER
                    setPadding(0, 20, 0, 0)
                })
            }
            dialog.setView(container)
            dialog.show()
            blockingDialog = dialog
        }

        fadeOut {
            playingScriptId = script.id
            playingSceneIndex = -1
            isPlayingOpening = true

            // 🔥 這裡接收剛剛傳進來的 overrideVolume
            if (overrideVolume != null) {
                bgmVolume = overrideVolume
            } else if (item.useSpecificVolume) {
                bgmVolume = item.volume
            }

            val metadata = MediaMetadata.Builder().setTitle(item.name).setArtist("開場中...").build()
            val mediaItem = MediaItem.Builder().setUri(Uri.parse(item.uriString)).setMediaMetadata(metadata).build()
            isDraggingSeekBar = false
            seekSuppressUntil = 0L
            progressSeekBar?.setOnSeekBarChangeListener(null)
            mediaController?.repeatMode = Player.REPEAT_MODE_OFF  // 先設模式再 setMediaItem
            mediaController?.setMediaItem(mediaItem)
            mediaController?.prepare()
            fadeIn()  // 淡入取代瞬間跳音量，避免爆音
            runOnUiThread { renderUI() }
        }
    }

    private fun showGlobalOpeningDialog() {
        val dialog = AlertDialog.Builder(this).create()
        dialog.window?.setBackgroundDrawable(createDialogBg())
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(50, 50, 50, 50)

            addView(TextView(context).apply { text="全域開場曲設定"; textSize=22f; setTextColor(Color.WHITE); typeface=Typeface.DEFAULT_BOLD })
            addView(TextView(context).apply { text="這首歌將應用於所有劇本的「遊戲開始」按鈕。\n播放完畢後會自動跳轉至第一幕。"; textSize=14f; setTextColor(Color.GRAY); setPadding(0,20,0,40) })

            val currentName = globalOpeningSong?.name ?: "尚未設定"
            val status = TextView(context).apply { text="目前設定：$currentName"; setTextColor(Colors.ACCENT_INT); textSize=16f; setPadding(0,0,0,30) }
            addView(status)

            val pickBtn = Button(context).apply { text="選擇音樂檔案"; setOnClickListener {
                onAudioPickedAction = { item ->
                    globalOpeningSong = item
                    globalOpeningSong?.volume = 1.0f
                    saveData()
                    dialog.dismiss()
                    showToast("全域開場曲已更新")
                }
                pickAudio.launch(arrayOf("audio/*"))
            }}
            addView(pickBtn)

            if (globalOpeningSong != null) {
                val clearBtn = TextView(context).apply {
                    text="清除設定"; setTextColor(Color.RED); gravity=Gravity.CENTER; setPadding(0,30,0,0)
                    setOnClickListener {
                        globalOpeningSong = null
                        saveData()
                        dialog.dismiss()
                        showToast("已清除")
                    }
                }
                addView(clearBtn)
            }
        }
        dialog.setView(container)
        dialog.show()
    }

    private fun createTag(label: String): TextView {
        return TextView(this).apply {
            text = label
            textSize = 10f
            setTextColor(Colors.PRIMARY_INT)
            background = createBg("#1E1B4B", 10f)
            setPadding(15, 5, 15, 5)
        }
    }

    private fun createBg(color: String, radius: Float): GradientDrawable {
        return GradientDrawable().apply { setColor(Color.parseColor(color)); cornerRadius = radius }
    }

    private fun createGradientBg(startColor: String, endColor: String, radius: Float): GradientDrawable {
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(Color.parseColor(startColor), Color.parseColor(endColor))).apply { cornerRadius = radius }
    }

    private fun createSectionHeader(eng: String, chn: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(10, 60, 10, 20)
            gravity = Gravity.BOTTOM
            addView(TextView(context).apply { text = eng; textSize = 12f; setTextColor(Colors.PRIMARY_INT); typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.1f })
            addView(TextView(context).apply { text = chn; textSize = 16f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD; setPadding(15,0,0,0) })
        }
    }

    private fun createRipple(): RippleDrawable = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#33FFFFFF")), null, null)
    private fun showToast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun createDialogBg(): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Colors.BG_CARD_INT)
            cornerRadius = 40f
            setStroke(2, Color.parseColor("#4B5563"))
        }
    }

    private fun showCustomDialog(title: String, view: View, positiveText: String, onPositive: () -> Unit, neutralText: String? = null, onNeutral: (() -> Unit)? = null) {
        val dialog = AlertDialog.Builder(this).create()
        dialog.window?.setBackgroundDrawable(createDialogBg())

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(60, 60, 60, 40)
            addView(TextView(context).apply {
                text = title; textSize=20f; setTextColor(Color.WHITE); typeface=Typeface.DEFAULT_BOLD; setPadding(0,0,0,40)
            })
            addView(view)

            val btns = LinearLayout(context).apply {
                gravity = Gravity.END; setPadding(0,50,0,0)
                if (neutralText != null) {
                    addView(TextView(context).apply {
                        text = neutralText; textSize=16f; setTextColor(Colors.DANGER_INT); setPadding(30,20,30,20)
                        setOnClickListener { onNeutral?.invoke(); dialog.dismiss() }
                    })
                }
                addView(TextView(context).apply {
                    text = "取消"; textSize=16f; setTextColor(Color.GRAY); setPadding(30,20,30,20)
                    setOnClickListener { dialog.dismiss() }
                })
                addView(TextView(context).apply {
                    text = positiveText; textSize=16f; setTextColor(Colors.PRIMARY_INT); setPadding(30,20,0,20)
                    setOnClickListener { onPositive(); dialog.dismiss() }
                })
            }
            addView(btns)
        }
        dialog.setView(container)
        dialog.show()
    }

    private fun compressAudioFiles() {
        // 收集所有音檔（計算總數），並挑出 WAV 檔（按 URI 分組）
        var totalAudioCount = 0
        val wavMap = mutableMapOf<String, MutableList<AudioItem>>()
        fun collect(item: AudioItem) {
            val uri = item.uriString ?: return
            val path = Uri.parse(uri).path ?: return
            if (!File(path).exists()) return
            totalAudioCount++
            if (path.endsWith(".wav", ignoreCase = true))
                wavMap.getOrPut(uri) { mutableListOf() }.add(item)
        }
        scripts.forEach { script ->
            script.welcomeMusic?.let { collect(it) }
            script.scenes.forEach { scene ->
                scene.bgmList.forEach { collect(it) }
                scene.sfxList.forEach { collect(it) }
            }
        }

        if (wavMap.isEmpty()) {
            showCompressResultDialog(emptyList(), emptyList(), totalAudioCount)
            return
        }

        // 進度 Dialog
        val progressDialog = AlertDialog.Builder(this).create()
        progressDialog.setCancelable(false)
        progressDialog.window?.setBackgroundDrawable(createDialogBg())
        val progressText = TextView(this).apply {
            textSize = 15f; setTextColor(Color.WHITE); setPadding(60, 60, 60, 60); gravity = Gravity.CENTER
        }
        progressDialog.setView(progressText)
        progressDialog.show()

        val entries = wavMap.entries.toList()
        // successLines: "檔名\tbefore\tafter"，failLines: "檔名"
        val successLines = mutableListOf<Triple<String, Long, Long>>()
        val failLines = mutableListOf<String>()

        lifecycleScope.launch(Dispatchers.IO) {
            entries.forEachIndexed { index, (uri, items) ->
                val srcFile = File(Uri.parse(uri).path!!)
                withContext(Dispatchers.Main) {
                    progressText.text = "壓縮中 ${index + 1} / ${entries.size}\n${srcFile.name}"
                }
                val sizeBefore = srcFile.length()
                val outFile = File(srcFile.parent, "${srcFile.nameWithoutExtension}.m4a")
                if (transcodeToAAC(srcFile, outFile)) {
                    val newUri = Uri.fromFile(outFile).toString()
                    withContext(Dispatchers.Main) { items.forEach { it.uriString = newUri } }
                    srcFile.delete()
                    successLines.add(Triple(srcFile.nameWithoutExtension, sizeBefore, outFile.length()))
                } else {
                    failLines.add(srcFile.nameWithoutExtension)
                }
            }
            withContext(Dispatchers.Main) {
                saveData()
                progressDialog.dismiss()
                showCompressResultDialog(successLines, failLines, totalAudioCount)
            }
        }
    }

    private fun showCompressResultDialog(
        successList: List<Triple<String, Long, Long>>,  // name, sizeBefore, sizeAfter
        failList: List<String>,
        totalAudioCount: Int
    ) {
        fun mb(bytes: Long) = "%.1f MB".format(bytes / 1024f / 1024f)
        val totalBefore = successList.sumOf { it.second }
        val totalAfter  = successList.sumOf { it.third }
        val savedMB = (totalBefore - totalAfter) / 1024f / 1024f

        val dialog = AlertDialog.Builder(this).create()
        dialog.window?.setBackgroundDrawable(createDialogBg())
        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(60, 60, 60, 60)

            addView(TextView(context).apply {
                text = "壓縮結果"
                textSize = 20f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER; setPadding(0, 0, 0, 24)
            })

            // 摘要
            val wavTotal = successList.size + failList.size
            val allOk = failList.isEmpty()
            addView(TextView(context).apply {
                text = "共掃描 $totalAudioCount 個音檔，其中 $wavTotal 個 WAV"
                textSize = 13f; setTextColor(Color.GRAY)
                gravity = Gravity.CENTER; setPadding(0, 0, 0, 6)
            })
            addView(TextView(context).apply {
                text = if (wavTotal == 0) "無需壓縮" else "成功 ${successList.size} 個　失敗 ${failList.size} 個"
                textSize = 15f
                setTextColor(Color.parseColor(if (allOk) "#10B981" else "#F59E0B"))
                gravity = Gravity.CENTER; setPadding(0, 0, 0, 6)
            })
            if (successList.isNotEmpty()) {
                addView(TextView(context).apply {
                    text = "共節省 %.1f MB".format(savedMB)
                    textSize = 13f; setTextColor(Color.LTGRAY)
                    gravity = Gravity.CENTER; setPadding(0, 0, 0, 24)
                })
            }

            // 成功列表
            successList.forEach { (name, before, after) ->
                addView(TextView(context).apply {
                    text = "✅  $name\n      ${mb(before)}  →  ${mb(after)}"
                    textSize = 13f; setTextColor(Color.WHITE)
                    setPadding(0, 8, 0, 8)
                })
            }

            // 失敗列表
            if (failList.isNotEmpty()) {
                addView(View(context).apply {
                    layoutParams = LinearLayout.LayoutParams(-1, 1).apply { topMargin = 16; bottomMargin = 16 }
                    setBackgroundColor(Color.parseColor("#374151"))
                })
                failList.forEach { name ->
                    addView(TextView(context).apply {
                        text = "❌  $name\n      格式不支援（需 16-bit PCM WAV）"
                        textSize = 13f; setTextColor(Color.parseColor("#F87171"))
                        setPadding(0, 8, 0, 8)
                    })
                }
            }

            addView(TextView(context).apply {
                text = "確定"
                textSize = 16f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
                background = createBg("#374151", 20f)
                setPadding(0, 24, 0, 24)
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = 32 }
                setOnClickListener { dialog.dismiss() }
            })
        }
        scroll.addView(container)
        dialog.setView(scroll)
        dialog.show()
    }

    /** WAV (PCM) → AAC 128kbps M4A，使用 Android 原生 MediaCodec，在 IO 執行緒呼叫 */
    /**
     * WAV (16-bit PCM) → AAC 128kbps M4A
     * 直接解析 WAV header，不依賴 MediaExtractor（MediaExtractor 在部分 OEM ROM 對 WAV 支援不穩定）
     */
    private fun transcodeToAAC(inputFile: File, outputFile: File): Boolean {
        // 第一步：解析 WAV header，取得 sampleRate / channels / dataOffset
        // Triple<sampleRate, channels, dataOffset>，失敗回傳 null
        val wavInfo = parseWavInfo(inputFile) ?: return false
        val (wavSampleRate, wavChannels, wavDataOffset) = wavInfo

        // 第二步：用 FileInputStream 讀 PCM，透過 MediaCodec 編成 AAC，寫入 M4A
        var encoder: android.media.MediaCodec? = null
        var muxer: android.media.MediaMuxer? = null
        var muxStarted = false
        val fis = java.io.FileInputStream(inputFile)
        return try {
            fis.skip(wavDataOffset)
            val bytesPerFrame = wavChannels * 2  // 16-bit = 2 bytes per sample per channel

            val encFmt = android.media.MediaFormat.createAudioFormat(
                android.media.MediaFormat.MIMETYPE_AUDIO_AAC, wavSampleRate, wavChannels
            ).apply {
                setInteger(android.media.MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(android.media.MediaFormat.KEY_AAC_PROFILE,
                    android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            }
            encoder = android.media.MediaCodec.createEncoderByType(android.media.MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder.configure(encFmt, null, null, android.media.MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            muxer = android.media.MediaMuxer(outputFile.absolutePath,
                android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val info = android.media.MediaCodec.BufferInfo()
            var inputEOS = false; var outputEOS = false
            var muxTrack = -1; var totalBytes = 0L
            val TIMEOUT = 10_000L

            while (!outputEOS) {
                if (!inputEOS) {
                    val inIdx = encoder.dequeueInputBuffer(TIMEOUT)
                    if (inIdx >= 0) {
                        val buf = encoder.getInputBuffer(inIdx)!!; buf.clear()
                        val pcm = ByteArray(minOf(4096 * bytesPerFrame, buf.remaining()))
                        val n = fis.read(pcm)
                        if (n <= 0) {
                            encoder.queueInputBuffer(inIdx, 0, 0, 0,
                                android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEOS = true
                        } else {
                            buf.put(pcm, 0, n)
                            val pts = totalBytes * 1_000_000L / (wavSampleRate.toLong() * bytesPerFrame)
                            encoder.queueInputBuffer(inIdx, 0, n, pts, 0)
                            totalBytes += n
                        }
                    }
                }
                val outIdx = encoder.dequeueOutputBuffer(info, TIMEOUT)
                when {
                    outIdx == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        muxTrack = muxer.addTrack(encoder.outputFormat); muxer.start(); muxStarted = true
                    }
                    outIdx >= 0 -> {
                        val isConfig = (info.flags and android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (muxStarted && info.size > 0 && !isConfig)
                            muxer.writeSampleData(muxTrack, encoder.getOutputBuffer(outIdx)!!, info)
                        encoder.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputEOS = true
                    }
                }
            }
            outputFile.length() > 0L
        } catch (e: Exception) {
            e.printStackTrace(); false
        } finally {
            try { fis.close() } catch (_: Exception) {}
            try { encoder?.stop(); encoder?.release() } catch (_: Exception) {}
            try { if (muxStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            if (!outputFile.exists() || outputFile.length() == 0L) outputFile.delete()
        }
    }

    /** 解析 WAV header，回傳 Triple(sampleRate, channels, dataOffset)，無效或非 16-bit 回傳 null */
    private fun parseWavInfo(file: File): Triple<Int, Int, Long>? {
        return try {
            file.inputStream().use { stream ->
                val h = ByteArray(12); stream.read(h)
                if (String(h, 0, 4) != "RIFF" || String(h, 8, 4) != "WAVE") return null
                var sr = 0; var ch = 0; var bps = 16; var off = 12L
                while (true) {
                    val id = ByteArray(4); if (stream.read(id) < 4) return null
                    val sz = ByteArray(4); stream.read(sz); off += 8
                    val csz = (sz[0].toLong() and 0xFF) or ((sz[1].toLong() and 0xFF) shl 8) or
                              ((sz[2].toLong() and 0xFF) shl 16) or ((sz[3].toLong() and 0xFF) shl 24)
                    when (String(id)) {
                        "fmt " -> {
                            val fmt = ByteArray(csz.toInt()); stream.read(fmt); off += csz
                            ch  = (fmt[2].toInt() and 0xFF) or ((fmt[3].toInt() and 0xFF) shl 8)
                            sr  = (fmt[4].toInt() and 0xFF) or ((fmt[5].toInt() and 0xFF) shl 8) or
                                  ((fmt[6].toInt() and 0xFF) shl 16) or ((fmt[7].toInt() and 0xFF) shl 24)
                            bps = (fmt[14].toInt() and 0xFF) or ((fmt[15].toInt() and 0xFF) shl 8)
                        }
                        "data" -> {
                            if (bps != 16) return null  // 僅支援標準 16-bit PCM
                            return Triple(sr, ch, off)  // off 此時指向 PCM 資料起點
                        }
                        else -> { stream.skip(csz); off += csz }
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                null
            }
        } catch (e: Exception) { e.printStackTrace(); null }
    }

    private fun showBackupDialog() {
        val dialog = AlertDialog.Builder(this).create()
        dialog.window?.setBackgroundDrawable(createDialogBg())

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(60, 60, 60, 60)

            addView(TextView(context).apply {
                text = "母機備份中心"
                textSize = 22f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            })

            addView(TextView(context).apply {
                text = "Ver: $APP_VERSION"
                textSize = 12f
                setTextColor(Color.GRAY)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 10)
            })

            addView(TextView(context).apply {
                text = "↻ 檢查版本更新"
                textSize = 13f
                setTextColor(Color.parseColor("#818CF8"))
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 40)
                setOnClickListener {
                    dialog.dismiss()
                    checkForUpdateManually()
                }
            })

            // 完整母檔（含歌曲）
            val exportFullBtn = TextView(context).apply {
                text = "匯出完整母檔 (含音樂)"
                textSize = 18f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = createBg("#10B981", 20f)
                setPadding(0, 35, 0, 35)
                layoutParams = LinearLayout.LayoutParams(-1,-2).apply { topMargin=40 }
                setOnClickListener {
                    dialog.dismiss()
                    val fileName = "Spotlight_Mother_${SimpleDateFormat("MMdd").format(Date())}.zip"
                    exportFullPackage.launch(fileName)
                }
            }
            addView(exportFullBtn)

            addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(-1, 30) })

            val importFullBtn = TextView(context).apply {
                text = "匯入完整母檔 (含音樂)"
                textSize = 18f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = createBg("#3B82F6", 20f)
                setPadding(0, 35, 0, 35)
                layoutParams = LinearLayout.LayoutParams(-1,-2).apply { topMargin=0 }
                setOnClickListener {
                    dialog.dismiss()
                    importFullPackage.launch(arrayOf("application/zip"))
                }
            }
            addView(importFullBtn)

            addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(-1, 60) })

            // 無線傳輸
            addView(TextView(context).apply { text = "無線傳輸 (同 WiFi / 熱點)"; setTextColor(Color.GRAY); gravity = Gravity.CENTER; setPadding(0,0,0,10) })
            addView(TextView(context).apply {
                text = "無線傳送劇本給其他裝置"
                textSize = 18f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = createBg("#0EA5E9", 20f)
                setPadding(0, 35, 0, 35)
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                setOnClickListener { dialog.dismiss(); showWifiSendDialog() }
            })
            addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(-1, 30) })
            addView(TextView(context).apply {
                text = "從其他裝置接收劇本"
                textSize = 18f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = createBg("#7C3AED", 20f)
                setPadding(0, 35, 0, 35)
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                setOnClickListener { dialog.dismiss(); showWifiReceiveDialog() }
            })

            addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(-1, 30) })

            addView(TextView(context).apply {
                text = "☁ 線上音樂庫下載"
                textSize = 18f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = createBg("#6366F1", 20f)
                setPadding(0, 35, 0, 35)
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                setOnClickListener { dialog.dismiss(); showOnlineLibraryDialog() }
            })

            addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(-1, 60) })

            // 傳統純 JSON
            addView(TextView(context).apply { text = "僅文字結構 (不含音樂)"; setTextColor(Color.GRAY); gravity = Gravity.CENTER; setPadding(0,0,0,10) })

            val exportJsonBtn = TextView(context).apply {
                text = "匯出純 JSON"
                textSize = 16f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = createBg("#6B7280", 20f)
                setPadding(0, 20, 0, 20)
                setOnClickListener { dialog.dismiss(); exportJsonLauncher.launch("backup.json") }
            }
            addView(exportJsonBtn)

            addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(-1, 30) })

            val importJsonBtn = TextView(context).apply {
                text = "匯入純 JSON"
                textSize = 16f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = createBg("#6B7280", 20f)
                setPadding(0, 20, 0, 20)
                setOnClickListener { dialog.dismiss(); importJsonLauncher.launch(arrayOf("application/json")) }
            }
            addView(importJsonBtn)

            addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(-1, 60) })

            addView(TextView(context).apply {
                text = "劇本管理"
                setTextColor(Color.GRAY)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 10)
            })

            val reorderScriptsBtn = TextView(context).apply {
                text = "⇅ 調整劇本順序"
                textSize = 16f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = createBg("#6B7280", 20f)
                setPadding(0, 20, 0, 20)
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                setOnClickListener { dialog.dismiss(); showReorderScriptsDialog() }
            }
            addView(reorderScriptsBtn)

            addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(-1, 60) })

            addView(TextView(context).apply {
                text = "音檔工具"
                setTextColor(Color.GRAY)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 10)
            })

            val compressBtn = TextView(context).apply {
                text = "壓縮音檔 (WAV → AAC)"
                textSize = 16f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = createBg("#F59E0B", 20f)
                setPadding(0, 20, 0, 20)
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                setOnClickListener { dialog.dismiss(); compressAudioFiles() }
            }
            addView(compressBtn)

            addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(-1, 60) })

            val closeBtn = TextView(context).apply {
                text = "關閉"
                textSize = 16f
                setTextColor(Color.GRAY)
                gravity = Gravity.CENTER
                setPadding(20, 20, 20, 20)
                setOnClickListener { dialog.dismiss() }
            }
            addView(closeBtn)
        }
        val scroll = ScrollView(this)
        scroll.addView(container)
        dialog.setView(scroll)
        dialog.show()
    }

    private fun showScriptMenu(script: Script) {
        val dialog = AlertDialog.Builder(this).create()
        dialog.window?.setBackgroundDrawable(createDialogBg())
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(40,40,40,40)

            val opts = listOf("修改標題", "複製劇本", "無線傳送此劇本", "☁ 發布到雲端", "刪除劇本")
            opts.forEachIndexed { i, s ->
                addView(TextView(context).apply {
                    text=s; textSize=18f
                    setTextColor(if (i == 3) Color.parseColor("#818CF8") else Color.WHITE)
                    setPadding(0,30,0,30)
                    setOnClickListener {
                        dialog.dismiss()
                        when(i) {
                            0 -> showEditScriptDialog(script)
                            1 -> {
                                val newScenes = script.scenes.map { scene ->
                                    val newBgm = scene.bgmList.map { it.copy(id = UUID.randomUUID().toString()) }.toMutableList()
                                    val newSfx = scene.sfxList.map { it.copy(id = UUID.randomUUID().toString()) }.toMutableList()
                                    scene.copy(id = UUID.randomUUID().toString(), bgmList = newBgm, sfxList = newSfx)
                                }.toMutableList()

                                val newScript = script.copy(
                                    id = UUID.randomUUID().toString(),
                                    name = "${script.name} (副本)",
                                    scenes = newScenes,
                                    welcomeMusic = script.welcomeMusic?.copy(id = UUID.randomUUID().toString())
                                )

                                scripts.add(0, newScript)
                                saveData()
                                filterScripts()
                                renderUI()
                                showToast("已複製劇本")
                            }
                            2 -> showWifiSendDialog(preselectedScript = script)
                            3 -> showPublishScriptDialog(script)
                            4 -> {
                                showCustomDialog("刪除確認", TextView(context).apply { text="確定要刪除這個劇本嗎？刪除無法還原。"; setTextColor(Color.GRAY) }, "確定刪除", {
                                    scripts.remove(script)
                                    saveData()
                                    cleanupOrphanAudioFiles()
                                    filterScripts()
                                    renderUI()
                                })
                            }
                        }
                    }
                })
                if(i < opts.size-1) addView(View(context).apply { layoutParams=LinearLayout.LayoutParams(-1,1); setBackgroundColor(Color.parseColor("#333333")) })
            }
        }
        dialog.setView(container)
        dialog.show()
    }

    private fun showReorderTracksDialog(scene: Scene) {
        val dialog = AlertDialog.Builder(this).create()
        dialog.window?.setBackgroundDrawable(createDialogBg())

        // 記錄播放中的歌曲 ID，關閉時用來修正 playingBgmIndex
        val playingSongId = if (isPlayingMatch(viewingScript?.id ?: "", viewingSceneIndex))
            scene.bgmList.getOrNull(playingBgmIndex)?.id else null

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 40, 40, 40)
            addView(TextView(context).apply { text="調整歌曲順序"; textSize=20f; setTextColor(Color.WHITE); typeface=Typeface.DEFAULT_BOLD; setPadding(0,0,0,30) })

            val scroll = ScrollView(context).apply { layoutParams = LinearLayout.LayoutParams(-1, 800) }
            val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

            fun refreshList() {
                list.removeAllViews()
                scene.bgmList.forEachIndexed { i, item ->
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(20, 20, 20, 20)
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    row.addView(TextView(context).apply { text="${i+1}. ${item.name}"; textSize=16f; setTextColor(Color.WHITE); layoutParams=LinearLayout.LayoutParams(0,-2,1f) })

                    val up = TextView(context).apply { text="▲"; textSize=18f; setTextColor(Color.GRAY); setPadding(20,10,20,10); setOnClickListener {
                        if (i > 0) { Collections.swap(scene.bgmList, i, i-1); saveData(); refreshList() }
                    }}
                    val down = TextView(context).apply { text="▼"; textSize=18f; setTextColor(Color.GRAY); setPadding(20,10,20,10); setOnClickListener {
                        if (i < scene.bgmList.size-1) { Collections.swap(scene.bgmList, i, i+1); saveData(); refreshList() }
                    }}
                    row.addView(up); row.addView(down)
                    list.addView(row)
                    list.addView(View(context).apply { layoutParams=LinearLayout.LayoutParams(-1,1); setBackgroundColor(Color.parseColor("#333333")) })
                }
            }
            refreshList()

            scroll.addView(list)
            addView(scroll)

            val doneBtn = TextView(context).apply {
                text = "完成"; textSize=18f; setTextColor(Colors.PRIMARY_INT); gravity=Gravity.END; setPadding(0,30,20,0)
                setOnClickListener {
                    // 根據歌曲 ID 修正 playingBgmIndex，避免 🔊 指示器和 autoNext 指到錯誤曲目
                    playingSongId?.let { id ->
                        val newIdx = scene.bgmList.indexOfFirst { it.id == id }
                        if (newIdx != -1) playingBgmIndex = newIdx
                    }
                    renderUI(); dialog.dismiss()
                }
            }
            addView(doneBtn)
        }
        dialog.setView(container)
        dialog.show()
    }

    private fun showReorderScenesDialog(script: Script) {
        val dialog = AlertDialog.Builder(this).create()
        dialog.window?.setBackgroundDrawable(createDialogBg())

        // 記錄目前觀看和播放中的幕次 ID，關閉時用來修正 index
        val viewingSceneId = script.scenes.getOrNull(viewingSceneIndex)?.id
        val playingSceneId = if (playingScriptId == script.id) script.scenes.getOrNull(playingSceneIndex)?.id else null

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 40, 40, 40)
            addView(TextView(context).apply { text="調整幕次順序"; textSize=20f; setTextColor(Color.WHITE); typeface=Typeface.DEFAULT_BOLD; setPadding(0,0,0,30) })

            val scroll = ScrollView(context).apply { layoutParams = LinearLayout.LayoutParams(-1, 800) }
            val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

            fun refreshList() {
                list.removeAllViews()
                script.scenes.forEachIndexed { i, s ->
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(20, 20, 20, 20)
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    row.addView(TextView(context).apply { text="${i+1}. ${s.title}"; textSize=16f; setTextColor(Color.WHITE); layoutParams=LinearLayout.LayoutParams(0,-2,1f) })

                    val up = TextView(context).apply { text="▲"; textSize=18f; setTextColor(Color.GRAY); setPadding(20,10,20,10); setOnClickListener {
                        if (i > 0) { Collections.swap(script.scenes, i, i-1); saveData(); refreshList() }
                    }}
                    val down = TextView(context).apply { text="▼"; textSize=18f; setTextColor(Color.GRAY); setPadding(20,10,20,10); setOnClickListener {
                        if (i < script.scenes.size-1) { Collections.swap(script.scenes, i, i+1); saveData(); refreshList() }
                    }}
                    row.addView(up); row.addView(down)
                    list.addView(row)
                    list.addView(View(context).apply { layoutParams=LinearLayout.LayoutParams(-1,1); setBackgroundColor(Color.parseColor("#333333")) })
                }
            }
            refreshList()

            scroll.addView(list)
            addView(scroll)

            val doneBtn = TextView(context).apply {
                text = "完成"; textSize=18f; setTextColor(Colors.PRIMARY_INT); gravity=Gravity.END; setPadding(0,30,20,0)
                setOnClickListener {
                    // 根據幕次 ID 修正 viewingSceneIndex，避免排序後被踢回第一幕
                    viewingSceneIndex = viewingSceneId?.let { id ->
                        script.scenes.indexOfFirst { it.id == id }.takeIf { it != -1 }
                    } ?: 0
                    // 同步修正 playingSceneIndex，避免 autoNext 切到錯誤幕次
                    playingSceneId?.let { id ->
                        val newIdx = script.scenes.indexOfFirst { it.id == id }
                        if (newIdx != -1) playingSceneIndex = newIdx
                    }
                    renderUI(); dialog.dismiss()
                }
            }
            addView(doneBtn)
        }
        dialog.setView(container)
        dialog.show()
    }

    private fun showReorderScriptsDialog() {
        val dialog = AlertDialog.Builder(this).create()
        dialog.window?.setBackgroundDrawable(createDialogBg())

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 40, 40, 40)
            addView(TextView(context).apply { text="調整劇本順序"; textSize=20f; setTextColor(Color.WHITE); typeface=Typeface.DEFAULT_BOLD; setPadding(0,0,0,30) })

            val scroll = ScrollView(context).apply { layoutParams = LinearLayout.LayoutParams(-1, 800) }
            val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

            fun refreshList() {
                list.removeAllViews()
                scripts.forEachIndexed { i, s ->
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(20, 20, 20, 20)
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    row.addView(TextView(context).apply { text="${i+1}. ${s.name}"; textSize=16f; setTextColor(Color.WHITE); layoutParams=LinearLayout.LayoutParams(0,-2,1f) })

                    val up = TextView(context).apply { text="▲"; textSize=18f; setTextColor(Color.GRAY); setPadding(20,10,20,10); setOnClickListener {
                        if (i > 0) { Collections.swap(scripts, i, i-1); saveData(); filterScripts(); refreshList() }
                    }}
                    val down = TextView(context).apply { text="▼"; textSize=18f; setTextColor(Color.GRAY); setPadding(20,10,20,10); setOnClickListener {
                        if (i < scripts.size-1) { Collections.swap(scripts, i, i+1); saveData(); filterScripts(); refreshList() }
                    }}
                    row.addView(up); row.addView(down)
                    list.addView(row)
                    list.addView(View(context).apply { layoutParams=LinearLayout.LayoutParams(-1,1); setBackgroundColor(Color.parseColor("#333333")) })
                }
            }
            refreshList()

            scroll.addView(list)
            addView(scroll)

            val doneBtn = TextView(context).apply {
                text = "完成"; textSize=18f; setTextColor(Colors.PRIMARY_INT); gravity=Gravity.END; setPadding(0,30,20,0)
                setOnClickListener { renderUI(); dialog.dismiss() }
            }
            addView(doneBtn)
        }
        dialog.setView(container)
        dialog.show()
    }

    private fun showRenameSceneDialog(scene: Scene) {
        val input = EditText(this).apply { setText(scene.title); setTextColor(Color.WHITE); background = createBg("#374151", 10f); setPadding(30,20,30,20) }
        showCustomDialog("更名幕次", input, "確定", { scene.title = input.text.toString(); saveData(); renderUI() })
    }

    private fun showEditItemDialog(item: AudioItem, list: MutableList<AudioItem>) {
        val contentScroll = ScrollView(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, 0)
        }
        contentScroll.addView(content)

        val input = EditText(this).apply {
            setText(item.name)
            setTextColor(Color.WHITE)
            background = createBg("#374151", 10f)
            setPadding(30,20,30,20)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 40 }
        }
        content.addView(input)

        val volContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createBg("#20374151", 15f) // 給個底色區分
            setPadding(20, 20, 20, 20)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 40 }
        }

        // 開關：是否指定音量
        val useVolSwitch = Switch(this).apply {
            text = "指定此首預設音量"
            isChecked = item.useSpecificVolume
            setTextColor(if(isChecked) Color.WHITE else Color.GRAY)
            textSize = 16f

            // 顏色設定 (紫色系)
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf(-android.R.attr.state_checked))
            thumbTintList = ColorStateList(states, intArrayOf(Color.parseColor("#818CF8"), Color.GRAY))
            trackTintList = ColorStateList(states, intArrayOf(Color.parseColor("#4338CA"), Color.DKGRAY))
        }
        volContainer.addView(useVolSwitch)

        // 音量標題
        val volTitle = TextView(this).apply {
            text = if(item.useSpecificVolume) "音量: ${(item.volume * 100).toInt()}%" else "音量: 繼承前首 (不調整)"
            setTextColor(if(item.useSpecificVolume) Color.parseColor("#818CF8") else Color.GRAY)
            textSize = 14f
            setPadding(10, 20, 0, 10)
        }
        volContainer.addView(volTitle)

        // 音量拉桿
        val volSeek = SeekBar(this).apply {
            max = 100
            progress = (item.volume * 100).toInt()
            isEnabled = item.useSpecificVolume // 依據開關狀態啟用/停用

            progressTintList = ColorStateList.valueOf(Color.parseColor("#818CF8"))
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setPadding(20, 0, 20, 10)

            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, valp: Int, u: Boolean) {
                    if(u) {
                        volTitle.text = "音量: $valp%"
                        item.volume = valp / 100f
                    }
                }
                override fun onStartTrackingTouch(p0: SeekBar?) {}
                override fun onStopTrackingTouch(p0: SeekBar?) {}
            })
        }
        volContainer.addView(volSeek)

        // 開關連動邏輯
        useVolSwitch.setOnCheckedChangeListener { _, isChecked ->
            item.useSpecificVolume = isChecked
            volSeek.isEnabled = isChecked

            // 視覺回饋更新
            if (isChecked) {
                useVolSwitch.setTextColor(Color.WHITE)
                volTitle.text = "音量: ${volSeek.progress}%"
                volTitle.setTextColor(Color.parseColor("#818CF8"))
                volSeek.progressTintList = ColorStateList.valueOf(Color.parseColor("#818CF8"))
                volSeek.thumbTintList = ColorStateList.valueOf(Color.WHITE)
            } else {
                useVolSwitch.setTextColor(Color.GRAY)
                volTitle.text = "音量: 繼承前首 (不調整)"
                volTitle.setTextColor(Color.GRAY)
                volSeek.progressTintList = ColorStateList.valueOf(Color.GRAY)
                volSeek.thumbTintList = ColorStateList.valueOf(Color.GRAY)
            }
        }

        content.addView(volContainer)

        // ... 在 showEditItemDialog 裡面 ...

// +++++++++++++ [修改] 自動切換開關 (含顏色狀態設定) +++++++++++++
        val autoNextSwitch = Switch(this).apply {
            text = "播放完畢後自動切下一首/下一幕"
            isChecked = item.autoNext
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(10, 20, 0, 20)

            // 定義狀態：[被勾選], [未被勾選]
            val states = arrayOf(
                intArrayOf(android.R.attr.state_checked), // 狀態：開
                intArrayOf(-android.R.attr.state_checked) // 狀態：關
            )

            // 定義圓鈕 (Thumb) 的顏色
            val thumbColors = intArrayOf(
                Color.parseColor("#818CF8"), // 開：亮紫色 (你的主題色)
                Color.parseColor("#9CA3AF")  // 關：灰色 (明顯變暗)
            )

            // 定義軌道 (Track) 的顏色
            val trackColors = intArrayOf(
                Color.parseColor("#4338CA"), // 開：深紫色
                Color.parseColor("#374151")  // 關：深灰色 (接近背景色)
            )

            // 套用顏色設定
            thumbTintList = ColorStateList(states, thumbColors)
            trackTintList = ColorStateList(states, trackColors)

            setOnCheckedChangeListener { _, isChecked ->
                item.autoNext = isChecked
            }
        }
        content.addView(autoNextSwitch)
// ++++++++++++++++++++++++++++++++++++++++++++++++++++++++++

        val instantPlaySwitch = Switch(this).apply {
            text = "直接切換（不漸弱漸強）"
            isChecked = item.instantPlay
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(10, 0, 0, 20)

            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf(-android.R.attr.state_checked))
            thumbTintList = ColorStateList(states, intArrayOf(Color.parseColor("#818CF8"), Color.parseColor("#9CA3AF")))
            trackTintList = ColorStateList(states, intArrayOf(Color.parseColor("#4338CA"), Color.parseColor("#374151")))

            setOnCheckedChangeListener { _, isChecked -> item.instantPlay = isChecked }
        }
        content.addView(instantPlaySwitch)

        showCustomDialog("編輯項目", contentScroll, "儲存", {
            item.name = input.text.toString()
            saveData()
            renderUI()
        }, "刪除") {
            showCustomDialog("刪除確認", TextView(this).apply {
                text = "確定要刪除 ${item.name} 嗎？\n刪除無法還原。"
                setTextColor(Color.GRAY)
                textSize = 16f
            }, "確定刪除", {
                list.remove(item)
                if (viewingScript?.welcomeMusic == item) viewingScript?.welcomeMusic = null
                saveData()
                cleanupOrphanAudioFiles()
                renderUI()
            })
        }
    }

    private fun showEditScriptDialog(script: Script) {
        val input = EditText(this).apply { setText(script.name); setTextColor(Color.WHITE); background = createBg("#374151", 10f); setPadding(30,20,30,20) }
        showCustomDialog("編輯劇本名稱", input, "儲存", { script.name = input.text.toString(); saveData(); renderUI() })
    }

    private fun showSceneOptionsDialog(script: Script, scene: Scene) {
        val dialog = AlertDialog.Builder(this).create()
        dialog.window?.setBackgroundDrawable(createDialogBg())
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(40,40,40,40)

            val opts = listOf("修改標題", "刪除此幕")
            opts.forEachIndexed { i, s ->
                addView(TextView(context).apply {
                    text=s; textSize=18f; setTextColor(Color.WHITE); setPadding(0,30,0,30)
                    setOnClickListener {
                        dialog.dismiss()
                        if (i==0) showRenameSceneDialog(scene)
                        else {
                            if (script.scenes.size > 1) {
                                showCustomDialog("刪除確認", TextView(context).apply {
                                    text="確定要刪除此幕嗎？\n刪除無法還原。"
                                    setTextColor(Color.GRAY)
                                    textSize = 16f
                                }, "確定刪除", {
                                    script.scenes.removeAt(viewingSceneIndex)
                                    if(viewingSceneIndex >= script.scenes.size) viewingSceneIndex=script.scenes.size-1
                                    saveData()
                                    cleanupOrphanAudioFiles()
                                    renderUI()
                                })
                            }
                            else showToast("至少要保留一幕")
                        }
                    }
                })
                if(i < opts.size-1) addView(View(context).apply { layoutParams=LinearLayout.LayoutParams(-1,1); setBackgroundColor(Color.parseColor("#333333")) })
            }
        }
        dialog.setView(container)
        dialog.show()
    }

    private fun isAudioFileValid(item: AudioItem): Boolean {
        val path = item.uriString?.let { Uri.parse(it).path } ?: return false
        return File(path).exists()
    }

    private fun isPlayingMatch(scriptId: String, sceneIdx: Int): Boolean = playingScriptId == scriptId && playingSceneIndex == sceneIdx

    private fun playMusic(scriptId: String, sceneIdx: Int, bgmIdx: Int) {
        val script = scripts.find { it.id == scriptId } ?: return
        val scene = script.scenes.getOrNull(sceneIdx) ?: return
        val bgm = scene.bgmList.getOrNull(bgmIdx) ?: return

        // 換歌時清除拖曳狀態與 suppress，但保留 listener（listener 在 renderUI 建立，refreshTrackSelection 不會重建）
        isDraggingSeekBar = false
        seekSuppressUntil = 0L
        pendingSeekMs = -1L

        val doLoad = {
            playingScriptId = scriptId
            playingSceneIndex = sceneIdx
            playingBgmIndex = bgmIdx
            isPlayingOpening = false

            if (bgm.useSpecificVolume) {
                bgmVolume = bgm.volume
            }
            if (bgm.uriString != null) {
                loadAndPlay(Uri.parse(bgm.uriString), bgm.name, scene.title, bgm.autoNext, bgm.instantPlay)
            }
            runOnUiThread { refreshTrackSelection() }
        }

        // 淡出由「現在正在播的歌」決定，淡入由「新歌」決定（各管各的 fade）
        val skipFadeOut = getCurrentBgmItem()?.instantPlay == true
        if (skipFadeOut) doLoad() else fadeOut(doLoad)
    }

    private fun updatePlayerVolume() {
        // bgmVolume 在 playMusic() 時若 useSpecificVolume==true 會先被設為 bgm.volume，
        // 所以這裡直接用 bgmVolume 即可，不需要再讀 currentBgm.volume。
        // 這樣音量滑桿才能即時生效（之前讀 currentBgm.volume 導致 bgmVolume 被忽略）。
        val duckingFactor = if (isDucking) 0.3f else 1.0f
        mediaController?.volume = bgmVolume * duckingFactor
    }

    private fun togglePlay(scriptId: String, sceneIdx: Int, bgmIdx: Int) {
        if (isPlayingMatch(scriptId, sceneIdx) && mediaController?.isPlaying == true) {
            // 暫停：由「正在播放的歌」決定是否跳過淡出
            val instant = getCurrentBgmItem()?.instantPlay == true
            if (instant) { volumeAnimator?.cancel(); mediaController?.pause() }
            else fadeOut { mediaController?.pause() }
        } else {
            if (isPlayingMatch(scriptId, sceneIdx) && playingBgmIndex == bgmIdx) {
                // 恢復：由「這首歌本身」決定是否跳過淡入
                val instant = scripts.find { it.id == scriptId }?.scenes?.getOrNull(sceneIdx)?.bgmList?.getOrNull(bgmIdx)?.instantPlay == true
                if (instant) { volumeAnimator?.cancel(); updatePlayerVolume(); mediaController?.play() }
                else fadeIn()
            } else playMusic(scriptId, sceneIdx, bgmIdx)
        }
    }

    private fun playPrev(scene: Scene) {
        val scriptId = playingScriptId ?: return
        if (playingBgmIndex > 0) playMusic(scriptId, playingSceneIndex, playingBgmIndex - 1)
        else showToast("已是第一首")
    }

    private fun playNext(scene: Scene) {
        val scriptId = playingScriptId ?: return
        val playingScene = scripts.find { it.id == scriptId }?.scenes?.getOrNull(playingSceneIndex) ?: return
        if (playingBgmIndex < playingScene.bgmList.size - 1) playMusic(scriptId, playingSceneIndex, playingBgmIndex + 1)
        else showToast("本幕已無下一首")
    }

    private fun goNextScene(script: Script, fromIndex: Int = viewingSceneIndex) {
        val nextIndex = fromIndex + 1
        if (nextIndex < script.scenes.size) {
            // 只有在使用者正在看同一個劇本時才跟著切換 viewingSceneIndex，
            // 否則 autoNext 在背景播 Script A 時不應該影響 Script B 的 Dashboard 顯示
            if (viewingScript?.id == script.id) viewingSceneIndex = nextIndex
            if (script.scenes[nextIndex].bgmList.isNotEmpty()) playMusic(script.id, nextIndex, 0)
            else fadeOut { mediaController?.pause() }
            renderUI()
        } else showToast("已是最後一幕")
    }

    // 修改函式簽名，多加一個 autoNext 參數

    private fun loadAndPlay(uri: Uri, title: String, album: String, autoNext: Boolean, instant: Boolean = false) {
        val metadata = MediaMetadata.Builder().setTitle(title).setArtist("劇光燈控台").setAlbumTitle(album).build()
        val item = MediaItem.Builder().setUri(uri).setMediaMetadata(metadata).build()

        mediaController?.let { player ->
            val targetMode = if (autoNext) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ONE
            player.repeatMode = targetMode

            if (instant) {
                pendingFadeIn = false
                volumeAnimator?.cancel()
                player.setMediaItem(item)
                player.prepare()
                player.play()
                updatePlayerVolume()
            } else {
                pendingFadeIn = true   // 等 STATE_READY 再 fadeIn，避免 buffering 期間靜音
                player.setMediaItem(item)
                player.prepare()
                player.play()          // 設定 playWhenReady=true，Ready 後自動開始
            }
        }
    }

    private fun fadeOut(onComplete: () -> Unit) {
        pendingFadeIn = false  // 取消任何待發的 fadeIn（切歌中途又被打斷時）
        if (mediaController?.isPlaying != true) { onComplete(); return }
        volumeAnimator?.cancel()
        volumeAnimator = ValueAnimator.ofFloat(mediaController?.volume ?: 1f, 0f).apply {
            duration = 700
            addUpdateListener { mediaController?.volume = it.animatedValue as Float }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                // cancel() 也會觸發 onAnimationEnd，用此旗標防止 onComplete 被提前呼叫
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!cancelled) onComplete()
                }
            })
            start()
        }
    }

    private fun fadeIn() {
        mediaController?.play()
        volumeAnimator?.cancel()

        // 若 SFX 正在 ducking，fade 目標應為降音後的值而非全音量
        val targetVol = if (isDucking) bgmVolume * 0.3f else bgmVolume

        volumeAnimator = ValueAnimator.ofFloat(0f, targetVol).apply {
            duration = 1000
            addUpdateListener { mediaController?.volume = it.animatedValue as Float }
            start()
        }
    }

    // ──────────────────────
    // 自動更新
    // ──────────────────────

    private data class UpdateInfo(val version: String, val url: String, val changelog: String)

    private fun checkForUpdate() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val conn = URL(UPDATE_CHECK_URL).openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                val json = conn.inputStream.bufferedReader().readText()
                conn.disconnect()
                val info = Gson().fromJson(json, UpdateInfo::class.java)
                if (isNewerVersion(info.version, APP_VERSION)) {
                    withContext(Dispatchers.Main) { showUpdateDialog(info) }
                }
            } catch (_: Exception) {}
        }
    }

    private fun checkForUpdateManually() {
        showToast("正在檢查更新...")
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val conn = URL(UPDATE_CHECK_URL).openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                val json = conn.inputStream.bufferedReader().readText()
                conn.disconnect()
                val info = Gson().fromJson(json, UpdateInfo::class.java)
                withContext(Dispatchers.Main) {
                    if (isNewerVersion(info.version, APP_VERSION)) {
                        showUpdateDialog(info)
                    } else {
                        showToast("已是最新版本 $APP_VERSION")
                    }
                }
            } catch (_: Exception) {
                withContext(Dispatchers.Main) { showToast("檢查失敗，請確認網路連線") }
            }
        }
    }

    private fun isNewerVersion(remote: String, current: String): Boolean {
        val r = remote.trimStart('v').split(".").mapNotNull { it.toIntOrNull() }
        val c = current.trimStart('v').split(".").mapNotNull { it.toIntOrNull() }
        for (i in 0 until maxOf(r.size, c.size)) {
            val rv = r.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (rv > cv) return true
            if (rv < cv) return false
        }
        return false
    }

    private fun showUpdateDialog(info: UpdateInfo) {
        AlertDialog.Builder(this)
            .setTitle("有新版本 ${info.version}")
            .setMessage("更新內容：\n${info.changelog}\n\n是否立即下載更新？")
            .setPositiveButton("立即更新") { _, _ -> downloadAndInstallApk(info.url) }
            .setNegativeButton("稍後再說", null)
            .show()
            .apply { window?.setBackgroundDrawable(createDialogBg()) }
    }

    private fun downloadAndInstallApk(apkUrl: String) {
        if (isDownloadingUpdate) return
        isDownloadingUpdate = true

        val progressText = TextView(this).apply {
            text = "準備下載..."
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 20, 0, 10)
        }
        val progressBar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            setPadding(60, 0, 60, 20)
        }
        val contentView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(progressText)
            addView(progressBar)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("下載更新中...")
            .setView(contentView)
            .setCancelable(false)
            .create()
            .also { it.window?.setBackgroundDrawable(createDialogBg()); it.show() }

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val apkDir = File(filesDir, "updates").also { it.mkdirs() }
                val apkFile = File(apkDir, "app-update.apk")

                val conn = URL(apkUrl).openConnection() as HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 60000
                val totalBytes = conn.contentLengthLong
                val output = FileOutputStream(apkFile)
                val buffer = ByteArray(8192)
                var totalRead = 0L
                var bytesRead: Int

                conn.inputStream.use { input ->
                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        output.write(buffer, 0, bytesRead)
                        totalRead += bytesRead
                        val pct = if (totalBytes > 0) (totalRead * 100 / totalBytes).toInt() else -1
                        withContext(Dispatchers.Main) {
                            if (pct >= 0) {
                                progressBar.progress = pct
                                progressText.text = "下載中... $pct%"
                            } else {
                                progressText.text = "下載中... ${totalRead / 1024} KB"
                            }
                        }
                    }
                }
                output.close()
                conn.disconnect()

                withContext(Dispatchers.Main) {
                    dialog.dismiss()
                    isDownloadingUpdate = false
                    installApk(apkFile)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    dialog.dismiss()
                    isDownloadingUpdate = false
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("下載失敗")
                        .setMessage("請確認網路連線後再試")
                        .setPositiveButton("確定", null)
                        .show()
                        .apply { window?.setBackgroundDrawable(createDialogBg()) }
                }
            }
        }
    }

    private fun installApk(apkFile: File) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            if (!packageManager.canRequestPackageInstalls()) {
                AlertDialog.Builder(this)
                    .setTitle("需要安裝權限")
                    .setMessage("請在設定中允許「安裝未知應用程式」，然後回來重試")
                    .setPositiveButton("前往設定") { _, _ ->
                        startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                            data = Uri.parse("package:$packageName")
                        })
                    }
                    .setNegativeButton("取消", null)
                    .show()
                    .apply { window?.setBackgroundDrawable(createDialogBg()) }
                return
            }
        }
        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.provider", apkFile)
        startActivity(Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
            data = uri
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        })
    }

}