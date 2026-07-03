# SPOTLIGHT MUSIC — 技術指南

> 版本：v4.6.0 | 最後更新：2026-07-03

---

## 目錄

1. [專案概覽](#1-專案概覽)
2. [架構總覽](#2-架構總覽)
3. [資料模型](#3-資料模型)
4. [音訊系統](#4-音訊系統)
5. [UI 架構](#5-ui-架構)
6. [資料持久化](#6-資料持久化)
7. [匯入／匯出系統](#7-匯入匯出系統)
8. [序號驗證](#8-序號驗證)
9. [播放流程總覽](#9-播放流程總覽)
10. [狀態變數速查](#10-狀態變數速查)
11. [已知技術債](#11-已知技術債)
12. [新功能開發指引](#12-新功能開發指引)
13. [線上更新系統](#13-線上更新系統)

---

## 1. 專案概覽

SPOTLIGHT MUSIC 是一款專為劇場主持人設計的 Android 音訊控台 App，主要功能是在現場演出時管理多個劇本的 BGM（背景音樂）與 SFX（即時音效）。

| 項目 | 值 |
|---|---|
| Package | `com.example.myapplication` |
| Min SDK | 26 (Android 8.0) |
| Target SDK | 36 |
| 語言 | Kotlin |
| UI 方式 | 全程式碼建構（無 XML layout） |

**核心依賴：**
- `androidx.media3:media3-exoplayer` — BGM 後台串流播放
- `androidx.media3:media3-session` — MediaSession / 系統通知列控制
- `androidx.media3:media3-ui` — 播放器 UI 元件
- `com.google.code.gson:gson` — JSON 序列化
- `com.google.zxing:core` — QR code 生成（無線傳輸用）
- `com.journeyapps:zxing-android-embedded` — QR code 掃描器
- `androidx.lifecycle:lifecycle-runtime-ktx` — lifecycleScope（透過 appcompat 傳遞依賴）
- `androidx.activity` — `OnBackPressedCallback`（Back 鍵攔截）

---

## 2. 架構總覽

```
MainActivity.kt          — 唯一 Activity，包含全部 UI 與邏輯（約 4100 行）
SimpleMusicService.kt    — MediaSessionService，負責 BGM 後台播放
```

### 元件關係

```
MainActivity
    │
    ├─ MediaController ──────► SimpleMusicService
    │       └─ ExoPlayer (BGM)
    │
    └─ android.media.MediaPlayer (SFX，一次性，播完即釋放)
```

- **BGM** 由 `SimpleMusicService` 內的 `ExoPlayer` 負責，透過 `MediaController` 從 Activity 遠端控制。
- **SFX** 直接在 Activity 用原生 `MediaPlayer` 播放，同一時間只允許一個音效播放（`activeSfxPlayer` 鎖定）。
- `mediaController` 在 `onStop()` 釋放，在 `onStart()` 重建。

---

## 3. 資料模型

所有資料都定義在 `MainActivity.kt` 頂部：

### Script（劇本）
```kotlin
data class Script(
    val id: String,          // UUID，主鍵
    var name: String,        // 劇本名稱
    var description: String, // 簡短說明
    val scenes: MutableList<Scene>,
    var welcomeMusic: AudioItem?  // 開場模式的迎賓曲
)
```

### Scene（幕次）
```kotlin
data class Scene(
    val id: String,
    var title: String,
    var description: String,      // 幕次備註（可在 Dashboard 編輯）
    val bgmList: MutableList<AudioItem>,  // BGM 歌單
    val sfxList: MutableList<AudioItem>   // SFX 音效板
)
```

### AudioItem（音訊項目）
```kotlin
data class AudioItem(
    val id: String,
    var name: String,
    var uriString: String?,          // file:// 內部儲存路徑
    val icon: String,                // SFX 顯示用 emoji，預設 "⚡"
    var volume: Float,               // 0.0～1.0，指定音量時使用
    var autoNext: Boolean,           // 播完後自動切下一首/下一幕
    var useSpecificVolume: Boolean   // false = 繼承全域 bgmVolume
)
```

---

## 4. 音訊系統

### 4.1 BGM 播放

BGM 透過 `mediaController` 遠端控制 `SimpleMusicService` 內的 `ExoPlayer`。

**播放入口：** `playMusic(scriptId, sceneIdx, bgmIdx)`

```
playMusic()
  ├─ isDraggingSeekBar = false   // 清除殘留拖曳狀態（保留 listener 本身）
  ├─ seekSuppressUntil = 0L
  ├─ pendingSeekMs = -1L
  └─ fadeOut()          // 將目前音量淡出至 0（400ms）
      └─ loadAndPlay()  // repeatMode → setMediaItem → prepare → play → fadeIn()
```

> ⚠️ **絕對不可在 `playMusic()` 裡呼叫 `setOnSeekBarChangeListener(null)`。** 換歌後不會觸發 `renderUI()`，listener 一旦被清除就永久失效，導致進度條拖曳失效。只需重置狀態變數（`isDraggingSeekBar`、`seekSuppressUntil`、`pendingSeekMs`），listener 本身交由 `renderUI()` 管理。

**循環模式：**
- `autoNext = false`：`REPEAT_MODE_ONE`（單曲循環，預設）
- `autoNext = true`：`REPEAT_MODE_OFF`（播完後觸發自動切換邏輯）

> ⚠️ `repeatMode` 必須在 `setMediaItem()` **之前**設定，否則 prepare 期間狀態轉換會用到舊模式。

**音量層級：**
```
最終音量 = bgmVolume × duckingFactor
```
- `bgmVolume`：軟體推桿（0.0～1.0），存入 SharedPreferences，每首歌可有獨立預設值（`useSpecificVolume`）
- `duckingFactor`：正常為 1.0；SFX 播放中（`isDucking = true`）降為 0.3
- `fadeIn()` 尊重 `isDucking`：目標音量 = `if (isDucking) bgmVolume * 0.3f else bgmVolume`

### 4.2 SFX 播放

SFX 使用原生 `MediaPlayer`，採**鎖定模式**，使用 `prepareAsync()` 避免長音檔阻塞 main thread：

```
點擊 SFX 按鈕
  ├─ 若 activeSfxPlayer != null → 提示「請先按停止」
  └─ 若 null → 建立 MediaPlayer
      ├─ activeSfxPlayer = mp  (立即鎖定，防止重複點擊)
      ├─ prepareAsync()        (非同步，不阻塞 UI)
      └─ onPrepared → start() + isDucking = true
         播完 → activeSfxPlayer = null, isDucking = false (解鎖)
```

「停止」鍵（SFX 面板第一格紅色按鈕）：先 null `activeSfxPlayer` 再呼叫 `stop()`/`release()`，防止與 `onCompletionListener` 競態造成 double-release 崩潰。

**SFX 上限：** `MAX_SFX_PER_SCENE = 20`，每幕 SFX 格子達上限後新增按鈕停用並顯示計數。

### 4.3 音訊有效性檢查

```kotlin
private fun isAudioFileValid(item: AudioItem): Boolean {
    val path = item.uriString?.let { Uri.parse(it).path } ?: return false
    return File(path).exists()
}
```

- BGM 失效時：歌單顯示紅色名稱 + ⚠ 圖示
- SFX 失效時：emoji 替換為 ⚠，名稱變紅

### 4.4 孤兒音檔清理

```kotlin
private fun collectReferencedAudioPaths(): Set<String>   // 在 main thread 快照所有被引用路徑
private fun cleanupOrphanAudioFiles()                     // 在 IO thread 刪除未被引用的檔案
```

**呼叫時機：** 刪除劇本/幕次/音訊項目、JSON 匯入、ZIP 匯入後呼叫。  
**重要：** `collectReferencedAudioPaths()` 必須在 main thread 執行（避免 `scripts` 列表競態），再將結果傳入 IO thread 做刪除。

### 4.5 Fade In / Out

- **`fadeOut(onComplete)`**：用 `ValueAnimator` 在 **400ms** 將音量降至 0，完成後執行 `onComplete`。
  - 加有 `cancelled` 旗標，`cancel()` 時不會意外觸發 `onComplete`（防止快速切歌時 loadAndPlay 被呼叫兩次）。
- **`fadeIn()`**：在 **600ms** 將音量從 0 升至目標值（考慮 ducking）。

### 4.6 進度條更新

`startProgressUpdater()` 每 **500ms** 透過 `Handler` 呼叫 `updateProgressUI()`。只在 `currentView == "DASHBOARD"` 且 `isDraggingSeekBar == false` 時更新。

---

## 5. UI 架構

### 5.1 視圖狀態機

整個 App 只有一個 `rootContainer: FrameLayout`，透過 `renderUI()` 清空並重建：

```
currentView == "LIST"      → renderScriptList()
currentView == "DASHBOARD" → renderDashboard()
    ├─ viewingSceneIndex == -1 → renderHouseOpenDashboard()  (開場模式)
    └─ viewingSceneIndex >= 0  → renderDashboard() 主體       (演出模式)
```

**`renderUI()` 頂部會重置所有 class-level View 參考為 null，並強制 `isSidebarOpen = false`、`isDraggingSeekBar = false`。**

### 5.2 部分更新優化

為減少 `renderUI()` 全量重建的頻率，以下 View 保持 class-level 參考，可直接更新：

| 變數 | 更新者 | 用途 |
|---|---|---|
| `progressSeekBar` | `updateProgressUI()` | 進度條 |
| `timeTextView` | `updateProgressUI()` | 時間文字 |
| `playPauseButton` | `onIsPlayingChanged` | 播放/暫停按鈕圖示 |
| `playerTrackNameView` | `refreshTrackSelection()` | 目前播放曲名 |
| `bgmPlaylistLayout` | `refreshTrackSelection()` | BGM 歌單高亮 |
| `scriptListContainerRef` | `refreshScriptList()` | 劇本卡片列表 |
| `dashboardRootRef` | `openSidebar()` / `closeSidebar()` | Sidebar overlay 掛載點 |
| `sidebarScrimRef` | `closeSidebar()` | Sidebar 半透明背景 |
| `sidebarViewRef` | `closeSidebar()` | Sidebar ScrollView |

`renderUI()` 頂部全部清 null，各 render 函式建立後重新賦值。

### 5.3 劇本列表局部更新

搜尋輸入改變時，不重建整頁，只替換卡片容器內容：

```kotlin
private fun refreshScriptList() {
    val container = scriptListContainerRef ?: run { renderUI(); return }
    container.removeAllViews()
    filteredScripts.forEach { container.addView(buildScriptCard(it)) }
}

private fun buildScriptCard(script: Script): FrameLayout { ... }
```

搜尋防抖：停止輸入 **300ms** 後呼叫 `filterScripts()` + `refreshScriptList()`（`searchDebounceRunnable`）。

### 5.4 Sidebar（側邊幕次導覽）

Sidebar 以 **overlay 疊加**方式實作，不觸發 `renderUI()`：

```
openSidebar(script)
  ├─ if (isSidebarOpen) return          // 防重複開啟
  ├─ 建立 scrim (半透明黑幕) → dashboardRootRef.addView(scrim)
  └─ buildSidebarScrollView(script) → dashboardRootRef.addView(sidebar)

closeSidebar()
  ├─ dashboardRootRef.removeView(sidebarScrimRef)
  ├─ dashboardRootRef.removeView(sidebarViewRef)
  └─ isSidebarOpen = false
```

- `buildSidebarScrollView(script)` 是共用建構函式，`renderDashboard()` 與 `renderHouseOpenDashboard()` 共用同一套 sidebar 內容。
- Sidebar 內的**導航操作**（點選幕次、回列表、切開場模式）仍呼叫 `renderUI()`（需重建 dashboard 內容）。
- **返回鍵行為**：`OnBackPressedCallback` 在 sidebar 開著時攔截 Back 鍵，呼叫 `closeSidebar()`；sidebar 關著時交還系統（離開 App）。

### 5.5 顏色系統

所有顏色集中在 `object Colors`：

| 常數 | Hex | 用途 |
|---|---|---|
| `BG_DARK` | `#0B0F19` | 深色背景 |
| `BG_CARD` | `#161E2E` | 卡片背景 |
| `BG_PANEL` | `#111827` | TopBar 背景 |
| `PRIMARY` | `#6366F1` | 主色（靛紫） |
| `PRIMARY_DARK` | `#4338CA` | 主色深色版 |
| `ACCENT` | `#F59E0B` | 強調色（琥珀） |
| `TEXT_MAIN` | `#F3F4F6` | 主要文字 |
| `TEXT_SUB` | `#9CA3AF` | 次要文字 |
| `DANGER` | `#EF4444` | 危險操作（紅色） |

---

## 6. 資料持久化

### SharedPreferences

Key：`SpotlightData_V14`

| Key | 類型 | 內容 |
|---|---|---|
| `scripts_data` | String (JSON) | `MutableList<Script>` 序列化結果 |
| `global_opening_song` | String (JSON) | `AudioItem?` 全域開場曲 |
| `is_device_activated_v1` | Boolean | 序號驗證狀態 |
| `bgm_volume` | Float | BGM 推桿值（重啟後保留） |

### 音訊檔案儲存

```
filesDir/audio/audio_YYYYMMDD_HHmmss_NNN.{mp3|wav|ogg|m4a}
```

`AudioItem.uriString` 儲存 `file://` URI，跨裝置還原時由 `fixAudioPath()` 自動修正路徑。

匯入 WAV 檔時自動在背景轉碼為 AAC（`transcodeToAAC()`），減少日後播放時的 prepare 時間。

---

## 7. 匯入／匯出系統

所有匯入/匯出操作使用 `lifecycleScope.launch(Dispatchers.IO)`，Activity 銷毀時自動取消。

### 完整母檔（ZIP，含音樂）

**匯出：** ZIP Level 0（不壓縮，求速度），含 `scripts.json` + `audio/` 所有檔案。

**匯入：**
1. 複製 ZIP 到 Cache，背景解壓縮
2. `fixAudioPath()` 修正所有音訊路徑
3. 切回 main thread 再修改 `scripts`（防止 ConcurrentModificationException）
4. 呼叫 `cleanupOrphanAudioFiles()` 清除舊孤兒檔案

### 純 JSON（不含音樂）

只序列化/反序列化 `scripts` 列表。

**重要：** `gson.toJson(scripts)` 必須在 **main thread** 執行完再傳入 IO coroutine，否則與 main thread 對 `scripts` 的修改有競態風險。

### 無線傳輸（WiFi 同網段）

同網 WiFi 或行動熱點環境下，直接手機對手機傳送劇本（含音檔）。

**傳送端（B 手機）：**
1. 選擇要傳送的劇本（單本或批量勾選）
2. `buildSelectedScriptsZip()` — 只打包選定劇本的 JSON + 對應音檔（Level 0，不壓縮）
3. `startZipServer()` — 用 `java.net.ServerSocket` 起一個最簡 HTTP server，port 由 OS 隨機分配
4. 顯示 QR code（`generateQrBitmap()` 用 ZXing core 生成，內容為 `IP:Port`）

**接收端（A 手機）：**
1. 掃描 QR code（`qrScanLauncher` + ZXing Android Embedded）或手動輸入 `IP:Port`
2. `downloadAndMergeFromServer()` — `HttpURLConnection` 下載 ZIP → 解壓 → `fixAudioPath()` 修路徑
3. **Merge 模式**（非覆蓋）：以 script ID 去重，只新增對方有、本機沒有的劇本

**關鍵注意：**
- Manifest 需 `android:usesCleartextTraffic="true"`，否則 Android 9+ 封鎖 HTTP
- `transferServerSocket` 為 class 變數，`onDestroy()` 時呼叫 `stopTransferServer()` 確保 port 釋放
- 伺服器支援多次下載（迴圈 accept），需手動按「關閉傳送」才停止
- 接收完成後**不**呼叫 `cleanupOrphanAudioFiles()`，避免誤刪剛收到的音檔

---

## 8. 序號驗證

首次啟動時，若 `is_device_activated_v1 = false`，顯示驗證畫面（`renderActivationUI()`）。

- 正確序號：`OFFICIAL_SERIAL_CODE = "130538456"`（`MainActivity.kt` 頂部常數）
- 驗證成功後寫入 SharedPreferences，之後不再顯示

---

## 9. 播放流程總覽

### 正常演出流程

```
劇本列表 → 點擊劇本 → Dashboard（開場模式 Scene 0）
    │
    ├─ [迎賓曲] 點擊播放 → playWelcomeMusic()
    │       • REPEAT_MODE_ONE（循環）→ fadeIn()
    │
    └─ [GO 按鈕] → showStartShowConfirmDialog()
            │   • 試聽 / 調整音量
            └─ 確認 → playOpeningAndStart()
                    • REPEAT_MODE_OFF → fadeIn()
                    • 顯示 Blocking Dialog
                    • 播完 → STATE_ENDED → isPlayingOpening = false
                           → viewingSceneIndex = 0
                           → playMusic(script.id, 0, 0)
```

### 自動切換邏輯（autoNext）

```
STATE_ENDED 且 autoNext == true
    ├─ 還有下一首 → playMusic(..., bgmIdx + 1)
    └─ 已是最後一首 → goNextScene(script, fromIndex = playingSceneIndex)
            ├─ 還有下一幕 → viewingSceneIndex = fromIndex + 1，播放新幕第一首
            └─ 已是最後一幕 → Toast "已是最後一幕"
```

> `goNextScene(script, fromIndex)` 的 `fromIndex` 預設為 `viewingSceneIndex`（手動按鈕），autoNext 呼叫時傳入 `playingSceneIndex`，避免用戶瀏覽其他幕次時切幕位置錯誤。

---

## 10. 狀態變數速查

| 變數 | 型別 | 說明 |
|---|---|---|
| `currentView` | String | `"LIST"` 或 `"DASHBOARD"` |
| `viewingScript` | Script? | 目前正在查看的劇本 |
| `viewingSceneIndex` | Int | 目前查看的幕次（-1 = 開場模式） |
| `playingScriptId` | String? | 正在播放的劇本 ID |
| `playingSceneIndex` | Int | 正在播放的幕次（-1 = 迎賓曲或開場曲） |
| `playingBgmIndex` | Int | 正在播放的 BGM 索引 |
| `isPlaying` | Boolean | ExoPlayer 是否播放中 |
| `isPlayingOpening` | Boolean | 是否正在播放全域開場曲 |
| `pendingFadeIn` | Boolean | STATE_READY 後才 fadeIn（切歌緩衝期靜音防護） |
| `isDucking` | Boolean | SFX 播放中，BGM 是否降音（× 0.3） |
| `bgmVolume` | Float | BGM 軟體推桿值（0.0～1.0，持久化） |
| `sfxVolume` | Float | SFX 全域音量倍率（固定 1.0f） |
| `isSidebarOpen` | Boolean | 側邊欄是否開啟（renderUI() 頂部強制重置為 false） |
| `activeSfxPlayer` | MediaPlayer? | 當前 SFX 播放器（null = 無音效） |
| `playingSfxItemId` | String? | 正在播放的 SFX item id（供 renderUI 後恢復按鈕視覺狀態） |
| `isDraggingSeekBar` | Boolean | 使用者正在拖曳進度條（renderUI() 頂部強制重置為 false） |
| `playPauseButton` | ImageView? | 播放鍵直接參考，切換時不需 renderUI() |
| `playerTrackNameView` | TextView? | 曲名文字直接參考 |
| `bgmPlaylistLayout` | LinearLayout? | BGM 歌單直接參考，切歌時 highlight 更新 |
| `scriptListContainerRef` | LinearLayout? | 劇本卡片容器，搜尋時局部更新 |
| `dashboardRootRef` | FrameLayout? | Dashboard 根 FrameLayout，供 sidebar overlay 用 |
| `sidebarScrimRef` | View? | Sidebar 半透明黑幕參考 |
| `sidebarViewRef` | View? | Sidebar ScrollView 參考 |

---

## 11. 已知技術債

### renderUI() 全量重建（最大隱患）
整個 UI 每次狀態改變都清空重建，在低階 CPU 上可能造成 jank。目前已透過：
- 多個 class-level View 參考直接更新（`playPauseButton`、`playerTrackNameView`、`bgmPlaylistLayout`、`scriptListContainerRef`）
- Sidebar overlay 不重建 dashboard
- 防抖動（搜尋 300ms、備忘欄 1s）
- 進度條 500ms 更新（原 200ms）

縮小影響範圍。若實際使用仍有卡頓，需把更多 View 升為 class 變數並改為局部更新。

### SFX 按鈕視覺狀態
SFX 播放中按鈕為黃底，任何 `renderUI()` 都會把它重設回灰色。`playingSfxItemId` class 變數已存在用來追蹤，但 SFX 渲染時的顏色恢復邏輯尚未完整實作。

### showSceneOptionsDialog 刪除邏輯
刪除幕次時使用 `viewingSceneIndex` 而非傳入的 `scene` 物件：
```kotlin
script.scenes.removeAt(viewingSceneIndex)  // 潛在：未來新增觸發點可能刪錯幕
```
目前觸發點安全，但更健壯的寫法是 `script.scenes.remove(scene)`。

---

## 12. 新功能開發指引

### 新增一個 UI 頁面

1. 新增 `private fun renderXxx()` 函式
2. 在 `renderUI()` 內根據 `currentView` 條件呼叫
3. 切換時設定 `currentView = "XXX"` 並呼叫 `renderUI()`

### 新增音訊相關欄位

1. 在 `AudioItem` data class 新增欄位（需給預設值，確保舊 JSON 反序列化不報錯）
2. 在 `showEditItemDialog()` 或 `showEditSfxDialog()` 新增 UI
3. 在 `playMusic()`、`loadAndPlay()` 等地方讀取新欄位

### 修改序號

```kotlin
// MainActivity.kt 頂部
private val OFFICIAL_SERIAL_CODE = "130538456"
```

### 修改 App 名稱

```xml
<!-- app/src/main/res/values/strings.xml -->
<string name="app_name">SPOTLIGHT MUSIC</string>
```

### 修改 Fade 速度

```kotlin
// fadeOut()
duration = 400  // ms

// fadeIn()
duration = 600  // ms
```

### 修改 SFX 上限

```kotlin
// MainActivity.kt 頂部
private val MAX_SFX_PER_SCENE = 20
```

### 新增後台刪檔（音訊清理）

刪除任何引用音訊後，呼叫：
```kotlin
cleanupOrphanAudioFiles()
```
此函式自動在 IO thread 比對 `filesDir/audio/` 與 `collectReferencedAudioPaths()` 的結果，刪除孤兒檔案。

### 重置已驗證狀態（測試用）

清除 App 資料，或將 `prefs.getBoolean(PREF_IS_ACTIVATED, false)` 改為 `false`。

### 無線傳輸入口

- **單本傳送：** 劇本長按選單 → 「無線傳送此劇本」→ `showWifiSendDialog(preselectedScript = script)`
- **批量傳送：** 匯出選單 → 「無線傳送劇本給其他裝置」→ `showWifiSendDialog()`
- **接收：** 匯出選單 → 「從其他裝置接收劇本」→ `showWifiReceiveDialog()`

---

## 13. 線上更新系統

App 啟動時自動檢查是否有新版本，母機備份中心也提供手動檢查按鈕。

### 版本資訊來源

```
UPDATE_CHECK_URL = "https://raw.githubusercontent.com/behindthelightescape-cyber/spotlight-music/main/version.json"
```

`version.json` 格式：
```json
{
  "version": "v4.4.0",
  "url": "https://github.com/behindthelightescape-cyber/spotlight-music/releases/download/v4.4.0/app-release.apk",
  "changelog": "更新內容說明"
}
```

### 相關函式

| 函式 | 說明 |
|---|---|
| `checkForUpdate()` | 啟動時自動呼叫；有新版才顯示 Dialog，無新版/失敗靜默 |
| `checkForUpdateManually()` | 母機備份中心「↻ 檢查版本更新」按鈕觸發；任何結果都有 Toast 回饋 |
| `isNewerVersion(remote, current)` | 比較語意版本號（trimStart `v`，逐段比較），remote > current 回傳 true |
| `showUpdateDialog(info)` | 顯示新版本 AlertDialog，確認後呼叫 `downloadAndInstallApk()` |
| `downloadAndInstallApk(url)` | 顯示進度條 Dialog，下載完成後呼叫 `installApk()` |

### 下載與安裝流程

```
checkForUpdate() / checkForUpdateManually()
  └─ HTTP GET version.json
      └─ isNewerVersion() == true
          └─ showUpdateDialog()
              └─ 點「立即更新」
                  └─ downloadAndInstallApk()
                      ├─ 下載至 filesDir/updates/app-update.apk
                      ├─ 顯示百分比進度條（contentLengthLong 未知時顯示 KB）
                      └─ installApk()
                          ├─ Android 8+：FileProvider + ACTION_INSTALL_PACKAGE
                          └─ 若無安裝未知來源權限 → 引導至系統設定
```

**重要：**
- `isDownloadingUpdate` flag 防止重複觸發下載
- 需要 `REQUEST_INSTALL_PACKAGES` 權限（已加入 Manifest）
- FileProvider authority：`com.example.myapplication.fileprovider`

### 發布新版本流程

1. 更新 `MainActivity.kt` 頂部 `APP_VERSION`
2. 更新 `app/build.gradle.kts` 的 `versionCode`（+1）與 `versionName`
3. 更新 `TECHNICAL_GUIDE.md` 頂部版本號與日期
4. `./gradlew assembleRelease` 建構 release APK
5. 在 GitHub repo 建立對應版本 Tag 的 Release，上傳 APK（檔名必須為 `app-release.apk`）
6. 更新 GitHub repo **根目錄**的 `version.json`，指向新版本號與下載 URL（注意：不是 `github-repo/version.json`）

---

## 14. 線上音樂庫系統

App 可透過 `hub.spotlightlarp.com` 與雲端音樂庫雙向同步。

### 常數

```kotlin
private val CLOUD_CATALOG_URL = "https://hub.spotlightlarp.com/api/spotlight/audio/catalog"
```

### 雲端資料模型

```kotlin
data class CloudBgm(val song_id, name, url, format, file_size, auto_next, use_specific_volume, volume, song_order)
data class CloudSfx(val song_id, name, url, format, file_size, icon, song_order)
data class CloudScene(val id, title, description, bgm: List<CloudBgm>, sfx: List<CloudSfx>)
data class CloudScript(val id, name, description, scenes: List<CloudScene>)
data class CloudCatalogResponse(val success, scripts: List<CloudScript>)
```

### 下載流程（App ← 雲端）

入口：備份中心 →「☁ 線上音樂庫下載」→ `showOnlineLibraryDialog()`

```
showOnlineLibraryDialog()
  └─ GET CLOUD_CATALOG_URL → 解析 CloudCatalogResponse
      └─ 顯示劇本清單（勾選）→ 「下載選取的劇本」
          └─ downloadCloudScripts(selected)
              ├─ 逐一 HttpURLConnection 下載音檔 → filesDir/audio/
              ├─ song_id → local path cache（同一首只下載一次）
              ├─ 轉換為 Script/Scene/AudioItem 資料結構
              └─ merge 進 scripts（以 id 為基準，已有則覆蓋）→ saveData() → renderUI()
```

### 發布流程（App → 雲端）

入口：劇本選單（⋮）→「☁ 發布到雲端」→ `showPublishScriptDialog()` → `publishScript()`

```
publishScript(script)
  ├─ 1. 逐一上傳有效音檔
  │      POST /api/spotlight/audio/upload（multipart）
  │      → 取得 cloud song_id，建立 audioItem.id → cloud song_id map
  ├─ 2. 組裝劇本結構 JSON（scenes + bgm/sfx 以 cloud song_id 對應）
  └─ 3. POST /api/spotlight/audio/publish
         → 雲端 upsert cloud_scripts，重建 cloud_scenes + cloud_scene_songs
```

**注意：**
- 音檔遺失（`isAudioFileValid()` 為 false）的項目自動跳過
- 同一音檔（相同 uriString）只上傳一次，透過 `cloudIdMap` cache
- `publishScript()` 覆蓋雲端同 id 劇本（刪除舊幕次再重建）

### Vercel 後台管理（hub.spotlightlarp.com）

路徑：`/admin/spotlight/audio-library`

三欄結構：劇本 → 幕次 → BGM/SFX，對應 App 的 Script → Scene → AudioItem。

| API 端點 | 說明 |
|---|---|
| `GET /api/spotlight/audio/catalog` | 公開，App 讀取完整劇本結構 |
| `POST /api/spotlight/audio/upload` | 上傳單一音檔到 Supabase Storage |
| `POST /api/spotlight/audio/publish` | App 發布整本劇本（upsert） |
| `POST /api/spotlight/audio/scripts` | 建立劇本 |
| `DELETE /api/spotlight/audio/scripts/[id]` | 刪除劇本（cascade） |
| `POST /api/spotlight/audio/scenes` | 建立幕次 |
| `DELETE /api/spotlight/audio/scenes/[id]` | 刪除幕次（cascade） |
| `POST /api/spotlight/audio/scene-songs` | 加入歌曲到幕次 |
| `PATCH /api/spotlight/audio/scene-songs/[id]` | 更新排序/autoNext/icon |
| `DELETE /api/spotlight/audio/scene-songs/[id]` | 從幕次移除歌曲 |
| `DELETE /api/spotlight/audio/[id]` | 永久刪除音檔（含 Storage）|

**Supabase 表格：**
- `spotlight_audio_catalog` — 音檔池
- `cloud_scripts` — 雲端劇本
- `cloud_scenes` — 雲端幕次（FK → cloud_scripts，cascade）
- `cloud_scene_songs` — 幕次歌曲（FK → cloud_scenes，cascade）
