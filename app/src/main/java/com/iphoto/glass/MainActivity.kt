package com.iphoto.glass

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.ClipData
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import androidx.exifinterface.media.ExifInterface
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.os.SystemClock
import android.view.Gravity
import android.view.GestureDetector
import android.view.MotionEvent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.media3.common.MediaItem as ExoMediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TimeBar
import com.bumptech.glide.Glide
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties

class MainActivity : FragmentActivity() {
    private data class MediaItem(val uri: Uri, val name: String, val date: Long, val isVideo: Boolean, val bucket: String)
    private enum class Page { PHOTOS, ALBUMS, ALBUM_DETAIL, SEARCH, HIDDEN, FAVORITES, VIDEOS, SCREENSHOTS, RECENTLY_DELETED }
    private var page = Page.PHOTOS
    private var selectedAlbumName = ""
    private var selectedAlbumItems: List<MediaItem> = emptyList()
    private var allItems = listOf<MediaItem>()
    private var recentlyDeletedItems = listOf<MediaItem>()
    private var queryText = ""
    private lateinit var root: FrameLayout
    private var navGlassDialog: android.app.Dialog? = null
    private var activeViewerDialog: android.app.Dialog? = null
    private lateinit var content: LinearLayout
    private lateinit var title: TextView
    private lateinit var subtitle: TextView
    private lateinit var selectButton: TextView
    private lateinit var sortButton: TextView
    private lateinit var search: EditText
    private val mediaSortOrder: String get() = prefs.getString("media_sort_order", "newest") ?: "newest"
    private val prefs by lazy { getSharedPreferences("iphoto_prefs", MODE_PRIVATE) }
    private val blue = Color.rgb(0, 122, 255)
    private val ink = Color.rgb(28, 28, 30)
    private val muted = Color.rgb(125, 125, 130)
    private var columns = 3
    private val selectedItems = linkedSetOf<Uri>()
    private var selecting = false
    private val pickRequest = 701
    private val mediaExecutor = Executors.newSingleThreadExecutor()
    private val pinExecutor = Executors.newSingleThreadExecutor()
    private val navItems = linkedMapOf<Page, LinearLayout>()
    private var activeVaultDialog: android.app.Dialog? = null
    private var activePinDialog: android.app.Dialog? = null
    private var activeVaultPlaybackFile: File? = null
    private var activeVaultProgress: android.app.Dialog? = null
    private var activeVaultImportProgress: android.app.Dialog? = null
    @Volatile private var vaultOpenGeneration = 0L
    @Volatile private var pinWorkGeneration = 0L
    @Volatile private var vaultImportGeneration = 0L
    private var vaultListGeneration = 0L
    private val selectedVaultFiles = linkedSetOf<File>()
    private var selectingVault = false
    private var pendingHideVaultFiles = emptyList<File>()
    private var pendingRestoreVaultFile: File? = null
    private var pendingRestoreCompletion: (() -> Unit)? = null
    private var mediaRefreshGeneration = 0L
    private var vaultNeedsReauth = false
    private var returnedFromBackground = false

    private fun cleanupSensitiveTempFiles() {
        cacheDir.listFiles()?.filter {
            it.name.startsWith("vault_preview_") || it.name.startsWith("vault_play_")
        }?.forEach { it.delete() }
        vaultDir().listFiles()?.filter {
            it.isFile && it.name.startsWith(".import_") && it.name.endsWith(".pending")
        }?.forEach { it.delete() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val peakRefreshRate = if (Build.VERSION.SDK_INT >= 23) {
            windowManager.defaultDisplay?.supportedModes?.maxByOrNull { it.refreshRate }?.refreshRate ?: 0f
        } else 0f
        if (peakRefreshRate >= 90f) {
            window.attributes = window.attributes.apply { preferredRefreshRate = peakRefreshRate }
        }
        cleanupSensitiveTempFiles()
        buildShell()
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    selecting -> exitSelection()
                    page == Page.ALBUM_DETAIL || page == Page.HIDDEN || page == Page.VIDEOS ||
                        page == Page.SCREENSHOTS || page == Page.RECENTLY_DELETED -> navigate(Page.ALBUMS)
                    page != Page.PHOTOS -> navigate(Page.PHOTOS)
                    else -> finish()
                }
            }
        })
        if (hasMediaPermission()) refreshMedia() else requestMediaPermission()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            listOf(activeViewerDialog, activeVaultDialog).forEach { dialog ->
                dialog?.window?.let { window ->
                    applyImmersiveFlags(window)
                    window.decorView.post { applyImmersiveFlags(window) }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (returnedFromBackground) {
            returnedFromBackground = false
            if (hasMediaPermission()) {
                refreshMedia()
            } else {
                allItems = emptyList()
                if (page != Page.HIDDEN) renderPage()
            }
        }
        val staleBefore = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
        cacheDir.listFiles()?.filter {
            (it.name.startsWith("vault_preview_") || it.name.startsWith("vault_play_")) &&
                it.lastModified() < staleBefore
        }?.forEach { it.delete() }
        if (page == Page.HIDDEN && vaultNeedsReauth) {
            vaultNeedsReauth = false
            authenticateVault { renderPage() }
        }
    }

    override fun onStop() {
        returnedFromBackground = true
        // Never leave decrypted vault content visible after the app is backgrounded.
        if (page == Page.HIDDEN) {
            vaultNeedsReauth = true
            content.removeAllViews()
            subtitle.text = "隐藏相簿已锁定"
        }
        // Invalidate in-flight decryptions before cleaning any temporary plaintext.
        vaultOpenGeneration++
        pinWorkGeneration++
        // Do not leave a disabled PIN dialog visible after its worker is invalidated.
        activePinDialog?.dismiss()
        activePinDialog = null
        vaultImportGeneration++
        vaultListGeneration++
        activeVaultProgress?.dismiss()
        activeVaultProgress = null
        activeVaultImportProgress?.dismiss()
        activeVaultImportProgress = null
        activeViewerDialog?.dismiss()
        activeViewerDialog = null
        activeVaultDialog?.dismiss()
        activeVaultDialog = null
        activeVaultPlaybackFile?.delete()
        activeVaultPlaybackFile = null
        cacheDir.listFiles()?.filter {
            it.name.startsWith("vault_preview_") || it.name.startsWith("vault_play_")
        }?.forEach { it.delete() }
        super.onStop()
    }

    override fun onDestroy() {
        // Invalidate any queued or running sensitive-media work before releasing executors.
        vaultOpenGeneration++
        vaultImportGeneration++
        vaultListGeneration++
        mediaRefreshGeneration++
        mediaExecutor.shutdownNow()
        pinExecutor.shutdownNow()
        activeVaultProgress?.dismiss()
        activeVaultImportProgress?.dismiss()
        activeVaultDialog?.dismiss()
        activeViewerDialog?.dismiss()
        activeVaultPlaybackFile?.delete()
        activeVaultPlaybackFile = null
        cacheDir.listFiles()?.filter {
            it.name.startsWith("vault_preview_") || it.name.startsWith("vault_play_")
        }?.forEach { it.delete() }
        navGlassDialog?.dismiss()
        navGlassDialog = null
        super.onDestroy()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun text(value: String, size: Float, color: Int = ink, bold: Boolean = false): TextView =
        TextView(this).apply {
            text = value; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }

    private fun buildShell() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.WHITE) }
        val shell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(6))
        }
        title = text("照片", 34f, ink, true).apply { letterSpacing = -0.035f }
        subtitle = text(" ", 13f, muted)
        val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        titleRow.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        selectButton = text("选择", 15f, blue, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = glassSurface(dp(18).toFloat(), false)
            setOnClickListener {
                selecting = !selecting
                if (!selecting) selectedItems.clear()
                renderPage()
            }
        }
        sortButton = text("排序", 14f, blue, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = glassSurface(dp(18).toFloat(), false)
            setOnClickListener { showSortOptions() }
        }
        titleRow.addView(sortButton)
        titleRow.addView(selectButton)
        val settingsButton = text("设置", 14f, blue, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = glassSurface(dp(18).toFloat(), false)
            setOnClickListener { showAppSettings() }
        }
        titleRow.addView(settingsButton)
        header.addView(titleRow)
        header.addView(subtitle)
        search = EditText(this).apply {
            hint = "搜索照片、视频或地点"
            textSize = 15f
            setSingleLine(true)
            setPadding(dp(14), 0, dp(14), 0)
            background = rounded(Color.rgb(232,232,237), dp(14).toFloat())
            visibility = View.GONE
        }
        header.addView(search, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(14) })
        search.addTextChangedListener(SimpleTextWatcher { queryText = it; renderPage() })
        shell.addView(header)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        shell.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(shell, FrameLayout.LayoutParams(-1, -1))
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(7), dp(8), dp(7))
            background = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            elevation = dp(22).toFloat()
            clipToOutline = true
        }
        navItems.clear()
        listOf(
            Triple(R.drawable.ic_tab_photos, "图库", Page.PHOTOS),
            Triple(R.drawable.ic_tab_albums, "精选集", Page.ALBUMS),
            Triple(R.drawable.ic_tab_search, "搜索", Page.SEARCH)
        ).forEach { (icon, label, target) ->
            val active = target == page
            val b = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, dp(4), 0, dp(3))
                background = if (active) rounded(Color.argb(42, 60, 60, 67), dp(18).toFloat()) else rippleSurface(dp(18).toFloat())
                isClickable = true
                isFocusable = true
                contentDescription = label
            }
            b.addView(ImageView(this).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setImageResource(icon)
                setColorFilter(if (active) Color.rgb(0, 92, 210) else Color.rgb(65, 65, 70))
                scaleType = ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams(dp(26), dp(26)))
            b.addView(text(label, 11f, if (active) Color.rgb(0, 92, 210) else Color.rgb(65, 65, 70), active).apply {
                gravity = Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
            }, LinearLayout.LayoutParams(-1, dp(16)))
            b.layoutParams = LinearLayout.LayoutParams(0, dp(58), 1f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
            b.setOnClickListener { navigate(target) }
            navItems[target] = b
            nav.addView(b)
        }
        // Keep every page clear of Android status/navigation bars on Android 10–15.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            header.setPadding(dp(20), bars.top + dp(10), dp(20), dp(6))
            view.setPadding(0, 0, 0, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
        val glassDialog = android.app.Dialog(this, R.style.NavGlassDialog).apply {
            setContentView(nav, FrameLayout.LayoutParams(-1, dp(68), Gravity.CENTER))
            setCancelable(false)
            setCanceledOnTouchOutside(false)
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == android.view.KeyEvent.KEYCODE_BACK) {
                    if (event.action == android.view.KeyEvent.ACTION_UP) onBackPressedDispatcher.onBackPressed()
                    true
                } else false
            }
        }
        glassDialog.window?.apply {
            setGravity(Gravity.BOTTOM)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
            setDimAmount(0f)
            setBackgroundDrawable(glassSurface(dp(34).toFloat(), false))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setBackgroundBlurRadius(dp(58))
            }
        }
        glassDialog.show()
        glassDialog.window?.let { navWindow ->
            val navWidth = (resources.displayMetrics.widthPixels - dp(28)).coerceAtLeast(dp(240))
            navWindow.setLayout(navWidth, dp(84))
            navWindow.attributes = navWindow.attributes.apply { y = dp(10) }
        }
        navGlassDialog = glassDialog
    }

    private fun glassSurface(radius: Float, selected: Boolean): android.graphics.drawable.Drawable {
        val top = if (selected) Color.argb(176, 248, 251, 255) else Color.argb(126, 255, 255, 255)
        val bottom = if (selected) Color.argb(132, 211, 229, 255) else Color.argb(88, 226, 232, 244)
        val base = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(top, bottom)
        ).apply {
            cornerRadius = radius
            setStroke(dp(1), if (selected) Color.argb(238, 255, 255, 255) else Color.argb(210, 255, 255, 255))
        }
        val sheen = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.argb(if (selected) 118 else 96, 255, 255, 255), Color.argb(3, 255, 255, 255))
        ).apply { cornerRadius = radius }
        return android.graphics.drawable.LayerDrawable(arrayOf(base, sheen)).apply {
            setLayerInset(1, dp(1), dp(1), dp(1), dp(1))
        }
    }

    private fun rippleSurface(radius: Float): android.graphics.drawable.Drawable {
        val mask = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = radius
        }
        return android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(Color.argb(34, 0, 90, 220)),
            null,
            mask
        )
    }

    private fun rounded(color: Int, radius: Float) = android.graphics.drawable.GradientDrawable().apply {
        setColor(color); cornerRadius = radius
    }

    private fun navigate(target: Page) {
        if (page != target) {
            selecting = false
            selectedItems.clear()
        }
        page = target
        if (target == Page.HIDDEN) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            navGlassDialog?.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            navGlassDialog?.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
        navItems.forEach { (key, view) ->
            val active = key == target
            (view.getChildAt(0) as? ImageView)?.setColorFilter(if (active) blue else muted)
            (view.getChildAt(1) as? TextView)?.setTextColor(if (active) blue else muted)
            view.background = if (active) glassSurface(dp(25).toFloat(), true) else rippleSurface(dp(25).toFloat())
            view.animate().scaleX(if (active) 1f else 0.97f).scaleY(if (active) 1f else 0.97f).alpha(if (active) 1f else 0.88f).setDuration(180).start()
        }
        val showPage = {
            content.alpha = 0f
            content.translationY = dp(8).toFloat()
            renderPage()
            content.animate().alpha(1f).translationY(0f).setDuration(220).start()
        }
        if (target == Page.HIDDEN) authenticateVault { showPage() } else showPage()
    }

    private fun hasMediaPermission(): Boolean {
        if (Build.VERSION.SDK_INT < 33) {
            return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
        val images = checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
        val videos = checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
        val selected = Build.VERSION.SDK_INT >= 34 &&
            checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
        // Android 13+ grants image and video access independently; Android 14 can grant selected media only.
        return images || videos || selected
    }

    private fun requestMediaPermission() {
        val permissions = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        requestPermissions(permissions, 100)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == 100) {
            if (hasMediaPermission()) {
                refreshMedia()
            } else {
                allItems = emptyList()
                renderPage()
                Toast.makeText(this, "请允许访问照片或视频，才能显示媒体内容", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun refreshMedia() {
        val generation = ++mediaRefreshGeneration
        subtitle.text = "正在整理照片…"
        mediaExecutor.execute {
            val items = mutableListOf<MediaItem>()
            val trashed = mutableListOf<MediaItem>()
            readCollection(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false, items)
            if (Build.VERSION.SDK_INT >= 29) readCollection(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, items)
            if (Build.VERSION.SDK_INT >= 30) {
                readTrashedCollection(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false, trashed)
                readTrashedCollection(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, trashed)
            }
            val result = items.sortedByDescending { it.date }
            val deletedResult = trashed.sortedByDescending { it.date }
            runOnUiThread {
                if (generation != mediaRefreshGeneration || isFinishing || isDestroyed) return@runOnUiThread
                allItems = result
                recentlyDeletedItems = deletedResult
                renderPage()
            }
        }
    }

    private fun readCollection(collection: Uri, video: Boolean, output: MutableList<MediaItem>) {
        val projection = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME
        )
        if (Build.VERSION.SDK_INT >= 29) projection.add(MediaStore.MediaColumns.DATE_TAKEN)
        try {
            contentResolver.query(collection, projection.toTypedArray(), null, null, "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
                val id = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val name = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val date = c.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                val taken = c.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN)
                val bucket = c.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
                while (c.moveToNext()) {
                    val uri = Uri.withAppendedPath(collection, c.getLong(id).toString())
                    val addedSeconds = if (date >= 0) c.getLong(date) else 0L
                    val takenMillis = if (taken >= 0 && !c.isNull(taken)) c.getLong(taken) else 0L
                    // DATE_TAKEN is milliseconds; MediaItem dates are stored in seconds.
                    val displayDate = if (takenMillis > 0L) takenMillis / 1000L else addedSeconds
                    output.add(MediaItem(uri, if (name >= 0) c.getString(name) ?: "" else "", displayDate, video, if (bucket >= 0) c.getString(bucket) ?: "其他" else "其他"))
                }
            }
        } catch (_: Exception) { }
    }

    private fun readTrashedCollection(collection: Uri, video: Boolean, output: MutableList<MediaItem>) {
        if (Build.VERSION.SDK_INT < 30) return
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME
        )
        val queryArgs = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY)
        }
        try {
            contentResolver.query(collection, projection, queryArgs, null)?.use { c ->
                val id = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val name = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val date = c.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                val bucket = c.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
                while (c.moveToNext()) {
                    val uri = Uri.withAppendedPath(collection, c.getLong(id).toString())
                    output.add(MediaItem(uri, if (name >= 0) c.getString(name) ?: "" else "",
                        if (date >= 0) c.getLong(date) else 0L, video,
                        if (bucket >= 0) c.getString(bucket) ?: "其他" else "其他"))
                }
            }
        } catch (_: Exception) { }
    }
    private fun renderPage() {
        content.removeAllViews()
        title.text = when (page) {
            Page.PHOTOS -> "照片"; Page.ALBUMS -> "相簿"; Page.ALBUM_DETAIL -> "‹  $selectedAlbumName"; Page.SEARCH -> "搜索"
            Page.HIDDEN -> "已隐藏"; Page.FAVORITES -> "个人收藏"; Page.VIDEOS -> "视频"; Page.SCREENSHOTS -> "屏幕截图"
            Page.RECENTLY_DELETED -> "最近删除"
        }
        subtitle.text = when (page) {
            Page.PHOTOS -> "${allItems.size} 个项目"; Page.ALBUMS -> "按相簿整理"
            Page.ALBUM_DETAIL -> "${selectedAlbumItems.size} 个项目"
            Page.SEARCH -> "查找照片和视频"; Page.HIDDEN -> "本地加密空间"
            Page.FAVORITES -> "你标记的美好瞬间"
            Page.VIDEOS -> "${allItems.count { it.isVideo }} 个视频"
            Page.SCREENSHOTS -> "设备中的屏幕截图"
            Page.RECENTLY_DELETED -> "${recentlyDeletedItems.size} 个项目 · 系统回收站"
        }
        search.visibility = if (page == Page.SEARCH) View.VISIBLE else View.GONE
        val supportsGridSort = page == Page.PHOTOS || page == Page.FAVORITES || page == Page.SEARCH || page == Page.ALBUM_DETAIL || page == Page.RECENTLY_DELETED || page == Page.VIDEOS || page == Page.SCREENSHOTS
        selectButton.visibility = if (supportsGridSort && page != Page.VIDEOS && page != Page.SCREENSHOTS) View.VISIBLE else View.GONE
        sortButton.visibility = if (supportsGridSort) View.VISIBLE else View.GONE
        sortButton.text = when (mediaSortOrder) { "oldest" -> "最早"; "name" -> "名称"; else -> "最新" }
        title.setOnClickListener { if (page == Page.ALBUM_DETAIL) navigate(Page.ALBUMS) }
        selectButton.text = if (selecting) "完成" else "选择"
        when (page) {
            Page.ALBUMS -> showAlbums()
            Page.ALBUM_DETAIL -> showGrid(sortMedia(selectedAlbumItems))
            Page.HIDDEN -> showVault()
            Page.RECENTLY_DELETED -> showGrid(sortMedia(recentlyDeletedItems))
            else -> {
                val filtered = when (page) {
                    Page.FAVORITES -> allItems.filter { isFavorite(it.uri) }
                    Page.VIDEOS -> allItems.filter { it.isVideo }
                    Page.SCREENSHOTS -> allItems.filter { item ->
                        val name = item.name.lowercase(Locale.ROOT)
                        val bucket = item.bucket.lowercase(Locale.ROOT)
                        name.contains("screenshot") || name.contains("screen_shot") || name.contains("截屏") || name.contains("屏幕截图") ||
                            bucket.contains("screenshot") || bucket.contains("截屏") || bucket.contains("屏幕截图")
                    }
                    Page.SEARCH -> allItems.filter { matchesSearchQuery(it, queryText) }
                    else -> allItems
                }
                showGrid(sortMedia(filtered))
            }
        }
    }

    private fun sortMedia(items: List<MediaItem>): List<MediaItem> = when (mediaSortOrder) {
        "oldest" -> items.sortedWith(compareBy<MediaItem> { it.date }.thenBy { it.name.lowercase(Locale.ROOT) })
        "name" -> items.sortedBy { it.name.lowercase(Locale.ROOT) }
        else -> items.sortedWith(compareByDescending<MediaItem> { it.date }.thenBy { it.name.lowercase(Locale.ROOT) })
    }

    private fun showSortOptions() {
        val options = arrayOf("最新添加", "最早添加", "名称（A–Z）")
        val values = arrayOf("newest", "oldest", "name")
        val selected = values.indexOf(mediaSortOrder).coerceAtLeast(0)
        AlertDialog.Builder(this).setTitle("排列方式")
            .setSingleChoiceItems(options, selected) { dialog, which ->
                prefs.edit().putString("media_sort_order", values[which]).apply()
                dialog.dismiss()
                renderPage()
            }.setNegativeButton("取消", null).show()
    }

    private fun matchesSearchQuery(item: MediaItem, rawQuery: String): Boolean {
        val query = rawQuery.trim().lowercase(Locale.ROOT)
        if (query.isEmpty()) return true

        val dateText = if (item.date > 0L) {
            SimpleDateFormat("yyyy MM dd yyyy年M月 M月 d日 yyyy-MM yyyy/MM", Locale.getDefault())
                .format(Date(item.date * 1000L)).lowercase(Locale.ROOT)
        } else ""
        val isStarred = isFavorite(item.uri)
        val typeWords = if (item.isVideo) {
            "视频 video videos movie movies 影片 录像"
        } else {
            "照片 图片 photo photos image images picture pictures"
        }
        val favoriteWords = if (isStarred) "收藏 喜欢 favorite favorites starred" else ""
        val searchable = listOf(item.name, item.bucket, dateText, typeWords, favoriteWords)
            .joinToString(" ").lowercase(Locale.ROOT)

        val terms = query.split(Regex("\\s+")).filter { it.isNotBlank() }
        return terms.all { term ->
            when (term) {
                "视频", "video", "videos", "movie", "movies", "影片", "录像" -> item.isVideo
                "照片", "图片", "photo", "photos", "image", "images", "picture", "pictures" -> !item.isVideo
                "收藏", "喜欢", "favorite", "favorites", "starred" -> isStarred
                else -> searchable.contains(term)
            }
        }
    }

    private fun readCustomAlbums(): LinkedHashMap<String, MutableList<String>> {
        val result = linkedMapOf<String, MutableList<String>>()
        val raw = prefs.getString("custom_albums_json", null) ?: return result
        try {
            val json = org.json.JSONObject(raw)
            val keys = json.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                val array = json.optJSONArray(name) ?: continue
                val uris = mutableListOf<String>()
                for (i in 0 until array.length()) array.optString(i).takeIf { it.isNotBlank() }?.let { uris.add(it) }
                result[name] = uris
            }
        } catch (_: Exception) { }
        return result
    }

    private fun writeCustomAlbums(albums: Map<String, List<String>>) {
        val json = org.json.JSONObject()
        albums.forEach { (name, uris) ->
            val array = org.json.JSONArray()
            uris.distinct().forEach { array.put(it) }
            json.put(name, array)
        }
        prefs.edit().putString("custom_albums_json", json.toString()).apply()
    }

    private fun customAlbumCoverKey(name: String) = "custom_album_cover:$name"

    private fun setCustomAlbumCover(name: String, uri: String?) {
        prefs.edit().apply {
            if (uri.isNullOrBlank()) remove(customAlbumCoverKey(name))
            else putString(customAlbumCoverKey(name), uri)
        }.apply()
    }

    private fun chooseCustomAlbumCover(name: String, members: List<MediaItem>) {
        if (members.isEmpty()) {
            Toast.makeText(this, "相簿为空，无法设置封面", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = members.map { it.name.ifBlank { if (it.isVideo) "视频" else "照片" } }.toTypedArray()
        AlertDialog.Builder(this).setTitle("选择「$name」的封面")
            .setItems(labels) { _, which ->
                setCustomAlbumCover(name, members[which].uri.toString())
                Toast.makeText(this, "相簿封面已更新", Toast.LENGTH_SHORT).show()
                renderPage()
            }.setNegativeButton("取消", null).show()
    }

    private fun moveCustomAlbum(name: String, delta: Int) {
        val names = customAlbumOrder(readCustomAlbums().keys.toSet()).toMutableList()
        val from = names.indexOf(name)
        val to = (from + delta).coerceIn(0, names.lastIndex)
        if (from < 0 || from == to) {
            Toast.makeText(this, if (delta < 0) "已经是最前面的相簿" else "已经是最后面的相簿", Toast.LENGTH_SHORT).show()
            return
        }
        val moved = names.removeAt(from)
        names.add(to, moved)
        val array = org.json.JSONArray()
        names.forEach { array.put(it) }
        prefs.edit().putString("custom_album_order", array.toString()).apply()
        renderPage()
    }

    private fun customAlbumOrder(names: Set<String>): List<String> {
        val saved = mutableListOf<String>()
        try {
            val array = org.json.JSONArray(prefs.getString("custom_album_order", "[]"))
            for (i in 0 until array.length()) array.optString(i).takeIf { it in names && it !in saved }?.let { saved.add(it) }
        } catch (_: Exception) { }
        names.forEach { if (it !in saved) saved.add(it) }
        return saved
    }

    private fun createCustomAlbum(initialUris: List<String> = emptyList()) {
        val nameInput = EditText(this).apply { hint = "输入相簿名" }
        AlertDialog.Builder(this).setTitle("新建相簿")
            .setView(nameInput)
            .setNegativeButton("取消", null)
            .setPositiveButton("创建") { _, _ ->
                val name = nameInput.text.toString().trim()
                if (name.isBlank()) {
                    Toast.makeText(this, "请输入相簿名", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val albums = readCustomAlbums()
                if (albums.containsKey(name)) {
                    Toast.makeText(this, "这个相簿名称已存在", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                albums[name] = initialUris.toMutableList()
                writeCustomAlbums(albums)
                Toast.makeText(this, "已创建相簿", Toast.LENGTH_SHORT).show()
                if (initialUris.isNotEmpty()) exitSelection() else renderPage()
            }.show()
    }

    private fun addSelectionToAlbum() {
        val uris = selectedItems.map { it.toString() }
        if (uris.isEmpty()) return
        val albums = readCustomAlbums()
        val names = albums.keys.toMutableList()
        names.add("＋ 新建相簿")
        AlertDialog.Builder(this).setTitle("添加到相簿").setItems(names.toTypedArray()) { _, which ->
            if (which == names.lastIndex) {
                createCustomAlbum(uris)
            } else {
                val target = albums[names[which]] ?: mutableListOf()
                target.addAll(uris)
                albums[names[which]] = target.distinct().toMutableList()
                writeCustomAlbums(albums)
                Toast.makeText(this, "已添加到「${names[which]}」", Toast.LENGTH_SHORT).show()
                exitSelection()
            }
        }.show()
    }

    private fun showAlbums() {
        val scroller = ScrollView(this).apply {
            clipToPadding = false
            setPadding(0, 0, 0, dp(86))
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(24))
        }
        fun section(label: String) {
            list.addView(text(label, 22f, ink, true).apply {
                setPadding(dp(2), dp(14), 0, dp(12))
            })
        }
        section("我的相簿")
        val createAlbum = TextView(this).apply {
            text = "＋  新建相簿"
            textSize = 15f
            setTextColor(blue)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(14), 0)
            background = rounded(Color.rgb(238, 244, 255), dp(13).toFloat())
            setOnClickListener { createCustomAlbum() }
        }
        list.addView(createAlbum, LinearLayout.LayoutParams(-1, dp(48)).apply { bottomMargin = dp(8) })
        val groups = allItems.groupBy { it.bucket }.toList().sortedByDescending { it.second.size }
        val utilityGrid = GridLayout(this).apply { columnCount = 2; useDefaultMargins = false }
        fun screenshotCount(): Int = allItems.count { item ->
            val name = item.name.lowercase(Locale.ROOT)
            val bucket = item.bucket.lowercase(Locale.ROOT)
            name.contains("screenshot") || name.contains("screen_shot") || name.contains("截屏") || name.contains("屏幕截图") ||
                bucket.contains("screenshot") || bucket.contains("截屏") || bucket.contains("屏幕截图")
        }
        val shortcuts = mutableListOf(
            Triple("♡", "个人收藏", Page.FAVORITES) to allItems.count { isFavorite(it.uri) },
            Triple("🔒", "已隐藏", Page.HIDDEN) to (vaultDir().listFiles()?.count(VaultStoragePolicy::isEncryptedVaultFile) ?: 0),
            Triple("▶", "视频", Page.VIDEOS) to allItems.count { it.isVideo },
            Triple("▧", "屏幕截图", Page.SCREENSHOTS) to screenshotCount()
        )
        if (Build.VERSION.SDK_INT >= 30) {
            shortcuts.add(Triple("⌫", "最近删除", Page.RECENTLY_DELETED) to recentlyDeletedItems.size)
        }
        shortcuts.forEach { (entry, count) ->
            val (symbol, label, target) = entry
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(9), dp(10))
                background = rounded(Color.WHITE, dp(17).toFloat())
                elevation = dp(1).toFloat()
                isClickable = true
                isFocusable = true
                setOnClickListener { navigate(target) }
            }
            val iconPlate = FrameLayout(this).apply {
                background = rounded(Color.rgb(239, 244, 255), dp(13).toFloat())
                addView(text(symbol, 23f, blue, true).apply {
                    gravity = Gravity.CENTER
                    textAlignment = View.TEXT_ALIGNMENT_CENTER
                }, FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER))
            }
            tile.addView(iconPlate, LinearLayout.LayoutParams(dp(44), dp(44)))
            val labels = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
            labels.addView(text(label, 14f, ink, true))
            labels.addView(text("$count 项", 11f, muted).apply { setPadding(0, dp(3), 0, 0) })
            tile.addView(labels, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(9) })
            tile.addView(text("›", 22f, Color.rgb(174, 174, 180)))
            val params = GridLayout.LayoutParams().apply {
                width = 0; height = dp(70)
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(dp(3), dp(3), dp(3), dp(3))
            }
            utilityGrid.addView(tile, params)
        }
        section("照片与视频文件夹")
        val albumGrid = GridLayout(this).apply { columnCount = 4; useDefaultMargins = false }
        groups.forEach { (name, items) ->
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(Color.WHITE, dp(17).toFloat())
                elevation = dp(2).toFloat()
                clipToOutline = true
                setOnClickListener {
                    selectedAlbumName = name.ifBlank { "未命名相簿" }
                    selectedAlbumItems = items
                    page = Page.ALBUM_DETAIL
                    selecting = false
                    selectedItems.clear()
                    renderPage()
                }
            }
            val cover = preview(items.first().uri, -1, dp(66))
            cover.layoutParams = LinearLayout.LayoutParams(-1, dp(68))
            tile.addView(cover)
            val labels = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(5), dp(6), dp(4), dp(7))
            }
            labels.addView(text(name.ifBlank { "未命名" }, 11f, ink, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
            val photoCount = items.count { !it.isVideo }
            val videoCount = items.count { it.isVideo }
            labels.addView(text("${photoCount}图 · ${videoCount}视频", 9f, muted).apply { setPadding(0, dp(2), 0, 0) })
            tile.addView(labels)
            val params = GridLayout.LayoutParams().apply {
                width = 0; height = -2
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(dp(2), dp(3), dp(2), dp(5))
            }
            albumGrid.addView(tile, params)
        }
        list.addView(albumGrid)
        val custom = readCustomAlbums()
        if (custom.isNotEmpty()) {
            section("自建相簿")
            val customGrid = GridLayout(this).apply { columnCount = 4; useDefaultMargins = false }
            val orderedNames = customAlbumOrder(custom.keys)
            orderedNames.forEach { name ->
                val uriStrings = custom[name] ?: mutableListOf()
                val members = uriStrings.mapNotNull { uriText -> allItems.firstOrNull { it.uri.toString() == uriText } }
                val tile = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(Color.WHITE, dp(17).toFloat())
                    elevation = dp(2).toFloat()
                    clipToOutline = true
                    setOnClickListener {
                        selectedAlbumName = name
                        selectedAlbumItems = members
                        page = Page.ALBUM_DETAIL
                        selecting = false
                        selectedItems.clear()
                        renderPage()
                    }
                    setOnLongClickListener {
                        AlertDialog.Builder(this@MainActivity).setItems(arrayOf("设置封面", "恢复默认封面", "上移相簿", "下移相簿", "重命名", "删除相簿")) { _, choice ->
                            if (choice == 0) {
                                chooseCustomAlbumCover(name, members)
                            } else if (choice == 1) {
                                setCustomAlbumCover(name, null)
                                Toast.makeText(this@MainActivity, "已恢复默认封面", Toast.LENGTH_SHORT).show()
                                renderPage()
                            } else if (choice == 2) {
                                moveCustomAlbum(name, -1)
                            } else if (choice == 3) {
                                moveCustomAlbum(name, 1)
                            } else if (choice == 4) {
                                val input = EditText(this@MainActivity).apply { setText(name) }
                                AlertDialog.Builder(this@MainActivity).setTitle("重命名相簿").setView(input)
                                    .setNegativeButton("取消", null).setPositiveButton("保存") { _, _ ->
                                        val nextName = input.text.toString().trim()
                                        val current = readCustomAlbums()
                                        if (nextName.isNotBlank() && (nextName == name || !current.containsKey(nextName))) {
                                            val order = customAlbumOrder(current.keys.toSet()).toMutableList()
                                            val oldIndex = order.indexOf(name)
                                            val contents = current.remove(name) ?: mutableListOf()
                                            current[nextName] = contents
                                            if (oldIndex >= 0) order[oldIndex] = nextName
                                            val orderJson = org.json.JSONArray()
                                            order.forEach { orderJson.put(it) }
                                            prefs.edit().putString("custom_album_order", orderJson.toString()).apply()
                                            val oldCover = prefs.getString(customAlbumCoverKey(name), null)
                                            writeCustomAlbums(current)
                                            if (oldCover != null) {
                                                setCustomAlbumCover(nextName, oldCover)
                                                setCustomAlbumCover(name, null)
                                            }
                                            renderPage()
                                        } else Toast.makeText(this@MainActivity, "名称无效或已存在", Toast.LENGTH_SHORT).show()
                                    }.show()
                            } else {
                                AlertDialog.Builder(this@MainActivity).setMessage("删除相簿？照片不会从设备中删除。")
                                    .setNegativeButton("取消", null).setPositiveButton("删除") { _, _ ->
                                        val current = readCustomAlbums()
                                        current.remove(name)
                                        writeCustomAlbums(current)
                                        setCustomAlbumCover(name, null)
                                        renderPage()
                                    }.show()
                            }
                        }
                        true
                    }
                }
                val savedCover = prefs.getString(customAlbumCoverKey(name), null)
                val chosenCover = savedCover?.let { saved -> members.firstOrNull { it.uri.toString() == saved } }
                if (savedCover != null && chosenCover == null) setCustomAlbumCover(name, null)
                val coverItem = chosenCover ?: members.firstOrNull()
                val cover = if (coverItem != null) preview(coverItem.uri, -1, dp(142)) else ImageView(this).apply {
                    setBackgroundColor(Color.rgb(225, 229, 238))
                    scaleType = ImageView.ScaleType.CENTER
                    setImageResource(android.R.drawable.ic_menu_gallery)
                }
                cover.layoutParams = LinearLayout.LayoutParams(-1, dp(68))
                tile.addView(cover)
                val labels = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(5), dp(6), dp(4), dp(7))
                }
                labels.addView(text(name, 11f, ink, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                labels.addView(text("${members.size} 项", 9f, muted).apply { setPadding(0, dp(2), 0, 0) })
                tile.addView(labels)
                customGrid.addView(tile, GridLayout.LayoutParams().apply {
                    width = 0; height = -2
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    setMargins(dp(2), dp(3), dp(2), dp(5))
                })
            }
            list.addView(customGrid)
        }
        if (groups.isEmpty() && custom.isEmpty()) {
            list.addView(text("还没有相簿", 14f, muted).apply { setPadding(dp(4), dp(8), 0, dp(20)) })
        }
        section("其他选项")
        list.addView(utilityGrid)
        scroller.addView(list)
        content.addView(scroller)
    }

    private fun removeSelectionFromCustomAlbum() {
        if (selectedItems.isEmpty()) return
        val albums = readCustomAlbums()
        val members = albums[selectedAlbumName] ?: run {
            Toast.makeText(this, "当前不是自建相簿", Toast.LENGTH_SHORT).show()
            return
        }
        val removeUris = selectedItems.map { it.toString() }.toSet()
        albums[selectedAlbumName] = members.filterNot { it in removeUris }.toMutableList()
        val currentCover = prefs.getString(customAlbumCoverKey(selectedAlbumName), null)
        if (currentCover != null && currentCover in removeUris) setCustomAlbumCover(selectedAlbumName, null)
        writeCustomAlbums(albums)
        selectedAlbumItems = selectedAlbumItems.filterNot { selectedItems.contains(it.uri) }
        Toast.makeText(this, "已从相簿移除，设备原照片不会删除", Toast.LENGTH_SHORT).show()
        exitSelection()
    }

    private fun showGrid(items: List<MediaItem>) {
        if (selecting) {
            val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(4), dp(12), dp(4)) }
            bar.addView(text("已选 ${selectedItems.size} 项", 14f, ink, true), LinearLayout.LayoutParams(0, dp(44), 1f))
            fun action(label: String, click: () -> Unit) {
                bar.addView(TextView(this).apply {
                    text = label
                    textSize = 12f
                    setTextColor(blue)
                    gravity = Gravity.CENTER
                    background = glassSurface(dp(15).toFloat(), false)
                    setPadding(dp(9), dp(8), dp(9), dp(8))
                    setOnClickListener { click() }
                })
            }
            action("全选") { selectedItems.clear(); selectedItems.addAll(items.map { it.uri }); renderPage() }
            action("反选") { items.forEach { if (!selectedItems.add(it.uri)) selectedItems.remove(it.uri) }; renderPage() }
            if (page == Page.HIDDEN) {
                action("恢复") { restoreSelectedVaultFiles() }
            } else if (page == Page.RECENTLY_DELETED) {
                action("恢复") { restoreSelected() }
                action("永久删除") { permanentlyDeleteSelected() }
            } else {
                action("收藏") { items.filter { selectedItems.contains(it.uri) }.forEach { toggleFavorite(it, false) }; exitSelection() }
                action("加入相簿") { addSelectionToAlbum() }
                if (page == Page.ALBUM_DETAIL && readCustomAlbums().containsKey(selectedAlbumName)) {
                    action("移出相簿") { removeSelectionFromCustomAlbum() }
                }
                action("分享") { shareSelected(items) }
                action("隐藏") { hideSelectedItems(items) }
                action("删除") { trashSelected() }
            }
            action("完成") { exitSelection() }
            content.addView(bar)
        }
        val gridRows = buildGridRows(items)
        val gridLayout = GridLayoutManager(this, columns).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int = if (gridRows[position] is GridRow.Header) columns else 1
            }
        }
        val recycler = RecyclerView(this).apply {
            layoutManager = gridLayout
            setHasFixedSize(true)
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(0, 0, 0, dp(86))
            clipToPadding = false
        }
        val adapter = GalleryAdapter(gridRows, { selectedItems.contains(it.uri) },
            { item -> if (selecting) { if (!selectedItems.add(item.uri)) selectedItems.remove(item.uri); renderPage() } else openViewer(item) },
            { item -> if (!selecting) selecting = true; selectedItems.add(item.uri); renderPage() })
        recycler.adapter = adapter
        recycler.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(outRect: android.graphics.Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                val position = parent.getChildAdapterPosition(view)
                if (position != RecyclerView.NO_POSITION && gridRows[position] is GridRow.Photo) {
                    outRect.set(0, 0, 0, 0)
                }
            }
        })
        val gridScaleDetector = android.view.ScaleGestureDetector(this, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private var accumulatedScale = 1f
            private var startColumns = columns
            private var lastAppliedColumns = columns
            override fun onScaleBegin(detector: android.view.ScaleGestureDetector): Boolean {
                accumulatedScale = 1f
                startColumns = columns
                lastAppliedColumns = columns
                for (i in 0 until recycler.childCount) {
                    val cell = recycler.getChildAt(i) as? FrameLayout ?: continue
                    (cell.getChildAt(0) as? ImageView)?.animate()?.cancel()
                }
                return true
            }
            override fun onScale(detector: android.view.ScaleGestureDetector): Boolean {
                accumulatedScale = (accumulatedScale * detector.scaleFactor).coerceIn(0.42f, 2.2f)
                val nextColumns = (startColumns / accumulatedScale).roundToInt().coerceIn(2, 7)
                if (nextColumns != lastAppliedColumns) {
                    lastAppliedColumns = nextColumns
                    columns = nextColumns
                    gridLayout.spanCount = nextColumns
                    adapter.notifyItemRangeChanged(0, adapter.itemCount, "grid_density")
                    recycler.requestLayout()
                }
                // Animate only the bitmap inside each fixed tile; tile boundaries stay flush.
                val tileScale = (accumulatedScale * nextColumns.toFloat() / startColumns.toFloat()).coerceIn(0.72f, 1.38f)
                for (i in 0 until recycler.childCount) {
                    val cell = recycler.getChildAt(i) as? FrameLayout ?: continue
                    if (recycler.getChildAdapterPosition(cell) == RecyclerView.NO_POSITION) continue
                    val image = cell.getChildAt(0) as? ImageView ?: continue
                    image.pivotX = (detector.focusX - cell.left).coerceIn(0f, image.width.toFloat())
                    image.pivotY = (detector.focusY - cell.top).coerceIn(0f, image.height.toFloat())
                    image.scaleX = tileScale
                    image.scaleY = tileScale
                }
                return true
            }
            override fun onScaleEnd(detector: android.view.ScaleGestureDetector) {
                for (i in 0 until recycler.childCount) {
                    val cell = recycler.getChildAt(i) as? FrameLayout ?: continue
                    val image = cell.getChildAt(0) as? ImageView ?: continue
                    image.animate().cancel()
                    image.animate().scaleX(1f).scaleY(1f).setDuration(140L)
                        .setInterpolator(android.view.animation.DecelerateInterpolator(1.35f)).start()
                }
            }
        })
        // Keep decoded thumbnails and holders warm while changing grid density.
        // Avoid RecyclerView's change animations, which otherwise make pinch zoom feel like
        // every thumbnail is being reloaded.
        recycler.setHasFixedSize(true)
        recycler.setItemViewCacheSize(36)
        recycler.itemAnimator = null
        recycler.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, event: MotionEvent): Boolean {
                gridScaleDetector.onTouchEvent(event)
                return false
            }
        })
        content.addView(recycler, LinearLayout.LayoutParams(-1, 0, 1f))
        if (items.isEmpty()) content.addView(text("这里还没有内容", 15f, muted).apply { gravity = Gravity.CENTER; setPadding(0, dp(50), 0, 0) })
    }

    private sealed class GridRow {
        data class Header(val label: String) : GridRow()
        data class Photo(val item: MediaItem) : GridRow()
    }

    private fun buildGridRows(items: List<MediaItem>): List<GridRow> {
        val rows = mutableListOf<GridRow>()
        var lastDay = ""
        val formatter = SimpleDateFormat("yyyy年M月d日", Locale.CHINA)
        items.forEach { item ->
            val day = formatter.format(Date(item.date * 1000L))
            if (day != lastDay) { rows.add(GridRow.Header(day)); lastDay = day }
            rows.add(GridRow.Photo(item))
        }
        return rows
    }

    private inner class GalleryAdapter(
        private val rows: List<GridRow>,
        private val selected: (MediaItem) -> Boolean,
        private val onClick: (MediaItem) -> Unit,
        private val onLongClick: (MediaItem) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemViewType(position: Int) = if (rows[position] is GridRow.Header) 0 else 1
        override fun getItemCount() = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, type: Int): RecyclerView.ViewHolder {
            if (type == 0) {
                val label = text("", 17f, ink, true).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    minHeight = dp(46)
                    setPadding(dp(14), dp(10), dp(8), dp(4))
                    letterSpacing = -0.015f
                }
                return object : RecyclerView.ViewHolder(label) {}
            }
            val size = resources.displayMetrics.widthPixels / columns
            val frame = FrameLayout(this@MainActivity).apply {
                layoutParams = ViewGroup.LayoutParams(size, size)
                clipToOutline = true
            }
            val photo = ImageView(this@MainActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = FrameLayout.LayoutParams(-1, -1)
            }
            frame.addView(photo)
            return PhotoHolder(frame, photo)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
            if (payloads.contains("grid_density")) {
                if (holder is PhotoHolder) {
                    val cellSize = resources.displayMetrics.widthPixels / columns
                    holder.frame.layoutParams = holder.frame.layoutParams.apply {
                        width = cellSize
                        height = cellSize
                    }
                }
                return
            }
            onBindViewHolder(holder, position)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is GridRow.Header -> (holder.itemView as TextView).text = row.label
                is GridRow.Photo -> {
                    val h = holder as PhotoHolder
                    val item = row.item
                    val cellSize = resources.displayMetrics.widthPixels / columns
                    h.frame.layoutParams = h.frame.layoutParams.apply { width = cellSize; height = cellSize }
                    h.photo.contentDescription = (if (item.isVideo) "视频：" else "照片：") + item.name
                    h.frame.contentDescription = h.photo.contentDescription
                    Glide.with(h.photo).load(item.uri).centerCrop().thumbnail(0.12f).into(h.photo)
                    h.frame.findViewWithTag<View>("video_badge")?.let { h.frame.removeView(it) }
                    h.frame.findViewWithTag<View>("selected_badge")?.let { h.frame.removeView(it) }
                    h.frame.findViewWithTag<View>("favorite_badge")?.let { h.frame.removeView(it) }
                    if (isFavorite(item.uri)) {
                        val heart = text("♥", 15f, Color.WHITE, true).apply {
                            tag = "favorite_badge"
                            setShadowLayer(4f, 1f, 1f, Color.BLACK)
                            layoutParams = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply {
                                setMargins(dp(8), 0, 0, dp(5))
                            }
                        }
                        h.frame.addView(heart)
                    }
                    if (item.isVideo) {
                        val badge = text("▶", 13f, Color.WHITE, true).apply {
                            tag = "video_badge"; setShadowLayer(4f, 1f, 1f, Color.BLACK)
                            layoutParams = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(8), dp(6)) }
                        }
                        h.frame.addView(badge)
                    }
                    if (selecting) {
                        val isChecked = selected(item)
                        val mark = text(if (isChecked) "✓" else "", 14f, Color.WHITE, true).apply {
                            tag = "selected_badge"
                            gravity = Gravity.CENTER
                            background = android.graphics.drawable.GradientDrawable().apply {
                                shape = android.graphics.drawable.GradientDrawable.OVAL
                                setColor(if (isChecked) blue else Color.argb(150, 25, 25, 28))
                                setStroke(dp(2), if (isChecked) Color.WHITE else Color.argb(235, 255, 255, 255))
                            }
                            elevation = dp(3).toFloat()
                            layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.TOP or Gravity.END).apply {
                                setMargins(0, dp(7), dp(7), 0)
                            }
                        }
                        h.frame.addView(mark)
                    }
                    h.frame.setOnClickListener { onClick(item) }
                    h.frame.setOnLongClickListener { onLongClick(item); true }
                }
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is PhotoHolder) {
                Glide.with(holder.photo).clear(holder.photo)
                holder.photo.setImageDrawable(null)
                holder.frame.setOnClickListener(null)
                holder.frame.setOnLongClickListener(null)
                // Keep the PhotoHolder ImageView attached; RecyclerView may reuse this holder.
            }
            super.onViewRecycled(holder)
        }

        private inner class PhotoHolder(val frame: FrameLayout, val photo: ImageView) : RecyclerView.ViewHolder(frame)
    }

    private fun preview(uri: Uri, w: Int, h: Int): ImageView {
        return ImageView(this).apply {
            layoutParams = ViewGroup.LayoutParams(w, h)
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.LTGRAY); Glide.with(this@MainActivity).load(uri).centerCrop().into(this)
        }
    }

    private fun applyImmersiveFlags(window: android.view.Window) {
        // targetSdk 35 enforces edge-to-edge on modern Android. Use the
        // compat insets controller as the primary path, then keep the legacy
        // flags for older system UI implementations and vendor ROMs.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )
    }

    private fun immersiveDialog(contentView: View, secure: Boolean = false): android.app.Dialog {
        val dialog = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.setContentView(contentView)
        dialog.setOnShowListener {
            dialog.window?.apply {
                if (Build.VERSION.SDK_INT >= 23) {
                    val peakRate = windowManager.defaultDisplay?.supportedModes?.maxByOrNull { it.refreshRate }?.refreshRate ?: 0f
                    if (peakRate >= 90f) attributes = attributes.apply { preferredRefreshRate = peakRate }
                }
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                setBackgroundDrawableResource(android.R.color.black)
                statusBarColor = Color.BLACK
                navigationBarColor = Color.BLACK
                if (secure) addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                applyImmersiveFlags(this)
                decorView.post { applyImmersiveFlags(this) }
            }
        }
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        return dialog
    }

    private fun openViewer(item: MediaItem) {
        if (item.isVideo) {
            var createdPlayer: ExoPlayer? = null
            try {
                val player = ExoPlayer.Builder(this).build()
                createdPlayer = player
                val playerView = PlayerView(this).apply {
                    useController = true
                    keepScreenOn = true
                    controllerAutoShow = false
                    controllerShowTimeoutMs = 2800
                    controllerHideOnTouch = false
                    // Keep the transport simple and uncluttered, closer to a photo-library viewer.
                    setShowPreviousButton(false)
                    setShowNextButton(false)
                    setShowRewindButton(false)
                    setShowFastForwardButton(false)
                    setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                    setKeepContentOnPlayerReset(true)
                    setShutterBackgroundColor(Color.BLACK)
                    resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
                    this.player = player
                }
                val frame = FrameLayout(this).apply {
                    setBackgroundColor(Color.BLACK)
                    addView(playerView, FrameLayout.LayoutParams(-1, -1).apply {
                        topMargin = dp(88)
                        bottomMargin = dp(148)
                    })
                }
                val videoTitle = text(item.name, 14f, Color.WHITE, true).apply {
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                }
                frame.addView(videoTitle, FrameLayout.LayoutParams(0, dp(42), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                    leftMargin = dp(70); rightMargin = dp(70); topMargin = dp(25)
                })
                val videoDate = text(SimpleDateFormat("yyyy年M月d日  HH:mm", Locale.CHINA).format(Date(item.date * 1000L)), 11f, Color.argb(225,255,255,255)).apply {
                    gravity = Gravity.CENTER
                }
                frame.addView(videoDate, FrameLayout.LayoutParams(-1, dp(20), Gravity.TOP).apply { topMargin = dp(65) })
                val videoFooter = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    background = glassSurface(dp(26).toFloat(), false)
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                }
                listOf("分享", "收藏", "信息", "编辑", "更多").forEach { label ->
                    videoFooter.addView(text(label, 12f, Color.WHITE, true).apply {
                        gravity = Gravity.CENTER
                        setOnClickListener {
                            when (label) {
                                "分享" -> {
                                    val share = Intent(Intent.ACTION_SEND).apply {
                                        type = contentResolver.getType(item.uri) ?: "video/*"
                                        putExtra(Intent.EXTRA_STREAM, item.uri)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    startActivity(Intent.createChooser(share, "分享视频"))
                                }
                                "收藏" -> toggleFavorite(item)
                                "信息" -> showItemInfo(item)
                                "编辑" -> editPhoto(item)
                                else -> itemActions(item)
                            }
                        }
                    }, LinearLayout.LayoutParams(0, dp(42), 1f))
                }
                frame.addView(videoFooter, FrameLayout.LayoutParams(-1, dp(58), Gravity.BOTTOM).apply {
                    leftMargin = dp(16); rightMargin = dp(16); bottomMargin = dp(12)
                })
                val gestureIndicator = text("", 17f, Color.WHITE, true).apply {
                    gravity = Gravity.CENTER
                    background = rounded(Color.argb(185, 25, 25, 30), dp(28).toFloat())
                    visibility = View.GONE
                    setPadding(dp(22), dp(12), dp(22), dp(12))
                    elevation = dp(8).toFloat()
                }
                frame.addView(gestureIndicator, FrameLayout.LayoutParams(-2, dp(54), Gravity.CENTER))

                // Show an actual video frame above the timeline while the user scrubs.
                val previewImage = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setBackgroundColor(Color.rgb(35, 35, 40))
                }
                val previewTime = text("0:00", 12f, Color.WHITE, true).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                }
                val previewCard = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    background = rounded(Color.argb(220, 24, 24, 28), dp(12).toFloat())
                    setPadding(dp(4), dp(4), dp(4), dp(4))
                    visibility = View.GONE
                    elevation = dp(12).toFloat()
                    addView(previewImage, LinearLayout.LayoutParams(dp(144), dp(81)))
                    addView(previewTime, LinearLayout.LayoutParams(-1, -2))
                }
                frame.addView(previewCard, FrameLayout.LayoutParams(dp(152), -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                    bottomMargin = dp(104)
                })
                var currentPreviewBitmap: android.graphics.Bitmap? = null
                fun clearScrubPreview() {
                    previewImage.setImageDrawable(null)
                    currentPreviewBitmap?.let { if (!it.isRecycled) it.recycle() }
                    currentPreviewBitmap = null
                }
                val previewActive = AtomicBoolean(false)
                val previewGeneration = AtomicLong(0L)
                val latestPreviewPosition = AtomicLong(0L)
                val previewExecutor = Executors.newSingleThreadExecutor()
                val progressBar = playerView.findViewById<View>(androidx.media3.ui.R.id.exo_progress) as? TimeBar
                progressBar?.addListener(object : TimeBar.OnScrubListener {
                    override fun onScrubStart(timeBar: TimeBar, position: Long) {
                        previewActive.set(true)
                        val generation = previewGeneration.incrementAndGet()
                        latestPreviewPosition.set(position)
                        previewCard.visibility = View.VISIBLE
                        previewExecutor.execute {
                            val retriever = MediaMetadataRetriever()
                            try {
                                retriever.setDataSource(this@MainActivity, item.uri)
                                var lastPosition = -1L
                                while (previewActive.get() && previewGeneration.get() == generation) {
                                    val requested = latestPreviewPosition.get()
                                    if (requested == lastPosition) {
                                        Thread.sleep(35)
                                        continue
                                    }
                                    // Decode close to the preview card's actual display size.
                                    // Full-resolution frames waste memory during rapid timeline scrubbing.
                                    val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                                        retriever.getScaledFrameAtTime(
                                            requested.coerceAtLeast(0L) * 1000L,
                                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                            dp(288),
                                            dp(162)
                                        )
                                    } else {
                                        retriever.getFrameAtTime(
                                            requested.coerceAtLeast(0L) * 1000L,
                                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                                        )
                                    }
                                    lastPosition = requested
                                    if (bitmap != null) {
                                        runOnUiThread {
                                            if (previewActive.get() && previewGeneration.get() == generation && !isFinishing && !isDestroyed) {
                                                val previousBitmap = currentPreviewBitmap
                                                currentPreviewBitmap = bitmap
                                                previewImage.setImageBitmap(bitmap)
                                                if (previousBitmap != null && previousBitmap !== bitmap && !previousBitmap.isRecycled) previousBitmap.recycle()
                                            } else {
                                                bitmap.recycle()
                                            }
                                        }
                                    }
                                }
                            } catch (_: Exception) {
                                // Some protected or unusual video formats do not expose preview frames.
                            } finally {
                                try { retriever.release() } catch (_: Exception) {}
                            }
                        }
                    }

                    override fun onScrubMove(timeBar: TimeBar, position: Long) {
                        latestPreviewPosition.set(position)
                        val seconds = (position / 1000L).coerceAtLeast(0L)
                        previewTime.text = String.format(Locale.ROOT, "%d:%02d", seconds / 60L, seconds % 60L)
                    }

                    override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) {
                        previewActive.set(false)
                        previewGeneration.incrementAndGet()
                        previewCard.visibility = View.GONE
                        clearScrubPreview()
                    }
                })

                var gestureDownX = 0f
                var gestureDownY = 0f
                var gestureStartValue = 0f
                var gestureMode = 0
                var gestureActive = false
                val audioManager = getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
                val maxMusicVolume = audioManager.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val playerGestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
                    override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                        if (playerView.isControllerFullyVisible) playerView.hideController() else playerView.showController()
                        return true
                    }

                    override fun onDoubleTap(e: MotionEvent): Boolean {
                        if (player.isPlaying) player.pause() else player.play()
                        playerView.showController()
                        return true
                    }
                })
                playerView.setOnTouchListener { view, event ->
                    playerGestureDetector.onTouchEvent(event)
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            gestureDownX = event.x
                            gestureDownY = event.y
                            gestureMode = 0
                            gestureActive = false
                            gestureStartValue = if (event.x < view.width / 2f) {
                                val current = window.attributes.screenBrightness
                                if (current >= 0f) current else Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f
                            } else {
                                audioManager.getStreamVolume(android.media.AudioManager.STREAM_MUSIC).toFloat() / maxMusicVolume
                            }
                            // The video surface owns taps so the gesture detector can reliably
                            // toggle the controller. The seek bar is a child view and keeps its
                            // own touch stream for scrubbing.
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = event.x - gestureDownX
                            val dy = event.y - gestureDownY
                            if (gestureMode == 0 && abs(dy) > dp(12) && abs(dy) > abs(dx) * 1.25f) {
                                gestureMode = if (gestureDownX < view.width / 2f) 1 else 2
                                gestureActive = true
                            }
                            if (gestureMode != 0) {
                                val fraction = (gestureStartValue - dy / view.height.coerceAtLeast(1) * 1.5f).coerceIn(0.02f, 1f)
                                if (gestureMode == 1) {
                                    window.attributes = window.attributes.apply { screenBrightness = fraction }
                                    gestureIndicator.text = "☼ 亮度 ${(fraction * 100).toInt()}%"
                                    gestureIndicator.contentDescription = "屏幕亮度 ${(fraction * 100).toInt()}%"
                                } else {
                                    val volume = (fraction * maxMusicVolume).toInt().coerceIn(0, maxMusicVolume)
                                    audioManager.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, volume, 0)
                                    val percent = volume * 100 / maxMusicVolume
                                    gestureIndicator.text = "♫ 音量 $percent%"
                                    gestureIndicator.contentDescription = "媒体音量 $percent%"
                                }
                                gestureIndicator.visibility = View.VISIBLE
                                true
                            } else false
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            val consumed = gestureActive
                            if (consumed) {
                                gestureIndicator.visibility = View.GONE
                                gestureActive = false
                                gestureMode = 0
                            }
                            consumed
                        }
                        else -> gestureActive
                    }
                }
                val close = text("×", 34f, Color.WHITE).apply {
                    gravity = Gravity.CENTER
                    background = rounded(Color.argb(145, 35, 35, 40), dp(25).toFloat())
                }
                frame.addView(close, FrameLayout.LayoutParams(dp(50), dp(50), Gravity.TOP or Gravity.START).apply {
                    setMargins(dp(16), dp(28), 0, 0)
                })
                val more = text("⋯", 28f, Color.WHITE, true).apply {
                    gravity = Gravity.CENTER
                    background = rounded(Color.argb(145, 35, 35, 40), dp(25).toFloat())
                    contentDescription = "更多视频操作"
                }
                frame.addView(more, FrameLayout.LayoutParams(dp(50), dp(50), Gravity.TOP or Gravity.END).apply {
                    setMargins(0, dp(28), dp(16), 0)
                })
                more.setOnClickListener { itemActions(item) }
                var playbackSpeed = 1.0f
                val speed = text("1.0×", 13f, Color.WHITE, true).apply {
                    gravity = Gravity.CENTER
                    background = rounded(Color.argb(145, 35, 35, 40), dp(18).toFloat())
                    contentDescription = "播放速度"
                    setOnClickListener {
                        val rates = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
                        val labels = rates.map { if (it == 1.0f) "正常速度" else "${it}×" }.toTypedArray()
                        val selected = rates.indexOfFirst { it == playbackSpeed }.takeIf { it >= 0 } ?: 2
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("播放速度")
                            .setSingleChoiceItems(labels, selected) { choiceDialog, which ->
                                playbackSpeed = rates[which]
                                player.setPlaybackSpeed(playbackSpeed)
                                text = "${playbackSpeed}×"
                                choiceDialog.dismiss()
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                }
                frame.addView(speed, FrameLayout.LayoutParams(dp(62), dp(42), Gravity.TOP or Gravity.END).apply {
                    setMargins(0, dp(32), dp(74), 0)
                })
                var repeatEnabled = false
                val repeat = text("循环关", 12f, Color.WHITE, true).apply {
                    gravity = Gravity.CENTER
                    background = rounded(Color.argb(145, 35, 35, 40), dp(18).toFloat())
                    contentDescription = "切换视频循环播放"
                    setOnClickListener {
                        repeatEnabled = !repeatEnabled
                        player.repeatMode = if (repeatEnabled) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
                        text = if (repeatEnabled) "单曲循环" else "循环关"
                    }
                }
                frame.addView(repeat, FrameLayout.LayoutParams(dp(76), dp(42), Gravity.TOP or Gravity.END).apply {
                    setMargins(0, dp(82), dp(16), 0)
                })
                // Hide auxiliary actions immediately; the controller listener may not
                // emit an initial callback until the first visibility transition.
                more.visibility = View.GONE
                speed.visibility = View.GONE
                repeat.visibility = View.GONE
                // Keep only the close affordance visible at rest. The auxiliary
                // controls follow the native player controller's auto-hide state.
                playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility: Int ->
                    val controlsVisible = visibility == View.VISIBLE
                    more.visibility = if (controlsVisible) View.VISIBLE else View.GONE
                    speed.visibility = if (controlsVisible) View.VISIBLE else View.GONE
                    repeat.visibility = if (controlsVisible) View.VISIBLE else View.GONE
                })
                ViewCompat.setOnApplyWindowInsetsListener(frame) { _, insets ->
                    val bars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
                    (previewCard.layoutParams as? FrameLayout.LayoutParams)?.let { it.bottomMargin = bars.bottom + dp(104); previewCard.layoutParams = it }
                    (playerView.layoutParams as? FrameLayout.LayoutParams)?.let { it.topMargin = bars.top + dp(88); it.bottomMargin = bars.bottom + dp(148); playerView.layoutParams = it }
                    (videoTitle.layoutParams as? FrameLayout.LayoutParams)?.let { it.topMargin = bars.top + dp(12); videoTitle.layoutParams = it }
                    (videoDate.layoutParams as? FrameLayout.LayoutParams)?.let { it.topMargin = bars.top + dp(54); videoDate.layoutParams = it }
                    (videoFooter.layoutParams as? FrameLayout.LayoutParams)?.let { it.bottomMargin = bars.bottom + dp(12); videoFooter.layoutParams = it }
                    (close.layoutParams as? FrameLayout.LayoutParams)?.let { it.topMargin = bars.top + dp(12); close.layoutParams = it }
                    (more.layoutParams as? FrameLayout.LayoutParams)?.let { it.topMargin = bars.top + dp(12); more.layoutParams = it }
                    (speed.layoutParams as? FrameLayout.LayoutParams)?.let { it.topMargin = bars.top + dp(16); speed.layoutParams = it }
                    (repeat.layoutParams as? FrameLayout.LayoutParams)?.let { it.topMargin = bars.top + dp(66); repeat.layoutParams = it }
                    insets
                }
                val dialog = immersiveDialog(frame)
                activeViewerDialog = dialog
                close.setOnClickListener { dialog.dismiss() }
                dialog.setOnDismissListener {
                    if (activeViewerDialog === dialog) activeViewerDialog = null
                    previewActive.set(false)
                    previewGeneration.incrementAndGet()
                    previewExecutor.shutdownNow()
                    clearScrubPreview()
                    playerView.player = null
                    player.release()
                }
                player.setMediaItem(ExoMediaItem.fromUri(item.uri))
                player.addListener(object : Player.Listener {
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        Toast.makeText(this@MainActivity, "视频播放失败：${error.errorCodeName}", Toast.LENGTH_LONG).show()
                    }
                })
                player.prepare()
                player.playWhenReady = true
            } catch (_: Exception) {
                createdPlayer?.release()
                Toast.makeText(this, "无法打开视频，请检查文件权限或格式", Toast.LENGTH_LONG).show()
            }
            return
        }

        val visibleItems = when (page) {
            Page.ALBUM_DETAIL -> selectedAlbumItems
            Page.RECENTLY_DELETED -> recentlyDeletedItems
            Page.FAVORITES -> allItems.filter { isFavorite(it.uri) }
            Page.SEARCH -> allItems.filter { matchesSearchQuery(it, queryText) }
            Page.VIDEOS -> allItems.filter { it.isVideo }
            Page.SCREENSHOTS -> allItems.filter { media ->
                val name = media.name.lowercase(Locale.ROOT)
                val bucket = media.bucket.lowercase(Locale.ROOT)
                name.contains("screenshot") || name.contains("screen_shot") || name.contains("截屏") ||
                    name.contains("屏幕截图") || bucket.contains("screenshot") ||
                    bucket.contains("截屏") || bucket.contains("屏幕截图")
            }
            else -> allItems
        }
        val pageImages = visibleItems.filter { !it.isVideo }
        val images = if (pageImages.any { it.uri == item.uri }) pageImages else allItems.filter { !it.isVideo }
        if (images.isEmpty()) return
        var index = images.indexOfFirst { it.uri == item.uri }.coerceAtLeast(0)
        val photo = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            isClickable = true
        }
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(photo, FrameLayout.LayoutParams(-1, -1).apply { topMargin = dp(88); bottomMargin = dp(150) })
        }
        val topScrim = View(this).apply {
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.argb(185, 0, 0, 0), Color.TRANSPARENT)
            )
        }
        overlay.addView(topScrim, FrameLayout.LayoutParams(-1, dp(116), Gravity.TOP))

        val filename = text("", 14f, Color.WHITE, true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            gravity = Gravity.CENTER
        }
        overlay.addView(filename, FrameLayout.LayoutParams(0, dp(32), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            leftMargin = dp(76); rightMargin = dp(76); topMargin = dp(18)
        })
        val dateInfo = text("", 11f, Color.argb(220, 255, 255, 255)).apply { gravity = Gravity.CENTER; maxLines = 1 }
        overlay.addView(dateInfo, FrameLayout.LayoutParams(-1, dp(20), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(50) })
        val close = text("×", 32f, Color.WHITE).apply {
            gravity = Gravity.CENTER
            background = rounded(Color.argb(125, 55, 55, 60), dp(25).toFloat())
        }
        overlay.addView(close, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.START).apply {
            setMargins(dp(16), dp(24), 0, 0)
        })
        val more = text("•••", 19f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            background = rounded(Color.argb(125, 55, 55, 60), dp(25).toFloat())
        }
        overlay.addView(more, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply {
            setMargins(0, dp(24), dp(16), 0)
        })

        val bottomPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(10))
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.argb(215, 0, 0, 0), Color.TRANSPARENT)
            )
        }
        val counter = text("", 12f, Color.WHITE).apply { gravity = Gravity.CENTER }
        bottomPanel.addView(counter, LinearLayout.LayoutParams(-1, dp(24)))
        val strip = RecyclerView(this).apply {
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(this@MainActivity, RecyclerView.HORIZONTAL, false)
            overScrollMode = View.OVER_SCROLL_NEVER
            itemAnimator = null
            setPadding(dp(4), dp(2), dp(4), dp(2))
            clipToPadding = false
        }
        bottomPanel.addView(strip, LinearLayout.LayoutParams(-1, dp(54)))
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun viewerAction(symbol: String, label: String, action: () -> Unit) {
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, dp(1), 0, dp(1))
                background = rippleSurface(dp(14).toFloat())
                isClickable = true
                isFocusable = true
                contentDescription = label
                addView(text(symbol, 17f, Color.WHITE, true).apply {
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    layoutParams = LinearLayout.LayoutParams(-1, dp(21))
                })
                addView(text(label, 9f, Color.WHITE).apply {
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    layoutParams = LinearLayout.LayoutParams(-1, dp(15))
                })
                setOnClickListener { action() }
            }
            actionRow.addView(cell, LinearLayout.LayoutParams(0, dp(44), 1f))
        }
        if (page == Page.RECENTLY_DELETED) {
            viewerAction("↶", "恢复") { requestTrashState(listOf(images[index].uri), false, 703) }
            viewerAction("⌫", "永久删除") { requestPermanentDelete(listOf(images[index].uri), 704) }
            viewerAction("ⓘ", "信息") { showItemInfo(images[index]) }
        } else {
            viewerAction("↑", "分享") {
                val current = images[index]
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = contentResolver.getType(current.uri) ?: "image/*"
                    putExtra(Intent.EXTRA_STREAM, current.uri)
                    clipData = ClipData.newUri(contentResolver, "照片", current.uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(share, "分享照片"))
            }
            viewerAction("♡", "收藏") { toggleFavorite(images[index]) }
            viewerAction("ⓘ", "信息") { showItemInfo(images[index]) }
            viewerAction("✎", "编辑") { editPhoto(images[index]) }
            viewerAction("⌫", "删除") { requestTrashState(listOf(images[index].uri), true, 702) }
        }
        bottomPanel.addView(actionRow, LinearLayout.LayoutParams(-1, dp(44)))
        overlay.addView(bottomPanel, FrameLayout.LayoutParams(-1, dp(150), Gravity.BOTTOM))

        fun resetTransform() {
            photo.scaleX = 1f
            photo.scaleY = 1f
            photo.translationX = 0f
            photo.translationY = 0f
        }
        fun displayImage() {
            val current = images[index]
            Glide.with(photo).clear(photo)
            photo.setImageDrawable(android.graphics.drawable.ColorDrawable(Color.BLACK))
            Glide.with(photo)
                .load(current.uri)
                .fitCenter()
                .dontAnimate()
                .placeholder(android.graphics.drawable.ColorDrawable(Color.BLACK))
                .error(android.graphics.drawable.ColorDrawable(Color.BLACK))
                .into(photo)
            filename.text = current.name
            dateInfo.text = SimpleDateFormat("yyyy年M月d日  HH:mm", Locale.CHINA).format(Date(current.date * 1000L))
            counter.text = "${index + 1} / ${images.size}"
            photo.animate().cancel()
            photo.alpha = 1f
            photo.contentDescription = (if (current.isVideo) "视频：" else "照片：") + current.name
            resetTransform()
            strip.adapter?.notifyDataSetChanged()
            strip.scrollToPosition(index)
        }

        var switchingImage = false
        fun selectImage(position: Int) {
            if (position !in images.indices || position == index || switchingImage) return
            switchingImage = true
            val direction = if (position > index) 1f else -1f
            photo.animate().cancel()
            photo.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            photo.animate().translationX(-direction * photo.width * 0.34f)
                .setDuration(125L).setInterpolator(android.view.animation.DecelerateInterpolator(1.15f))
                .withEndAction {
                    index = position
                    displayImage()
                    photo.translationX = direction * photo.width * 0.34f
                    photo.animate().translationX(0f).setDuration(190L)
                        .setInterpolator(android.view.animation.DecelerateInterpolator(1.25f))
                        .withEndAction {
                            photo.setLayerType(View.LAYER_TYPE_NONE, null)
                            switchingImage = false
                        }.start()
                }.start()
        }

        strip.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = images.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val image = ImageView(this@MainActivity).apply {
                    layoutParams = ViewGroup.LayoutParams(dp(52), dp(52))
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = rounded(Color.argb(55, 255, 255, 255), dp(7).toFloat())
                }
                return object : RecyclerView.ViewHolder(image) {}
            }
            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val image = holder.itemView as ImageView
                val currentItem = images[position]
                image.contentDescription = "照片缩略图：${currentItem.name}"
                image.tooltipText = currentItem.name
                Glide.with(image).load(currentItem.uri).override(dp(58), dp(58)).centerCrop().dontAnimate().thumbnail(0.15f).into(image)
                image.alpha = if (position == index) 1f else 0.58f
                image.background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.TRANSPARENT)
                    cornerRadius = dp(7).toFloat()
                    setStroke(if (position == index) dp(2) else dp(1), if (position == index) Color.WHITE else Color.argb(55, 255, 255, 255))
                }
                image.setOnClickListener { selectImage(position) }
            }
            override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
                val image = holder.itemView as ImageView
                Glide.with(image).clear(image)
                image.setImageDrawable(null)
                image.setOnClickListener(null)
                super.onViewRecycled(holder)
            }
        }

        var stripScrubbing = false
        strip.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                stripScrubbing = newState != RecyclerView.SCROLL_STATE_IDLE
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (!stripScrubbing || dx == 0) return
                if (recyclerView.layoutManager !is androidx.recyclerview.widget.LinearLayoutManager) return
                val center = recyclerView.width / 2
                var nearestPosition = RecyclerView.NO_POSITION
                var nearestDistance = Int.MAX_VALUE
                for (childIndex in 0 until recyclerView.childCount) {
                    val child = recyclerView.getChildAt(childIndex) ?: continue
                    val position = recyclerView.getChildAdapterPosition(child)
                    if (position == RecyclerView.NO_POSITION) continue
                    val distance = abs((child.left + child.right) / 2 - center)
                    if (distance < nearestDistance) {
                        nearestDistance = distance
                        nearestPosition = position
                    }
                }
                if (nearestPosition !in images.indices || nearestPosition == index) return
                // While the filmstrip is being dragged, update the large image immediately
                // rather than waiting for a thumbnail tap or an animated page transition.
                val previousPosition = index
                index = nearestPosition
                val current = images[index]
                Glide.with(photo).load(current.uri).fitCenter().dontAnimate()
                    .placeholder(android.graphics.drawable.ColorDrawable(Color.BLACK))
                    .into(photo)
                filename.text = current.name
                counter.text = "${index + 1} / ${images.size}"
                resetTransform()
                // Only refresh the old and new selection borders; rebinding the
                // entire filmstrip on every scroll frame causes avoidable jank.
                strip.adapter?.notifyItemChanged(previousPosition)
                strip.adapter?.notifyItemChanged(nearestPosition)
            }
        })

        ViewCompat.setOnApplyWindowInsetsListener(overlay) { _, insets ->
            val bars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
            (close.layoutParams as? FrameLayout.LayoutParams)?.let { it.topMargin = bars.top + dp(12); close.layoutParams = it }
            (more.layoutParams as? FrameLayout.LayoutParams)?.let { it.topMargin = bars.top + dp(12); more.layoutParams = it }
            (filename.layoutParams as? FrameLayout.LayoutParams)?.let { it.topMargin = bars.top + dp(12); filename.layoutParams = it }
            (dateInfo.layoutParams as? FrameLayout.LayoutParams)?.let { it.topMargin = bars.top + dp(46); dateInfo.layoutParams = it }
            (photo.layoutParams as? FrameLayout.LayoutParams)?.let { it.topMargin = bars.top + dp(88); photo.layoutParams = it }
            (bottomPanel.layoutParams as? FrameLayout.LayoutParams)?.let { it.bottomMargin = bars.bottom; bottomPanel.layoutParams = it }
            insets
        }
        close.setOnClickListener { (overlay.getTag() as? android.app.Dialog)?.dismiss() }
        more.setOnClickListener { itemActions(images[index]) }
        var viewerChromeVisible = true
        val viewerChrome = listOf(topScrim, filename, dateInfo, close, more, bottomPanel)
        fun setViewerChromeVisible(visible: Boolean) {
            viewerChromeVisible = visible
            viewerChrome.forEach { control ->
                control.animate().cancel()
                if (visible) {
                    control.visibility = View.VISIBLE
                    control.alpha = 0f
                    control.animate().alpha(1f).setDuration(150).start()
                } else {
                    control.animate().alpha(0f).setDuration(120).withEndAction {
                        if (!viewerChromeVisible) control.visibility = View.GONE
                    }.start()
                }
            }
        }
        displayImage()

        fun clampPhotoPan() {
            val drawable = photo.drawable
            if (drawable == null || photo.width <= 0 || photo.height <= 0) return
            val intrinsicW = drawable.intrinsicWidth.coerceAtLeast(1).toFloat()
            val intrinsicH = drawable.intrinsicHeight.coerceAtLeast(1).toFloat()
            val fit = minOf(photo.width / intrinsicW, photo.height / intrinsicH)
            val scaledW = intrinsicW * fit * photo.scaleX
            val scaledH = intrinsicH * fit * photo.scaleY
            val maxX = maxOf(0f, (scaledW - photo.width) / 2f)
            val maxY = maxOf(0f, (scaledH - photo.height) / 2f)
            photo.translationX = photo.translationX.coerceIn(-maxX, maxX)
            photo.translationY = photo.translationY.coerceIn(-maxY, maxY)
        }
        val scaleDetector = android.view.ScaleGestureDetector(this, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: android.view.ScaleGestureDetector): Boolean {
                val previous = photo.scaleX
                val next = (previous * detector.scaleFactor).coerceIn(1f, 5f)
                val factor = next / previous
                photo.scaleX = next
                photo.scaleY = next
                if (next <= 1.01f) {
                    photo.translationX = 0f
                    photo.translationY = 0f
                } else {
                    photo.translationX = detector.focusX - (detector.focusX - photo.translationX) * factor
                    photo.translationY = detector.focusY - (detector.focusY - photo.translationY) * factor
                    clampPhotoPan()
                }
                return true
            }
        })
        val tapDetector = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(event: MotionEvent): Boolean {
                // Match the iOS Photos interaction: one tap fades the viewer chrome
                // (top actions and bottom filmstrip) in or out; a double tap remains zoom.
                setViewerChromeVisible(!viewerChromeVisible)
                return true
            }

            override fun onDoubleTap(event: MotionEvent): Boolean {
                photo.animate().cancel()
                val currentScale = photo.scaleX.coerceAtLeast(1f)
                val targetScale = if (currentScale > 1.05f) 1f else 2.5f
                val targetX: Float
                val targetY: Float
                if (targetScale <= 1f) {
                    targetX = 0f
                    targetY = 0f
                } else {
                    val centerX = photo.width / 2f
                    val centerY = photo.height / 2f
                    targetX = photo.translationX + (event.x - centerX - photo.translationX) *
                        (1f - targetScale / currentScale)
                    targetY = photo.translationY + (event.y - centerY - photo.translationY) *
                        (1f - targetScale / currentScale)
                }
                photo.animate()
                    .scaleX(targetScale).scaleY(targetScale)
                    .translationX(targetX).translationY(targetY)
                    .setDuration(190)
                    .withEndAction {
                        if (targetScale <= 1f) resetTransform() else clampPhotoPan()
                    }.start()
                return true
            }
        })
        var downX = 0f
        var downY = 0f
        var lastX = 0f
        var lastY = 0f
        var moved = false
        photo.setOnTouchListener { _, event ->
            tapDetector.onTouchEvent(event)
            scaleDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x; downY = event.y
                    lastX = event.x; lastY = event.y
                    moved = false
                }
                MotionEvent.ACTION_POINTER_DOWN -> moved = true
                MotionEvent.ACTION_MOVE -> {
                    if (!scaleDetector.isInProgress && photo.scaleX > 1.01f && event.pointerCount == 1) {
                        val dx = event.x - lastX
                        val dy = event.y - lastY
                        photo.translationX += dx
                        photo.translationY += dy
                        clampPhotoPan()
                        moved = moved || abs(event.x - downX) > dp(5) || abs(event.y - downY) > dp(5)
                    }
                    lastX = event.x; lastY = event.y
                }
                MotionEvent.ACTION_UP -> {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    if (photo.scaleX <= 1.05f && !moved && abs(dx) > dp(58) && abs(dx) > abs(dy)) {
                        val nextIndex = (index + if (dx < 0) 1 else -1).coerceIn(0, images.lastIndex)
                        selectImage(nextIndex)
                    }
                    if (photo.scaleX <= 1.01f) resetTransform()
                }
                MotionEvent.ACTION_CANCEL -> if (photo.scaleX <= 1.01f) resetTransform()
            }
            true
        }

        val dialog = immersiveDialog(overlay)
        activeViewerDialog = dialog
        overlay.setTag(dialog)
        dialog.setOnDismissListener {
            if (activeViewerDialog === dialog) activeViewerDialog = null
            // Stop view-owned work before detaching the viewer so callbacks cannot
            // keep animating or retaining the Activity after the dialog is closed.
            photo.animate().cancel()
            photo.setOnTouchListener(null)
            photo.setImageDrawable(null)
            photo.contentDescription = null
            photo.translationX = 0f
            photo.translationY = 0f
            photo.alpha = 1f
            photo.scaleX = 1f
            photo.scaleY = 1f
            Glide.with(photo).clear(photo)
            strip.stopScroll()
            strip.adapter = null
        }
    }
    private fun itemActions(item: MediaItem) {
        if (page == Page.RECENTLY_DELETED) {
            AlertDialog.Builder(this).setTitle("最近删除")
                .setItems(arrayOf("恢复", "永久删除")) { _, which ->
                    if (which == 0) requestTrashState(listOf(item.uri), false, 703)
                    else requestPermanentDelete(listOf(item.uri), 704)
                }.show()
            return
        }
        AlertDialog.Builder(this).setItems(if (item.isVideo) arrayOf("视频信息", "分享", "加入隐藏相簿", "收藏/取消收藏", "移入最近删除") else arrayOf("照片信息", "编辑照片", "分享", "加入隐藏相簿", "收藏/取消收藏", "移入最近删除")) { _, which ->
            when {
                which == 0 -> showItemInfo(item)
                !item.isVideo && which == 1 -> editPhoto(item)
                (item.isVideo && which == 1) || (!item.isVideo && which == 2) -> { val send = Intent(Intent.ACTION_SEND).setType(if (item.isVideo) "video/*" else "image/*").putExtra(Intent.EXTRA_STREAM, item.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION); startActivity(Intent.createChooser(send, "分享")) }
                (item.isVideo && which == 2) || (!item.isVideo && which == 3) -> importToVault(item.uri)
                (item.isVideo && which == 3) || (!item.isVideo && which == 4) -> toggleFavorite(item)
                (item.isVideo && which == 4) || (!item.isVideo && which == 5) -> requestTrashState(listOf(item.uri), true, 702)
            }
        }.show()
    }

    private fun exifOrientation(uri: Uri): Int {
        return try {
            contentResolver.openInputStream(uri)?.use { input ->
                ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (_: Exception) { ExifInterface.ORIENTATION_NORMAL }
    }

    private fun applyExifOrientation(bitmap: android.graphics.Bitmap, orientation: Int): android.graphics.Bitmap {
        val matrix = android.graphics.Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(-90f)
            else -> return bitmap
        }
        return android.graphics.Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun cropBitmap(bitmap: android.graphics.Bitmap, rect: android.graphics.RectF): android.graphics.Bitmap {
        val left = (rect.left * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
        val top = (rect.top * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
        val right = (rect.right * bitmap.width).toInt().coerceIn(left + 1, bitmap.width)
        val bottom = (rect.bottom * bitmap.height).toInt().coerceIn(top + 1, bitmap.height)
        return android.graphics.Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top)
    }

    private fun editPhoto(item: MediaItem) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try { contentResolver.openInputStream(item.uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } } catch (_: Exception) { }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) { Toast.makeText(this, "无法读取这张照片", Toast.LENGTH_SHORT).show(); return }
        val sample = VaultStoragePolicy.calculateInSampleSize(
            bounds.outWidth,
            bounds.outHeight,
            2048,
            2048
        )
        val decodedPreview = try { contentResolver.openInputStream(item.uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) } } catch (_: Exception) { null }
        if (decodedPreview == null) { Toast.makeText(this, "照片加载失败", Toast.LENGTH_SHORT).show(); return }
        val exifOrientation = exifOrientation(item.uri)
        val bitmap = try { applyExifOrientation(decodedPreview, exifOrientation) } catch (e: Exception) { decodedPreview }
        if (bitmap !== decodedPreview && !decodedPreview.isRecycled) decodedPreview.recycle()

        var rotation = 0f
        var brightness = 0
        var contrast = 100
        var saturation = 100
        val filterNames = listOf("原色", "鲜明", "黑白", "暖色", "冷色", "复古")
        var filterIndex = 0
        val cropRatios = listOf<Pair<String, Float?>>(
            "原始" to null,
            "正方形" to 1f,
            "5:4" to (5f / 4f),
            "4:3" to (4f / 3f),
            "3:2" to (3f / 2f),
            "16:9" to (16f / 9f),
            "9:16" to (9f / 16f)
        )
        var cropIndex = 0
        data class EditorSnapshot(val rotation: Float, val brightness: Int, val contrast: Int, val saturation: Int, val filterIndex: Int, val cropIndex: Int)
        val editHistory = mutableListOf(EditorSnapshot(0f, 0, 100, 100, 0, 0))
        var historyPosition = 0
        var applyingHistory = false
        val image = ImageView(this).apply { setImageBitmap(bitmap); scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.BLACK) }
        val preview = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); addView(image, FrameLayout.LayoutParams(-1, -1)) }
        val cropOverlay = CropOverlay(this, bitmap.width, bitmap.height).apply {
            setCropRatio(null)
            contentDescription = "裁剪框，可在照片内拖动调整取景位置"
        }
        preview.addView(cropOverlay, FrameLayout.LayoutParams(-1, -1))
        val editor = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }
        editor.addView(preview, LinearLayout.LayoutParams(-1, 0, 1f))
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val cropButton = Button(this).apply { text = "裁剪比例：原始" }
        controls.addView(cropButton, LinearLayout.LayoutParams(-1, dp(44)))
        var showingOriginal = false
        val compareButton = Button(this).apply { text = "按住查看原图" }
        controls.addView(compareButton, LinearLayout.LayoutParams(-1, dp(40)))
        val historyRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val undoButton = Button(this).apply { text = "撤销"; isEnabled = false }
        val redoButton = Button(this).apply { text = "重做"; isEnabled = false }
        historyRow.addView(undoButton, LinearLayout.LayoutParams(0, dp(40), 1f))
        historyRow.addView(redoButton, LinearLayout.LayoutParams(0, dp(40), 1f))
        controls.addView(historyRow, LinearLayout.LayoutParams(-1, dp(44)))
        val resetButton = Button(this).apply { text = "重置所有调整" }
        controls.addView(resetButton, LinearLayout.LayoutParams(-1, dp(40)))
        val filterButton = Button(this).apply { text = "滤镜：原色" }
        controls.addView(filterButton, LinearLayout.LayoutParams(-1, dp(44)))
        val brightnessLabel = text("亮度：0", 13f, ink, true)
        val brightnessBar = SeekBar(this).apply { max = 200; progress = 100 }
        val contrastLabel = text("对比度：100%", 13f, ink, true)
        val contrastBar = SeekBar(this).apply { max = 200; progress = 100 }
        val saturationLabel = text("饱和度：100%", 13f, ink, true)
        val saturationBar = SeekBar(this).apply { max = 200; progress = 100 }
        controls.addView(brightnessLabel)
        controls.addView(brightnessBar, LinearLayout.LayoutParams(-1, dp(36)))
        controls.addView(contrastLabel)
        controls.addView(contrastBar, LinearLayout.LayoutParams(-1, dp(36)))
        controls.addView(saturationLabel)
        controls.addView(saturationBar, LinearLayout.LayoutParams(-1, dp(36)))
        for (i in 0 until controls.childCount) {
            (controls.getChildAt(i) as? Button)?.apply {
                isAllCaps = false
                textSize = 14f
                setTextColor(blue)
                backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(241, 245, 252))
                elevation = dp(1).toFloat()
                minHeight = dp(40)
            }
        }
        fun colorMatrix(bright: Int, contrastPercent: Int): android.graphics.ColorMatrix {
            val scale = contrastPercent / 100f
            val offset = 128f * (1f - scale) + bright.toFloat()
            return android.graphics.ColorMatrix(floatArrayOf(
                scale, 0f, 0f, 0f, offset,
                0f, scale, 0f, 0f, offset,
                0f, 0f, scale, 0f, offset,
                0f, 0f, 0f, 1f, 0f
            ))
        }
        fun filterColorMatrix(index: Int): android.graphics.ColorMatrix {
            val matrix = when (index) {
                1 -> floatArrayOf(1.18f, 0f, 0f, 0f, -12f, 0f, 1.18f, 0f, 0f, -12f, 0f, 0f, 1.18f, 0f, -12f, 0f, 0f, 0f, 1f, 0f)
                2 -> floatArrayOf(0.299f, 0.587f, 0.114f, 0f, 0f, 0.299f, 0.587f, 0.114f, 0f, 0f, 0.299f, 0.587f, 0.114f, 0f, 0f, 0f, 0f, 0f, 1f, 0f)
                3 -> floatArrayOf(1.08f, 0f, 0f, 0f, 10f, 0f, 1.00f, 0f, 0f, 3f, 0f, 0f, 0.88f, 0f, -8f, 0f, 0f, 0f, 1f, 0f)
                4 -> floatArrayOf(0.92f, 0f, 0f, 0f, -5f, 0f, 1.02f, 0f, 0f, 0f, 0f, 0f, 1.12f, 0f, 8f, 0f, 0f, 0f, 1f, 0f)
                5 -> floatArrayOf(1.05f, 0.02f, 0f, 0f, 8f, 0f, 0.98f, 0f, 0f, 2f, 0f, 0f, 0.82f, 0f, -12f, 0f, 0f, 0f, 1f, 0f)
                else -> android.graphics.ColorMatrix().array
            }
            return android.graphics.ColorMatrix(matrix)
        }
        fun combinedColorMatrix(bright: Int, contrastPercent: Int, saturationPercent: Int, selectedFilter: Int): android.graphics.ColorMatrix {
            return android.graphics.ColorMatrix(colorMatrix(bright, contrastPercent)).apply {
                postConcat(filterColorMatrix(selectedFilter))
                postConcat(android.graphics.ColorMatrix().apply { setSaturation(saturationPercent / 100f) })
            }
        }
        compareButton.text = "按住查看原图"
        compareButton.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    showingOriginal = true
                    image.colorFilter = null
                    cropOverlay.visibility = View.INVISIBLE
                    compareButton.alpha = 0.72f
                    true
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    showingOriginal = false
                    image.colorFilter = android.graphics.ColorMatrixColorFilter(combinedColorMatrix(brightness, contrast, saturation, filterIndex))
                    cropOverlay.visibility = View.VISIBLE
                    compareButton.alpha = 1f
                    true
                }
                else -> true
            }
        }
        fun updatePreview() {
            brightnessLabel.text = "亮度：${brightness}"
            contrastLabel.text = "对比度：${contrast}%"
            saturationLabel.text = "饱和度：${saturation}%"
            image.colorFilter = if (showingOriginal) null else android.graphics.ColorMatrixColorFilter(combinedColorMatrix(brightness, contrast, saturation, filterIndex))
        }
        fun updateHistoryButtons() {
            undoButton.isEnabled = historyPosition > 0
            redoButton.isEnabled = historyPosition < editHistory.lastIndex
        }
        fun recordEdit() {
            if (applyingHistory) return
            val state = EditorSnapshot(rotation, brightness, contrast, saturation, filterIndex, cropIndex)
            if (editHistory.getOrNull(historyPosition) == state) return
            while (editHistory.size > historyPosition + 1) editHistory.removeAt(editHistory.lastIndex)
            editHistory.add(state)
            if (editHistory.size > 50) editHistory.removeAt(0)
            historyPosition = editHistory.lastIndex
            updateHistoryButtons()
        }
        cropButton.setOnClickListener {
            cropIndex = (cropIndex + 1) % cropRatios.size
            val (label, ratio) = cropRatios[cropIndex]
            cropButton.text = "裁剪比例：$label"
            cropOverlay.setCropRatio(ratio)
            image.setImageBitmap(bitmap)
            image.scaleType = ImageView.ScaleType.FIT_CENTER
            recordEdit()
        }
        fun restoreEdit(state: EditorSnapshot) {
            applyingHistory = true
            rotation = state.rotation
            brightness = state.brightness
            contrast = state.contrast
            saturation = state.saturation
            filterIndex = state.filterIndex
            cropIndex = state.cropIndex
            image.rotation = rotation
            cropOverlay.rotation = rotation
            val (ratioName, ratio) = cropRatios[cropIndex]
            cropOverlay.setCropRatio(ratio)
            cropButton.text = "裁剪比例：$ratioName"
            filterButton.text = "滤镜：${filterNames[filterIndex]}"
            brightnessBar.progress = brightness + 100
            contrastBar.progress = contrast
            saturationBar.progress = saturation
            updatePreview()
            applyingHistory = false
            updateHistoryButtons()
        }
        undoButton.setOnClickListener {
            if (historyPosition > 0) {
                historyPosition--
                restoreEdit(editHistory[historyPosition])
            }
        }
        redoButton.setOnClickListener {
            if (historyPosition < editHistory.lastIndex) {
                historyPosition++
                restoreEdit(editHistory[historyPosition])
            }
        }
        filterButton.setOnClickListener {
            filterIndex = (filterIndex + 1) % filterNames.size
            filterButton.text = "滤镜：${filterNames[filterIndex]}"
            updatePreview()
            recordEdit()
        }
        brightnessBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) { brightness = progress - 100; updatePreview() }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) { recordEdit() }
        })
        contrastBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) { contrast = progress; updatePreview() }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) { recordEdit() }
        })
        saturationBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) { saturation = progress; updatePreview() }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) { recordEdit() }
        })
        updatePreview()
        resetButton.setOnClickListener {
            rotation = 0f
            brightness = 0
            contrast = 100
            saturation = 100
            filterIndex = 0
            cropIndex = 0
            image.rotation = 0f
            cropOverlay.rotation = 0f
            cropOverlay.setCropRatio(null)
            cropButton.text = "裁剪比例：原始"
            filterButton.text = "滤镜：原色"
            brightnessBar.progress = 100
            contrastBar.progress = 100
            saturationBar.progress = 100
            showingOriginal = false
            compareButton.text = "按住查看原图"
            cropOverlay.visibility = View.VISIBLE
            updatePreview()
            recordEdit()
            Toast.makeText(this, "已重置全部编辑调整", Toast.LENGTH_SHORT).show()
        }

        val controlsScroll = ScrollView(this).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(controls, ViewGroup.LayoutParams(-1, -2))
        }
        val controlsHeight = if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) dp(150) else dp(250)
        editor.addView(controlsScroll, LinearLayout.LayoutParams(-1, controlsHeight))
        val dialog = AlertDialog.Builder(this).setTitle("编辑照片").setView(editor)
            .setNegativeButton("取消", null).setNeutralButton("旋转 90°", null)
            .setPositiveButton("保存编辑副本", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(muted)
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setTextColor(blue)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(blue)
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { rotation = (rotation + 90f) % 360f; image.rotation = rotation; cropOverlay.rotation = rotation; recordEdit() }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                saveButton.isEnabled = false
                saveButton.text = "正在保存…"
                Toast.makeText(this, "正在以原始分辨率处理照片，请稍候", Toast.LENGTH_SHORT).show()
                val saveRotation = rotation
                val saveBrightness = brightness
                val saveContrast = contrast
                val saveSaturation = saturation
                val saveFilter = filterIndex
                val saveCropRect = cropOverlay.normalizedCropRect()
                mediaExecutor.execute {
                    var source: android.graphics.Bitmap? = null
                    var adjusted: android.graphics.Bitmap? = null
                    var cropped: android.graphics.Bitmap? = null
                    var output: android.graphics.Bitmap? = null
                    var target: Uri? = null
                    var failure: String? = null
                    try {
                        val decodedOriginal = contentResolver.openInputStream(item.uri)?.use { BitmapFactory.decodeStream(it) }
                            ?: throw IllegalStateException("无法读取原始照片")
                        source = try { applyExifOrientation(decodedOriginal, exifOrientation) } catch (e: Exception) { decodedOriginal }
                        if (source !== decodedOriginal && !decodedOriginal.isRecycled) decodedOriginal.recycle()
                        val base = if (saveBrightness != 0 || saveContrast != 100 || saveSaturation != 100 || saveFilter != 0) {
                            android.graphics.Bitmap.createBitmap(source!!.width, source!!.height, android.graphics.Bitmap.Config.ARGB_8888).also { destination ->
                                val canvas = android.graphics.Canvas(destination)
                                val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG).apply {
                                    colorFilter = android.graphics.ColorMatrixColorFilter(combinedColorMatrix(saveBrightness, saveContrast, saveSaturation, saveFilter))
                                }
                                canvas.drawBitmap(source!!, 0f, 0f, paint)
                                adjusted = destination
                            }
                        } else source!!
                        val cropBase = if (saveCropRect == null) base else cropBitmap(base, saveCropRect).also { cropped = it }
                        output = if (saveRotation == 0f) cropBase else {
                            val matrix = android.graphics.Matrix().apply { postRotate(saveRotation) }
                            android.graphics.Bitmap.createBitmap(cropBase, 0, 0, cropBase.width, cropBase.height, matrix, true)
                        }
                        val values = android.content.ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, "Edited_" + System.currentTimeMillis() + ".jpg")
                            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                            if (Build.VERSION.SDK_INT >= 29) {
                                put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/iPhotoGlass/Edited")
                                put(MediaStore.MediaColumns.IS_PENDING, 1)
                            }
                        }
                        target = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                            ?: throw IllegalStateException("无法创建保存文件")
                        val saved = contentResolver.openOutputStream(target!!)?.use { stream ->
                            output!!.compress(android.graphics.Bitmap.CompressFormat.JPEG, 96, stream)
                        } == true
                        if (!saved) throw IllegalStateException("写入失败")
                        if (Build.VERSION.SDK_INT >= 29) {
                            val publish = android.content.ContentValues().apply {
                                put(MediaStore.MediaColumns.IS_PENDING, 0)
                            }
                            if (contentResolver.update(target!!, publish, null, null) <= 0) {
                                throw IllegalStateException("无法将编辑照片发布到系统相册")
                            }
                        }
                    } catch (_: OutOfMemoryError) {
                        failure = "照片分辨率过高，设备内存不足；原图未被修改"
                    } catch (e: Exception) {
                        failure = e.message ?: "未知错误"
                    } finally {
                        if (output != null && output !== source && output !== adjusted && output !== cropped && !output!!.isRecycled) output!!.recycle()
                        if (cropped != null && cropped !== source && cropped !== adjusted && !cropped!!.isRecycled) cropped!!.recycle()
                        if (adjusted != null && adjusted !== source && !adjusted!!.isRecycled) adjusted!!.recycle()
                        if (source != null && !source!!.isRecycled) source!!.recycle()
                        if (failure != null && target != null) try { contentResolver.delete(target!!, null, null) } catch (_: Exception) { }
                    }
                    runOnUiThread {
                        if (failure == null) {
                            Toast.makeText(this, "已保存编辑后的原始分辨率副本", Toast.LENGTH_SHORT).show()
                            refreshMedia()
                            if (dialog.isShowing) dialog.dismiss()
                        } else {
                            if (dialog.isShowing) {
                                saveButton.isEnabled = true
                                saveButton.text = "保存编辑副本"
                            }
                            Toast.makeText(this, "保存失败：$failure", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
        dialog.setOnDismissListener {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
        dialog.show()
        dialog.window?.let { window ->
            window.setLayout(-1, ViewGroup.LayoutParams.WRAP_CONTENT)
            window.decorView.post {
                val decor = window.decorView
                val bars = ViewCompat.getRootWindowInsets(decor)
                    ?.getInsets(WindowInsetsCompat.Type.systemBars())
                val safeTop = bars?.top ?: dp(24)
                val safeBottom = bars?.bottom ?: dp(24)
                val availableHeight = (resources.displayMetrics.heightPixels - safeTop - safeBottom - dp(24))
                    .coerceAtLeast(dp(320))
                val targetHeight = (availableHeight * 0.94f).toInt()
                val targetWidth = if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
                    (resources.displayMetrics.widthPixels * 0.94f).toInt()
                } else {
                    ViewGroup.LayoutParams.MATCH_PARENT
                }
                window.setLayout(targetWidth, targetHeight)
            }
        }
    }
    private fun showItemInfo(item: MediaItem) {
        var displayName = item.name.ifBlank { "未命名文件" }
        var mime = if (item.isVideo) "video/*" else "image/*"
        var size = -1L
        var width = 0
        var height = 0
        var duration = 0L
        var dateTaken = 0L
        var relativePath = ""
        try {
            val columns = mutableListOf(
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.SIZE
            )
            if (Build.VERSION.SDK_INT >= 29) {
                columns.addAll(listOf(
                    MediaStore.MediaColumns.WIDTH,
                    MediaStore.MediaColumns.HEIGHT,
                    MediaStore.MediaColumns.DATE_TAKEN,
                    MediaStore.MediaColumns.RELATIVE_PATH
                ))
            }
            if (item.isVideo) columns.add(MediaStore.Video.VideoColumns.DURATION)
            contentResolver.query(item.uri, columns.toTypedArray(), null, null, null)?.use { cursor ->
                fun value(column: String): Int = cursor.getColumnIndex(column)
                if (cursor.moveToFirst()) {
                    value(MediaStore.MediaColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { displayName = cursor.getString(it) ?: displayName }
                    value(MediaStore.MediaColumns.MIME_TYPE).takeIf { it >= 0 }?.let { mime = cursor.getString(it) ?: mime }
                    value(MediaStore.MediaColumns.SIZE).takeIf { it >= 0 && !cursor.isNull(it) }?.let { size = cursor.getLong(it) }
                    if (Build.VERSION.SDK_INT >= 29) {
                        value(MediaStore.MediaColumns.WIDTH).takeIf { it >= 0 && !cursor.isNull(it) }?.let { width = cursor.getInt(it) }
                        value(MediaStore.MediaColumns.HEIGHT).takeIf { it >= 0 && !cursor.isNull(it) }?.let { height = cursor.getInt(it) }
                        value(MediaStore.MediaColumns.DATE_TAKEN).takeIf { it >= 0 && !cursor.isNull(it) }?.let { dateTaken = cursor.getLong(it) }
                        value(MediaStore.MediaColumns.RELATIVE_PATH).takeIf { it >= 0 }?.let { relativePath = cursor.getString(it) ?: "" }
                    }
                    if (item.isVideo) value(MediaStore.Video.VideoColumns.DURATION).takeIf { it >= 0 && !cursor.isNull(it) }?.let { duration = cursor.getLong(it) }
                }
            }
        } catch (_: Exception) { }

        val dateMillis = if (dateTaken > 0) dateTaken else item.date * 1000L
        val dateText = if (dateMillis > 0) SimpleDateFormat("yyyy年M月d日 HH:mm", Locale.CHINA).format(Date(dateMillis)) else "未知"
        val sizeText = when {
            size < 0 -> "未知"
            size < 1024 -> "$size B"
            size < 1024L * 1024 -> String.format(Locale.CHINA, "%.1f KB", size / 1024.0)
            size < 1024L * 1024 * 1024 -> String.format(Locale.CHINA, "%.1f MB", size / (1024.0 * 1024))
            else -> String.format(Locale.CHINA, "%.2f GB", size / (1024.0 * 1024 * 1024))
        }
        val details = mutableListOf(
            "文件名" to displayName,
            "日期" to dateText,
            "文件大小" to sizeText,
            "格式" to mime
        )
        if (width > 0 && height > 0) details.add("尺寸" to "$width × $height")
        if (item.isVideo && duration > 0) {
            val seconds = duration / 1000
            details.add("时长" to String.format(Locale.CHINA, "%02d:%02d:%02d", seconds / 3600, (seconds % 3600) / 60, seconds % 60))
        }
        if (relativePath.isNotBlank()) details.add("存储位置" to relativePath)

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(12))
        }
        details.forEach { (label, value) ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(10), 0, dp(10))
            }
            row.addView(text(label, 12f, muted, true))
            row.addView(text(value, 15f, ink).apply {
                setPadding(0, dp(4), 0, 0)
                setTextIsSelectable(true)
            })
            panel.addView(row)
            val line = View(this).apply { setBackgroundColor(Color.rgb(230, 230, 235)) }
            panel.addView(line, LinearLayout.LayoutParams(-1, dp(1)))
        }
        val scroll = ScrollView(this).apply { addView(panel) }
        AlertDialog.Builder(this)
            .setTitle("照片信息")
            .setView(scroll)
            .setPositiveButton("完成", null)
            .show()
    }

    private fun favoriteKey(uri: Uri) = uri.toString()
    private fun isFavorite(uri: Uri) = prefs.getStringSet("favorites", emptySet())?.contains(favoriteKey(uri)) == true
    private fun toggleFavorite(item: MediaItem, notify: Boolean = true) {
        val set = prefs.getStringSet("favorites", emptySet())?.toMutableSet() ?: mutableSetOf()
        if (!set.add(favoriteKey(item.uri))) set.remove(favoriteKey(item.uri))
        prefs.edit().putStringSet("favorites", set).apply()
        if (notify) Toast.makeText(this, if (set.contains(favoriteKey(item.uri))) "已加入收藏" else "已取消收藏", Toast.LENGTH_SHORT).show()
        if (page == Page.FAVORITES) renderPage()
    }

    private fun exitSelection() {
        selecting = false
        selectedItems.clear()
        renderPage()
    }

    private fun trashSelected() {
        val uris = selectedItems.toList()
        if (uris.isEmpty()) return
        requestTrashState(uris, true, 702)
    }

    private fun restoreSelected() {
        val uris = selectedItems.toList()
        if (uris.isEmpty()) return
        requestTrashState(uris, false, 703)
    }

    private fun requestTrashState(uris: List<Uri>, trashed: Boolean, requestCode: Int) {
        if (uris.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val request = MediaStore.createTrashRequest(contentResolver, uris, trashed)
                startIntentSenderForResult(request.intentSender, requestCode, null, 0, 0, 0)
            } catch (e: Exception) {
                Toast.makeText(this, "无法请求${if (trashed) "删除" else "恢复"}确认：${e.message}", Toast.LENGTH_LONG).show()
            }
        } else {
            Toast.makeText(this, "当前 Android 版本暂不支持系统最近删除", Toast.LENGTH_LONG).show()
        }
    }

    private fun permanentlyDeleteSelected() {
        val uris = selectedItems.toList()
        if (uris.isEmpty()) return
        requestPermanentDelete(uris, 704)
    }

    private fun requestPermanentDelete(uris: List<Uri>, requestCode: Int) {
        if (uris.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val request = MediaStore.createDeleteRequest(contentResolver, uris)
                startIntentSenderForResult(request.intentSender, requestCode, null, 0, 0, 0)
            } catch (e: Exception) {
                Toast.makeText(this, "无法请求永久删除确认：${e.message}", Toast.LENGTH_LONG).show()
            }
        } else {
            Toast.makeText(this, "当前 Android 版本暂不支持系统最近删除", Toast.LENGTH_LONG).show()
        }
    }

    private fun shareSelected(items: List<MediaItem>) {
        val uris = items.filter { selectedItems.contains(it.uri) }.map { it.uri }
        if (uris.isEmpty()) return
        // Use a narrowed chooser type only when every selected URI reports a valid,
        // compatible image/video MIME type. Unknown URIs must not be silently ignored.
        val mimeTypes = uris.map { contentResolver.getType(it) }
        val topLevelTypes = mimeTypes.mapNotNull { mime ->
            mime?.takeIf { '/' in it }?.substringBefore('/')?.takeIf(String::isNotBlank)
        }.distinct()
        val shareType = if (
            mimeTypes.size == uris.size &&
            mimeTypes.all { it != null && '/' in it } &&
            topLevelTypes.size == 1 &&
            topLevelTypes.first() in setOf("image", "video")
        ) "${topLevelTypes.first()}/*" else "*/*"
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setType(shareType)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = ClipData.newUri(contentResolver, "已选照片", uris.first()).also { clip ->
            uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
        }
        startActivity(Intent.createChooser(intent, "分享所选项目"))
    }

    private fun vaultDir() = File(filesDir, "vault").apply { mkdirs() }
    private fun authenticateVault(onSuccess: () -> Unit) {
        if (prefs.getString("pin_hash", null) == null) {
            pinDialog(true) { onSuccess() }
            return
        }
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) { runOnUiThread { onSuccess() } }
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                runOnUiThread {
                    if (errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON) {
                        pinDialog(false) { onSuccess() }
                    } else if (errorCode != BiometricPrompt.ERROR_USER_CANCELED) {
                        Toast.makeText(this@MainActivity, "生物识别不可用，请使用密码解锁", Toast.LENGTH_SHORT).show()
                        pinDialog(false) { onSuccess() }
                    }
                }
            }
        })
        val info = BiometricPrompt.PromptInfo.Builder().setTitle("解锁隐藏相簿").setSubtitle("使用指纹或设备生物识别验证").setNegativeButtonText("使用密码").build()
        try { prompt.authenticate(info) } catch (_: Exception) { pinDialog(false) { onSuccess() } }
    }

    private fun showAppSettings() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        panel.addView(text("隐私与安全", 13f, muted, true).apply {
            setPadding(0, dp(4), 0, dp(10))
        })
        panel.addView(text("指纹验证仅用于进入隐藏相簿。普通照片、视频和其他页面不会要求应用解锁。", 14f, ink).apply {
            setPadding(0, 0, 0, dp(14))
        })
        panel.addView(text("隐藏相簿使用设备生物识别或独立密码保护。", 12f, muted).apply {
            setPadding(0, 0, 0, dp(8))
        })
        AlertDialog.Builder(this)
            .setTitle("设置")
            .setView(panel)
            .setPositiveButton("完成", null)
            .setNeutralButton("修改隐藏相簿密码") { _, _ -> changeVaultPin() }
            .show()
    }

    private fun changeVaultPin() {
        authenticateVault {
            pinDialog(true, "设置新密码") {
                Toast.makeText(this, "隐藏相簿密码已更新", Toast.LENGTH_SHORT).show()
                renderPage()
            }
        }
    }

    private fun currentBootCount(): Int = try {
        Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1)
    } catch (_: Exception) { -1 }

    private fun vaultPinLockRemainingMillis(): Long {
        val savedBoot = prefs.getInt("vault_pin_lock_boot", -1)
        val boot = currentBootCount()
        if (boot >= 0 && savedBoot >= 0 && savedBoot != boot) {
            // A reboot resets elapsedRealtime. Restart the outstanding lock interval
            // instead of trusting a wall clock that may have been moved backwards.
            val duration = prefs.getLong("vault_pin_lock_duration", 0L).coerceAtLeast(0L)
            if (duration > 0L) {
                val elapsedUntil = SystemClock.elapsedRealtime() + duration
                val wallUntil = System.currentTimeMillis() + duration
                prefs.edit()
                    .putLong("vault_pin_lock_elapsed_until", elapsedUntil)
                    .putLong("vault_pin_lock_until", wallUntil)
                    .putInt("vault_pin_lock_boot", boot)
                    .commit()
                return duration
            }
        }
        return if (boot >= 0 && savedBoot == boot) {
            (prefs.getLong("vault_pin_lock_elapsed_until", 0L) - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        } else {
            (prefs.getLong("vault_pin_lock_until", 0L) - System.currentTimeMillis()).coerceAtLeast(0L)
        }
    }

    private fun pinDialog(first: Boolean, titleOverride: String? = null, success: () -> Unit) {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = if (first) "设置至少 6 位数字密码" else "输入隐藏相簿密码"
        }
        val confirmField = if (first) EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "再次输入新密码"
        } else null
        val inputPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(input, LinearLayout.LayoutParams(-1, dp(52)))
            confirmField?.let { addView(it, LinearLayout.LayoutParams(-1, dp(52))) }
        }
        val dialog = AlertDialog.Builder(this).setTitle(titleOverride ?: if (first) "设置隐藏相簿密码" else "输入密码")
            .setMessage(if (first) "密码只保存在本机。请牢记密码。" else "也可以使用设备指纹解锁。")
            .setView(inputPanel).setNegativeButton("取消", null).setPositiveButton("确定", null).create()
        var dialogWorkGeneration = 0L
        activePinDialog = dialog
        dialog.setOnDismissListener {
            // Cancel an in-flight PBKDF2 operation if the user closes this dialog.
            // This prevents a cancelled first-time setup from persisting a PIN later.
            if (dialogWorkGeneration != 0L && pinWorkGeneration == dialogWorkGeneration) {
                pinWorkGeneration++
            }
            if (activePinDialog === dialog) activePinDialog = null
        }
        dialog.setOnShowListener {
            dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            val confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            confirm.setOnClickListener {
                val pinChars = input.text.toString().toCharArray()
                val confirmChars = confirmField?.text?.toString()?.toCharArray()
                if (pinChars.size !in 6..64) {
                    pinChars.fill('\u0000')
                    confirmChars?.fill('\u0000')
                    input.error = "密码长度需要为 6 到 64 位"
                    return@setOnClickListener
                }
                if (first && (confirmChars == null || !pinChars.contentEquals(confirmChars))) {
                    pinChars.fill('\u0000')
                    confirmChars?.fill('\u0000')
                    confirmField?.error = "两次输入的密码不一致"
                    return@setOnClickListener
                }
                if (!first) {
                    val remaining = vaultPinLockRemainingMillis()
                    if (remaining > 0L) {
                        pinChars.fill('\u0000')
                        input.text.clear()
                        input.error = "尝试次数过多，请等待 ${(remaining + 999L) / 1000L} 秒"
                        return@setOnClickListener
                    }
                }
                confirm.isEnabled = false
                input.isEnabled = false
                confirm.text = "正在验证…"
                input.error = null
                val workGeneration = ++pinWorkGeneration
                dialogWorkGeneration = workGeneration
                pinExecutor.execute {
                    var valid = false
                    var failure: String? = null
                    try {
                        if (first) {
                            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
                            val hash = hashPin(pinChars, salt)
                            if (Thread.currentThread().isInterrupted || workGeneration != pinWorkGeneration || isFinishing || isDestroyed) {
                                throw java.io.InterruptedIOException("密码设置任务已取消")
                            }
                            check(prefs.edit().putString("pin_salt", salt.joinToString("") { b -> "%02x".format(b) })
                                .putString("pin_hash", hash).commit()) { "无法保存密码，请重试" }
                            valid = true
                        } else {
                            val salt = hexToBytes(prefs.getString("pin_salt", "") ?: "")
                            val expected = prefs.getString("pin_hash", null) ?: ""
                            val actual = if (salt.size == 16 && expected.length == 64) hashPin(pinChars, salt) else ""
                            if (Thread.currentThread().isInterrupted || workGeneration != pinWorkGeneration || isFinishing || isDestroyed) {
                                throw java.io.InterruptedIOException("密码验证任务已取消")
                            }
                            valid = MessageDigest.isEqual(
                                expected.toByteArray(Charsets.US_ASCII),
                                actual.toByteArray(Charsets.US_ASCII)
                            ) && actual.isNotEmpty()
                        }
                    } catch (e: Exception) {
                        failure = e.message ?: "验证失败"
                    } finally {
                        pinChars.fill('\u0000')
                        confirmChars?.fill('\u0000')
                    }
                    runOnUiThread {
                        if (workGeneration != pinWorkGeneration || isFinishing || isDestroyed || !dialog.isShowing) return@runOnUiThread
                        if (failure != null) {
                            confirm.isEnabled = true
                            input.isEnabled = true
                            confirm.text = "确定"
                            input.error = failure ?: "验证失败，请重试"
                        } else if (valid) {
                            prefs.edit()
                                .remove("vault_pin_failures")
                                .remove("vault_pin_lock_until")
                                .remove("vault_pin_lock_elapsed_until")
                                .remove("vault_pin_lock_boot")
                                .remove("vault_pin_lock_duration")
                                .putInt("vault_pin_lock_level", 0)
                                .apply()
                            dialog.dismiss()
                            success()
                        } else {
                            input.text.clear()
                            val failures = prefs.getInt("vault_pin_failures", 0) + 1
                            val editor = prefs.edit().putInt("vault_pin_failures", failures)
                            if (failures >= 5) {
                                val level = prefs.getInt("vault_pin_lock_level", 0).coerceIn(0, 5)
                                val lockMillis = 30_000L * (1L shl level)
                                editor.putLong("vault_pin_lock_until", System.currentTimeMillis() + lockMillis)
                                    .putLong("vault_pin_lock_elapsed_until", SystemClock.elapsedRealtime() + lockMillis)
                                    .putLong("vault_pin_lock_duration", lockMillis)
                                    .putInt("vault_pin_lock_boot", currentBootCount())
                                    .putInt("vault_pin_failures", 0)
                                    .putInt("vault_pin_lock_level", (level + 1).coerceAtMost(5))
                                input.error = "连续输错 5 次，已锁定 ${lockMillis / 1000L} 秒"
                            } else {
                                input.error = "密码错误，还可尝试 ${5 - failures} 次"
                            }
                            editor.apply()
                            confirm.isEnabled = true
                            input.isEnabled = true
                            confirm.text = "确定"
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun hashPin(password: CharArray, salt: ByteArray): String {
        val spec = PBEKeySpec(password, salt, 120000, 256)
        var derivedBytes: ByteArray? = null
        return try {
            derivedBytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded
            derivedBytes.joinToString("") { b -> "%02x".format(b) }
        } finally {
            spec.clearPassword()
            derivedBytes?.fill(0)
            password.fill('\u0000')
        }
    }

    private fun hexToBytes(value: String): ByteArray {
        require(value.length % 2 == 0 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            "密码校验数据格式无效"
        }
        return ByteArray(value.length / 2) { index ->
            value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }

    private fun getVaultKey(createIfMissing: Boolean = true): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("iphoto_vault_key", null) as? SecretKey)?.let { return it }
        check(createIfMissing) { "本机隐藏相簿加密密钥不可用。为避免误生成新密钥，已停止解密。" }
        // Never silently replace a missing key while encrypted vault items still exist.
        // A newly generated key cannot decrypt those files and would make future imports
        // appear to succeed while leaving the existing vault permanently inaccessible.
        val hasExistingVaultItems = VaultStoragePolicy.hasEncryptedVaultItems(vaultDir().listFiles())
        check(!hasExistingVaultItems) {
            "检测到已有隐藏相簿文件，但本机加密密钥不可用。为保护现有数据，已禁止生成新密钥；请先恢复原设备密钥或备份。"
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder("iphoto_vault_key", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build())
        return generator.generateKey()
    }

    private fun verifyVaultImport(file: File, expectedMime: String, expectedPlainSize: Long, importGeneration: Long) {
        java.io.DataInputStream(file.inputStream().buffered()).use { input ->
            val prefix = ByteArray(5)
            input.readFully(prefix)
            val modernV1 = prefix.contentEquals("IPVG1".toByteArray(Charsets.US_ASCII))
            val modernV2 = prefix.contentEquals("IPVG2".toByteArray(Charsets.US_ASCII))
            check(modernV1 || modernV2) { "加密文件头校验失败" }
            val mimeLength = input.readUnsignedByte()
            require(mimeLength in 1..255) { "加密文件类型信息无效" }
            val mimeBytes = ByteArray(mimeLength)
            input.readFully(mimeBytes)
            check(String(mimeBytes, Charsets.UTF_8) == expectedMime) { "加密文件类型校验失败" }
            val iv = ByteArray(12)
            input.readFully(iv)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getVaultKey(createIfMissing = false), GCMParameterSpec(128, iv))
            if (modernV2) cipher.updateAAD(VaultStoragePolicy.authenticatedVaultHeader(prefix, mimeBytes))
            var verifiedPlainSize = 0L
            val buffer = ByteArray(64 * 1024)
            try {
                while (true) {
                    if (Thread.currentThread().isInterrupted || importGeneration != vaultImportGeneration || isFinishing || isDestroyed) {
                        throw java.io.InterruptedIOException("隐藏相簿导入校验已取消")
                    }
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    val plain = cipher.update(buffer, 0, count)
                    if (plain != null) {
                        try {
                            verifiedPlainSize += plain.size
                        } finally {
                            plain.fill(0)
                        }
                    }
                }
                val finalPlain = cipher.doFinal()
                try {
                    verifiedPlainSize += finalPlain.size
                } finally {
                    finalPlain.fill(0)
                }
                check(verifiedPlainSize == expectedPlainSize) { "加密内容完整性校验失败" }
            } finally {
                buffer.fill(0)
            }
        }
    }

    private fun importToVault(uri: Uri, onComplete: ((File?) -> Unit)? = null) {
        val progress = AlertDialog.Builder(this)
            .setTitle("正在加密导入")
            .setMessage("正在安全写入隐藏相簿，请稍候…")
            .setCancelable(false)
            .create()
        progress.setOnShowListener {
            progress.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
        // Keep encryption work silent; the vault grid updates when the operation completes.
        val importGeneration = ++vaultImportGeneration
        mediaExecutor.execute {
            var target: File? = null
            var pending: File? = null
            var failure: String? = null
            try {
                val sourceMime = contentResolver.getType(uri)
                    ?: throw IllegalArgumentException("无法识别文件类型")
                val mime = VaultStoragePolicy.normalizeSupportedMediaMime(sourceMime)
                    ?: throw IllegalArgumentException("仅支持导入有效的照片和视频文件类型")
                val mimeBytes = mime.toByteArray(Charsets.UTF_8)
                require(mimeBytes.isNotEmpty() && mimeBytes.size <= 255) { "文件类型信息无效" }
                val id = java.util.UUID.randomUUID().toString()
                target = File(vaultDir(), "hidden_${id}.ivault")
                pending = File(vaultDir(), ".import_${id}.pending")
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, getVaultKey())
                val headerMagic = "IPVG2".toByteArray(Charsets.US_ASCII)
                cipher.updateAAD(VaultStoragePolicy.authenticatedVaultHeader(headerMagic, mimeBytes))
                var totalRead = 0L
                val source = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("无法读取所选文件")
                source.buffered().use { input ->
                    java.io.FileOutputStream(pending!!).use { rawOutput ->
                    val output = rawOutput.buffered()
                        output.write(headerMagic)
                        output.write(mimeBytes.size)
                        output.write(mimeBytes)
                        output.write(cipher.iv)
                        val buffer = ByteArray(64 * 1024)
                        try {
                            while (true) {
                                if (Thread.currentThread().isInterrupted || importGeneration != vaultImportGeneration || isFinishing || isDestroyed) {
                                    throw java.io.InterruptedIOException("隐藏相簿导入已取消")
                                }
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (count == 0) continue
                                totalRead += count
                                val encrypted = cipher.update(buffer, 0, count)
                                if (encrypted != null) {
                                    try {
                                        if (encrypted.isNotEmpty()) output.write(encrypted)
                                    } finally {
                                        encrypted.fill(0)
                                    }
                                }
                            }
                            require(totalRead > 0L) { "所选文件为空" }
                            val finalBytes = cipher.doFinal()
                            try {
                                if (finalBytes.isNotEmpty()) output.write(finalBytes)
                            } finally {
                                finalBytes.fill(0)
                            }
                            output.flush()
                            rawOutput.fd.sync()
                        } finally {
                            buffer.fill(0)
                        }
                    }
                }
                val expectedEncryptedSize = VaultStoragePolicy.expectedEncryptedSize(mimeBytes.size, totalRead)
                check(pending.length() == expectedEncryptedSize) { "加密文件校验失败，写入可能不完整" }
                // Authenticate the GCM tag and verify the complete payload before publishing it.
                verifyVaultImport(pending, mime, totalRead, importGeneration)
                if (Thread.currentThread().isInterrupted || importGeneration != vaultImportGeneration || isFinishing || isDestroyed) {
                    throw java.io.InterruptedIOException("隐藏相簿导入已取消")
                }
                check(pending.renameTo(target)) { "无法完成加密文件写入" }
                pending = null
            } catch (e: Exception) {
                pending?.delete()
                target?.delete()
                failure = e.message ?: "未知错误"
            }
            runOnUiThread {
                if (importGeneration != vaultImportGeneration) return@runOnUiThread
                if (activeVaultImportProgress === progress) activeVaultImportProgress = null
                val shouldNotify = !isFinishing && !isDestroyed
                progress.dismiss()
                if (shouldNotify) {
                    if (failure == null) {
                        if (page == Page.HIDDEN) showVault()
                        if (onComplete == null) {
                            if (Build.VERSION.SDK_INT >= 30) {
                                try {
                                    target?.let { pendingHideVaultFiles = listOf(it) }
                                    val request = MediaStore.createDeleteRequest(contentResolver, listOf(uri))
                                    startIntentSenderForResult(request.intentSender, 705, null, 0, 0, 0)
                                } catch (_: Exception) {
                                    Toast.makeText(this, "已加密保存；系统未允许自动移除图库原件", Toast.LENGTH_SHORT).show()
                                }
                            } else {
                                try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                            }
                        }
                    } else Toast.makeText(this, "导入失败：$failure", Toast.LENGTH_LONG).show()
                }
                onComplete?.invoke(if (failure == null) target else null)
            }
        }
    }

    private fun hideSelectedItems(items: List<MediaItem>) {
        val uris = items.filter { selectedItems.contains(it.uri) }.map { it.uri }
        if (uris.isEmpty()) return
        val encrypted = mutableListOf<Pair<Uri, File>>()
        var failed = 0
        fun next(index: Int) {
            if (index >= uris.size) {
                selectedItems.clear()
                selecting = false
                if (encrypted.isEmpty()) {
                    Toast.makeText(this, "隐藏失败，原照片未被删除", Toast.LENGTH_LONG).show()
                    renderPage()
                    return
                }
                val successfulUris = encrypted.map { it.first }
                val successfulFiles = encrypted.map { it.second }
                if (failed > 0) {
                    Toast.makeText(this, "其中 $failed 项加密失败，未触碰原图", Toast.LENGTH_LONG).show()
                }
                if (Build.VERSION.SDK_INT >= 30) {
                    try {
                        pendingHideVaultFiles = successfulFiles
                        val request = MediaStore.createDeleteRequest(contentResolver, successfulUris)
                        startIntentSenderForResult(request.intentSender, 705, null, 0, 0, 0)
                        Toast.makeText(this, "加密保存完成，请在系统确认框中允许移除原图", Toast.LENGTH_LONG).show()
                    } catch (e: Exception) {
                        successfulFiles.forEach { it.delete() }
                        pendingHideVaultFiles = emptyList()
                        Toast.makeText(this, "系统不允许移除原图，已撤销隐藏副本：" + (e.message ?: ""), Toast.LENGTH_LONG).show()
                    }
                } else {
                    var removed = 0
                    encrypted.forEach { (uri, file) ->
                        try {
                            if (contentResolver.delete(uri, null, null) > 0) removed++ else file.delete()
                        } catch (_: Exception) { file.delete() }
                    }
                    Toast.makeText(this, "已隐藏并移除原图：$removed 项；未获删除权限的项目保留原图", Toast.LENGTH_LONG).show()
                }
                renderPage()
                return
            }
            importToVault(uris[index]) { vaultFile ->
                if (vaultFile != null) encrypted.add(uris[index] to vaultFile) else failed++
                next(index + 1)
            }
        }
        next(0)
    }

    private fun restoreSelectedVaultFiles() {
        val files = selectedVaultFiles.toList()
        if (files.isEmpty()) return
        var restored = 0
        fun next(index: Int) {
            if (index >= files.size) {
                selectedVaultFiles.clear()
                selectingVault = false
                Toast.makeText(this, "恢复处理完成：" + restored + "/" + files.size + " 项", Toast.LENGTH_SHORT).show()
                refreshMedia()
                showVault()
                return
            }
            restoreVaultFile(files[index], silent = true) { restored++; next(index + 1) }
        }
        next(0)
    }

    private fun vaultMimeLabel(file: File): String {
        return try {
            java.io.DataInputStream(file.inputStream().buffered()).use { input ->
                val prefix = ByteArray(5)
                input.readFully(prefix)
                val modern = prefix.contentEquals("IPVG1".toByteArray(Charsets.US_ASCII)) ||
                    prefix.contentEquals("IPVG2".toByteArray(Charsets.US_ASCII))
                if (!modern) {
                    "照片或媒体"
                } else {
                    val length = input.readUnsignedByte()
                    require(length in 1..255)
                    val storedMime = String(ByteArray(length).also { input.readFully(it) }, Charsets.UTF_8)
                    val mime = VaultStoragePolicy.normalizeSupportedMediaMime(storedMime)
                        ?: throw IllegalArgumentException("加密文件类型信息无效")
                    when {
                        mime.startsWith("image/") -> "照片"
                        mime.startsWith("video/") -> "视频"
                        else -> "加密文件"
                    }
                }
            }
        } catch (_: Exception) { "加密文件" }
    }

    private fun showVault() {
        content.removeAllViews()
        val generation = ++vaultListGeneration
        val decryptGeneration = vaultOpenGeneration
        val files = vaultDir().listFiles()?.filter(VaultStoragePolicy::isEncryptedVaultFile)
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
        selectedVaultFiles.retainAll(files.toSet())

        var selectedCountLabel: TextView? = null
        if (selectingVault) {
            val selectionBar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(3), dp(14), dp(3))
            }
            selectedCountLabel = text("已选 ${selectedVaultFiles.size} 项", 14f, ink, true)
            selectionBar.addView(selectedCountLabel, LinearLayout.LayoutParams(0, dp(44), 1f))
            fun action(label: String, click: () -> Unit) {
                selectionBar.addView(text(label, 13f, blue, true).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(8), 0, dp(8), 0)
                    setOnClickListener { click() }
                }, LinearLayout.LayoutParams(-2, dp(44)))
            }
            action("全选") { selectedVaultFiles.clear(); selectedVaultFiles.addAll(files); showVault() }
            action("恢复") { restoreSelectedVaultFiles() }
            action("取消") { selectedVaultFiles.clear(); selectingVault = false; showVault() }
            content.addView(selectionBar)
        }

        val tools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(5), dp(14), dp(9))
        }
        val importButton = text("＋ 导入照片或视频", 14f, blue, true).apply {
            gravity = Gravity.CENTER
            background = glassSurface(dp(18).toFloat(), false)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setOnClickListener {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                    .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
                    .addCategory(Intent.CATEGORY_OPENABLE)
                startActivityForResult(intent, pickRequest)
            }
        }
        tools.addView(importButton, LinearLayout.LayoutParams(0, dp(44), 1f))
        tools.addView(text("密码设置", 13f, muted, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), 0, dp(4), 0)
            setOnClickListener { changeVaultPin() }
        })
        content.addView(tools)

        subtitle.text = "${files.size} 个已加密项目 · 仅保存在本机"
        if (files.isEmpty()) {
            content.addView(text("隐藏相簿目前为空", 15f, muted).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(48), 0, 0)
            }, LinearLayout.LayoutParams(-1, 0, 1f))
            return
        }

        val grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, columns.coerceIn(2, 7))
            setHasFixedSize(true)
            setItemViewCacheSize(24)
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(0, 0, 0, dp(86))
        }
        grid.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(outRect: android.graphics.Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                outRect.set(0, 0, 0, 0)
            }
        })
        class VaultHolder(
            val frame: FrameLayout,
            val photo: ImageView,
            val check: TextView,
            val label: TextView
        ) : RecyclerView.ViewHolder(frame)

        val cellAdapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = files.size

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val size = parent.width.takeIf { it > 0 }?.div(columns) ?: resources.displayMetrics.widthPixels / columns
                val frame = FrameLayout(this@MainActivity).apply {
                    layoutParams = ViewGroup.LayoutParams(size, size)
                    clipToOutline = true
                    background = rounded(Color.rgb(235, 236, 240), 0f)
                }
                val image = ImageView(this@MainActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = FrameLayout.LayoutParams(-1, -1)
                }
                frame.addView(image)
                val shade = View(this@MainActivity).apply {
                    background = android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.BOTTOM_TOP,
                        intArrayOf(Color.argb(105, 0, 0, 0), Color.TRANSPARENT)
                    )
                    layoutParams = FrameLayout.LayoutParams(-1, dp(38), Gravity.BOTTOM)
                }
                frame.addView(shade)
                val kind = text("", 10f, Color.WHITE, true).apply {
                    tag = "vault_kind"
                    setShadowLayer(3f, 0f, 1f, Color.BLACK)
                    layoutParams = FrameLayout.LayoutParams(-1, dp(25), Gravity.BOTTOM or Gravity.START).apply {
                        setMargins(dp(6), 0, dp(4), dp(4))
                    }
                }
                frame.addView(kind)
                val mark = text("", 14f, Color.WHITE, true).apply {
                    tag = "vault_check"
                    gravity = Gravity.CENTER
                    layoutParams = FrameLayout.LayoutParams(dp(27), dp(27), Gravity.TOP or Gravity.END).apply {
                        setMargins(0, dp(7), dp(7), 0)
                    }
                }
                frame.addView(mark)
                return VaultHolder(frame, image, mark, kind)
            }

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val file = files[position]
                val vaultHolder = holder as VaultHolder
                val frame = vaultHolder.frame
                val photo = vaultHolder.photo
                val check = vaultHolder.check
                val label = vaultHolder.label
                val size = grid.width.takeIf { it > 0 }?.div(columns) ?: resources.displayMetrics.widthPixels / columns
                frame.layoutParams = frame.layoutParams.apply { width = size; height = size }
                photo.setImageDrawable(null)
                photo.tag = file
                val selected = selectedVaultFiles.contains(file)
                check.visibility = if (selectingVault) View.VISIBLE else View.GONE
                check.text = if (selected) "✓" else ""
                check.background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(if (selected) blue else Color.argb(150, 20, 20, 24))
                    setStroke(dp(2), Color.WHITE)
                }
                label.text = when (vaultMimeLabel(file)) {
                    "照片" -> "照片"
                    "视频" -> "▶ 视频"
                    else -> "加密项目"
                }
                frame.setOnClickListener {
                    if (selectingVault) {
                        if (!selectedVaultFiles.add(file)) selectedVaultFiles.remove(file)
                        val checkedNow = selectedVaultFiles.contains(file)
                        check.text = if (checkedNow) "✓" else ""
                        check.background = android.graphics.drawable.GradientDrawable().apply {
                            shape = android.graphics.drawable.GradientDrawable.OVAL
                            setColor(if (checkedNow) blue else Color.argb(150, 20, 20, 24))
                            setStroke(dp(2), Color.WHITE)
                        }
                        selectedCountLabel?.text = "已选 ${selectedVaultFiles.size} 项"
                    } else viewVaultFile(file)
                }
                frame.setOnLongClickListener {
                    if (!selectingVault) {
                        selectingVault = true
                        selectedVaultFiles.clear()
                        selectedVaultFiles.add(file)
                        showVault()
                    }
                    true
                }
                mediaExecutor.execute {
                    var previewFile: File? = null
                    var bitmap: Bitmap? = null
                    try {
                        var mime = "application/octet-stream"
                        previewFile = decryptVaultToTemp(file, decryptGeneration) { mime = it }
                        bitmap = decodeVaultThumbnail(previewFile, mime)
                    } catch (_: Exception) {
                    } finally {
                        previewFile?.delete()
                    }
                    val ready = bitmap
                    runOnUiThread {
                        if (ready != null && generation == vaultListGeneration && page == Page.HIDDEN &&
                            !isFinishing && !isDestroyed && photo.tag == file) {
                            photo.setImageBitmap(ready)
                        } else ready?.recycle()
                    }
                }
            }
        }
        grid.adapter = cellAdapter
        content.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun decodeVaultThumbnail(source: File, mime: String): Bitmap? {
        if (mime.startsWith("video/")) {
            val retriever = android.media.MediaMetadataRetriever()
            return try {
                retriever.setDataSource(source.absolutePath)
                retriever.getFrameAtTime(0L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?.let { frame ->
                        val scale = minOf(640f / frame.width.coerceAtLeast(1), 640f / frame.height.coerceAtLeast(1), 1f)
                        if (scale < 1f) Bitmap.createScaledBitmap(frame, (frame.width * scale).toInt().coerceAtLeast(1),
                            (frame.height * scale).toInt().coerceAtLeast(1), true).also { if (it !== frame) frame.recycle() }
                        else frame
                    }
            } finally {
                try { retriever.release() } catch (_: Exception) { }
            }
        }
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                val sourceImage = android.graphics.ImageDecoder.createSource(source)
                return android.graphics.ImageDecoder.decodeBitmap(sourceImage) { decoder, info, _ ->
                    val width = info.size.width.coerceAtLeast(1)
                    val height = info.size.height.coerceAtLeast(1)
                    val scale = minOf(640f / width, 640f / height, 1f)
                    decoder.setTargetSize((width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1))
                }
            } catch (_: Exception) {
                // Fall back for formats supported by BitmapFactory but not ImageDecoder.
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = VaultStoragePolicy.calculateInSampleSize(bounds.outWidth, bounds.outHeight, 640, 640)
        }
        return BitmapFactory.decodeFile(source.absolutePath, options)
    }

    private fun mediaDigest(uri: Uri): ByteArray? {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(64 * 1024)
                try {
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count > 0) digest.update(buffer, 0, count)
                    }
                } finally {
                    buffer.fill(0)
                }
            } ?: return null
            digest.digest()
        } catch (_: Exception) { null }
    }

    private fun findExistingMediaCopy(source: File, mime: String): Pair<Uri, Boolean>? {
        val collection = if (mime.startsWith("video/")) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val sourceHasher = MessageDigest.getInstance("SHA-256")
        source.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            try {
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > 0) sourceHasher.update(buffer, 0, count)
                }
            } finally { buffer.fill(0) }
        }
        val sourceDigest = sourceHasher.digest()
        val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.SIZE)

        fun search(trashedOnly: Boolean): Pair<Uri, Boolean>? {
            if (trashedOnly && Build.VERSION.SDK_INT < 30) return null
            val args = if (trashedOnly) Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY)
            } else null
            try {
                contentResolver.query(collection, projection, args, null)?.use { cursor ->
                    val idIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                    while (cursor.moveToNext()) {
                        if (cursor.getLong(sizeIndex) != source.length()) continue
                        val candidate = Uri.withAppendedPath(collection, cursor.getLong(idIndex).toString())
                        val candidateDigest = mediaDigest(candidate) ?: continue
                        if (MessageDigest.isEqual(sourceDigest, candidateDigest)) return candidate to trashedOnly
                    }
                }
            } catch (_: Exception) { }
            return null
        }
        return search(false) ?: search(true)
    }

    private fun restoreVaultFile(file: File, silent: Boolean = false, onComplete: (() -> Unit)? = null) {
        if (!file.exists() || !VaultStoragePolicy.isEncryptedVaultFile(file)) {
            Toast.makeText(this, "隐藏项目不存在或格式无效", Toast.LENGTH_SHORT).show()
            showVault()
            return
        }
        val generation = ++vaultOpenGeneration
        if (!silent) Toast.makeText(this, "正在恢复…", Toast.LENGTH_SHORT).show()
        mediaExecutor.execute {
            var temp: File? = null
            var inserted: Uri? = null
            try {
                var mime = "application/octet-stream"
                temp = decryptVaultToTemp(file, generation) { detected -> mime = detected }
                // Older app builds kept the source in the library when hiding it.
                // If those bytes are still present, keep the existing MediaStore item
                // instead of publishing a second identical copy.
                val existingCopy = findExistingMediaCopy(temp, mime)
                if (existingCopy != null) {
                    val (existingUri, isTrashed) = existingCopy
                    if (isTrashed && Build.VERSION.SDK_INT >= 30) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                pendingRestoreVaultFile = file
                                pendingRestoreCompletion = onComplete
                                requestTrashState(listOf(existingUri), false, 706)
                                if (!silent) Toast.makeText(this, "正在请求恢复原件", Toast.LENGTH_SHORT).show()
                            }
                        }
                    } else {
                        val removedVaultCopy = file.delete()
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                if (!silent) {
                                    Toast.makeText(this, if (removedVaultCopy) "已恢复" else "图库已有相同原图", Toast.LENGTH_SHORT).show()
                                    refreshMedia()
                                    showVault()
                                }
                                onComplete?.invoke()
                            }
                        }
                    }
                    return@execute
                }
                val isVideo = mime.startsWith("video/")
                val collection = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                val extension = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: if (isVideo) "mp4" else "jpg"
                val values = android.content.ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, "iPhotoGlass_${System.currentTimeMillis()}.$extension")
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    if (Build.VERSION.SDK_INT >= 29) {
                        put(MediaStore.MediaColumns.RELATIVE_PATH, if (isVideo) "Movies/iPhotoGlass" else "Pictures/iPhotoGlass")
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                }
                inserted = contentResolver.insert(collection, values) ?: throw java.io.IOException("无法创建相册项目")
                var copiedBytes = 0L
                contentResolver.openOutputStream(inserted!!, "w")?.use { output ->
                    temp.inputStream().buffered().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        try {
                            while (true) {
                                if (Thread.currentThread().isInterrupted || generation != vaultOpenGeneration ||
                                    isFinishing || isDestroyed) {
                                    throw java.io.InterruptedIOException("恢复任务已取消")
                                }
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                                copiedBytes += count
                            }
                            output.flush()
                        } finally {
                            buffer.fill(0)
                        }
                    }
                } ?: throw java.io.IOException("无法写入恢复文件")
                if (copiedBytes <= 0L) throw java.io.IOException("恢复文件内容为空")
                if (Build.VERSION.SDK_INT >= 29) {
                    val publish = android.content.ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    val publishedRows = contentResolver.update(inserted!!, publish, null, null)
                    if (publishedRows <= 0) throw java.io.IOException("无法将恢复文件发布到系统相册")
                }
                // Remove the encrypted vault copy only after the restored MediaStore item is published.
                val removedFromVault = file.delete()
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        if (!silent) {
                            Toast.makeText(this, if (removedFromVault) "已恢复" else "已恢复，但隐藏副本未能删除", Toast.LENGTH_SHORT).show()
                            refreshMedia()
                            showVault()
                        }
                        onComplete?.invoke()
                    }
                }
            } catch (e: Exception) {
                inserted?.let { try { contentResolver.delete(it, null, null) } catch (_: Exception) { } }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        if (!silent) Toast.makeText(this, "恢复失败：" + (e.message ?: "文件无法读取"), Toast.LENGTH_LONG).show()
                        onComplete?.invoke()
                    }
                }
            } finally {
                temp?.delete()
            }
        }
    }

    private fun copyVaultPlaybackFile(source: File, destination: File, generation: Long) {
        try {
            source.inputStream().buffered().use { input ->
                destination.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (Thread.currentThread().isInterrupted ||
                            generation != vaultOpenGeneration || isFinishing || isDestroyed) {
                            throw java.io.InterruptedIOException("隐藏视频准备任务已取消")
                        }
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                    output.flush()
                }
            }
            if (generation != vaultOpenGeneration || isFinishing || isDestroyed) {
                throw java.io.InterruptedIOException("隐藏视频准备任务已取消")
            }
        } catch (e: Exception) {
            destination.delete()
            throw e
        }
    }

    private fun decryptVaultToTemp(file: File, generation: Long, mimeOut: (String) -> Unit): File {
        val temp = File(cacheDir, "vault_preview_${java.util.UUID.randomUUID()}.bin")
        try {
            java.io.DataInputStream(file.inputStream().buffered()).use { input ->
                val prefix = ByteArray(5)
                input.readFully(prefix)
                val modernV1 = prefix.contentEquals("IPVG1".toByteArray(Charsets.US_ASCII))
                val modernV2 = prefix.contentEquals("IPVG2".toByteArray(Charsets.US_ASCII))
                val modern = modernV1 || modernV2
                val mime: String
                val iv: ByteArray
                var authenticatedMimeBytes = ByteArray(0)
                if (modern) {
                    val mimeLength = input.readUnsignedByte()
                    require(mimeLength in 1..255) { "文件头无效" }
                    authenticatedMimeBytes = ByteArray(mimeLength)
                    input.readFully(authenticatedMimeBytes)
                    val storedMime = String(authenticatedMimeBytes, Charsets.UTF_8)
                    mime = VaultStoragePolicy.normalizeSupportedMediaMime(storedMime)
                        ?: throw IllegalArgumentException("加密文件类型信息无效")
                    iv = ByteArray(12)
                    input.readFully(iv)
                } else {
                    mime = "image/*"
                    iv = ByteArray(12)
                    prefix.copyInto(iv, 0, 0, 5)
                    input.readFully(iv, 5, 7)
                }
                mimeOut(mime)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, getVaultKey(createIfMissing = false), GCMParameterSpec(128, iv))
                if (modernV2) {
                    // Authenticate the exact bytes read from disk, not the normalized MIME string.
                    // Otherwise changing header casing could evade the metadata integrity check.
                    cipher.updateAAD(VaultStoragePolicy.authenticatedVaultHeader(prefix, authenticatedMimeBytes))
                }
                temp.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    try {
                        while (true) {
                            if (Thread.currentThread().isInterrupted ||
                                generation != vaultOpenGeneration || isFinishing || isDestroyed) {
                                throw java.io.InterruptedIOException("隐藏相簿解密任务已取消")
                            }
                            val count = input.read(buffer)
                            if (count < 0) break
                            val plainChunk = cipher.update(buffer, 0, count)
                            if (plainChunk != null) {
                                try {
                                    if (plainChunk.isNotEmpty()) output.write(plainChunk)
                                } finally {
                                    plainChunk.fill(0)
                                }
                            }
                        }
                        val finalChunk = cipher.doFinal()
                        try {
                            if (finalChunk.isNotEmpty()) output.write(finalChunk)
                        } finally {
                            finalChunk.fill(0)
                        }
                    } finally {
                        buffer.fill(0)
                    }
                }
            }
            return temp
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }

    private fun viewVaultFile(file: File) {
        if (activeVaultProgress?.isShowing == true || activeVaultDialog?.isShowing == true) return
        val generation = ++vaultOpenGeneration
        val progress = AlertDialog.Builder(this)
            .setTitle("正在打开")
            .setMessage("正在安全解密媒体文件…")
            .setCancelable(false)
            .create()
        progress.setOnShowListener {
            progress.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
        progress.show()
        progress.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        activeVaultProgress = progress

        mediaExecutor.execute {
            var temp: File? = null
            var bitmap: android.graphics.Bitmap? = null
            var playable: File? = null
            var mime = "image/*"
            var failure: Exception? = null
            try {
                val decrypted = decryptVaultToTemp(file, generation) { mime = it }
                temp = decrypted
                if (generation != vaultOpenGeneration || isFinishing || isDestroyed) {
                    throw java.io.InterruptedIOException("隐藏相簿打开任务已取消")
                }
                if (mime.startsWith("video/")) {
                    val ext = when (mime.substringAfter("/", "")) {
                        "quicktime" -> "mov"
                        "webm" -> "webm"
                        "3gpp" -> "3gp"
                        "3gpp2" -> "3g2"
                        else -> "mp4"
                    }
                    playable = File(cacheDir, "vault_play_${java.util.UUID.randomUUID()}.$ext")
                    if (!decrypted.renameTo(playable!!)) {
                        copyVaultPlaybackFile(decrypted, playable!!, generation)
                        decrypted.delete()
                    }
                    if (generation != vaultOpenGeneration || isFinishing || isDestroyed) {
                        throw java.io.InterruptedIOException("隐藏视频准备任务已取消")
                    }
                    temp = playable
                } else {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(decrypted.absolutePath, bounds)
                    val display = resources.displayMetrics
                    val decodeOptions = BitmapFactory.Options().apply {
                        inSampleSize = VaultStoragePolicy.calculateInSampleSize(
                            bounds.outWidth,
                            bounds.outHeight,
                            display.widthPixels.coerceAtLeast(1),
                            display.heightPixels.coerceAtLeast(1)
                        )
                    }
                    bitmap = BitmapFactory.decodeFile(decrypted.absolutePath, decodeOptions)
                    decrypted.delete()
                    temp = null
                    if (generation != vaultOpenGeneration || isFinishing || isDestroyed) {
                        bitmap?.recycle()
                        bitmap = null
                        throw java.io.InterruptedIOException("隐藏相簿预览已取消")
                    }
                }
            } catch (e: Exception) {
                failure = e
                temp?.delete()
                playable?.delete()
                bitmap?.recycle()
                bitmap = null
            }

            val readyBitmap = bitmap
            val readyVideo = playable
            runOnUiThread {
                val stillValid = generation == vaultOpenGeneration &&
                    !isFinishing && !isDestroyed && page == Page.HIDDEN &&
                    progress.isShowing
                if (activeVaultProgress === progress) activeVaultProgress = null
                progress.dismiss()
                if (!stillValid) {
                    readyVideo?.delete()
                    readyBitmap?.recycle()
                    temp?.delete()
                    return@runOnUiThread
                }
                if (failure != null) {
                    val failureMessage = failure?.message.orEmpty()
                    val message = when {
                        failureMessage.contains("加密密钥不可用") ||
                            failureMessage.contains("禁止生成新密钥") -> failureMessage
                        else -> "解密失败，文件可能已损坏或加密密钥不可用"
                    }
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                if (mime.startsWith("video/")) {
                    val playbackFile = readyVideo
                    if (playbackFile == null) {
                        Toast.makeText(this, "无法准备视频文件", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    var createdPlayer: ExoPlayer? = null
                    try {
                        val player = ExoPlayer.Builder(this).build()
                        createdPlayer = player
                        val playerView = PlayerView(this).apply {
                            useController = true
                            keepScreenOn = true
                            controllerAutoShow = true
                            controllerShowTimeoutMs = 3500
                            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                            setKeepContentOnPlayerReset(true)
                            setShutterBackgroundColor(Color.BLACK)
                            resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
                            this.player = player
                        }
                        val frame = FrameLayout(this).apply {
                            setBackgroundColor(Color.BLACK)
                            addView(playerView, FrameLayout.LayoutParams(-1, -1))
                        }
                        val close = text("×", 34f, Color.WHITE).apply {
                            gravity = Gravity.CENTER
                            background = rounded(Color.argb(145, 35, 35, 40), dp(25).toFloat())
                        }
                        frame.addView(close, FrameLayout.LayoutParams(dp(50), dp(50), Gravity.TOP or Gravity.START).apply {
                            setMargins(dp(16), dp(28), 0, 0)
                        })
                        var playbackSpeed = 1.0f
                        val speed = text("1.0×", 13f, Color.WHITE, true).apply {
                            gravity = Gravity.CENTER
                            background = rounded(Color.argb(145, 35, 35, 40), dp(18).toFloat())
                            contentDescription = "隐藏视频播放速度"
                            setOnClickListener {
                                val rates = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
                                val labels = rates.map { if (it == 1.0f) "正常速度" else "${it}×" }.toTypedArray()
                                val selected = rates.indexOfFirst { it == playbackSpeed }.takeIf { it >= 0 } ?: 2
                                AlertDialog.Builder(this@MainActivity)
                                    .setTitle("播放速度")
                                    .setSingleChoiceItems(labels, selected) { choiceDialog, which ->
                                        playbackSpeed = rates[which]
                                        player.setPlaybackSpeed(playbackSpeed)
                                        text = "${playbackSpeed}×"
                                        choiceDialog.dismiss()
                                    }
                                    .setNegativeButton("取消", null)
                                    .show()
                            }
                        }
                        frame.addView(speed, FrameLayout.LayoutParams(dp(62), dp(42), Gravity.TOP or Gravity.END).apply {
                            setMargins(0, dp(32), dp(16), 0)
                        })
                        var repeatEnabled = false
                        val repeat = text("循环关", 12f, Color.WHITE, true).apply {
                            gravity = Gravity.CENTER
                            background = rounded(Color.argb(145, 35, 35, 40), dp(18).toFloat())
                            contentDescription = "切换隐藏视频循环播放"
                            setOnClickListener {
                                repeatEnabled = !repeatEnabled
                                player.repeatMode = if (repeatEnabled) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
                                text = if (repeatEnabled) "单曲循环" else "循环关"
                            }
                        }
                        frame.addView(repeat, FrameLayout.LayoutParams(dp(76), dp(42), Gravity.TOP or Gravity.END).apply {
                            setMargins(0, dp(82), dp(16), 0)
                        })
                        val dialog = immersiveDialog(frame, secure = true)
                        activeVaultDialog = dialog
                        activeVaultPlaybackFile = playbackFile
                        close.setOnClickListener { dialog.dismiss() }
                        dialog.setOnDismissListener {
                            playerView.player = null
                            player.pause()
                            player.release()
                            playbackFile.delete()
                            if (activeVaultDialog === dialog) activeVaultDialog = null
                            if (activeVaultPlaybackFile == playbackFile) activeVaultPlaybackFile = null
                        }
                        player.setMediaItem(ExoMediaItem.fromUri(Uri.fromFile(playbackFile)))
                        player.addListener(object : Player.Listener {
                            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                                Toast.makeText(this@MainActivity, "隐藏视频播放失败：${error.errorCodeName}", Toast.LENGTH_LONG).show()
                            }
                        })
                        player.prepare()
                        player.playWhenReady = true
                    } catch (_: Exception) {
                        createdPlayer?.release()
                        playbackFile.delete()
                        Toast.makeText(this, "无法打开隐藏视频", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    val image = readyBitmap
                    if (image == null) {
                        Toast.makeText(this, "暂不支持预览该文件类型", Toast.LENGTH_SHORT).show()
                    } else {
                        val frame = FrameLayout(this).apply {
                            setBackgroundColor(Color.BLACK)
                            addView(ImageView(this@MainActivity).apply {
                                setImageBitmap(image)
                                scaleType = ImageView.ScaleType.FIT_CENTER
                                adjustViewBounds = true
                            }, FrameLayout.LayoutParams(-1, -1))
                        }
                        val dialog = immersiveDialog(frame, secure = true)
                        activeVaultDialog = dialog
                        dialog.setOnDismissListener {
                            if (!image.isRecycled) image.recycle()
                            if (activeVaultDialog === dialog) activeVaultDialog = null
                        }
                        frame.setOnClickListener { dialog.dismiss() }
                    }
                }
            }
        }
    }

    @Deprecated("Deprecated in Android API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == pickRequest && resultCode == RESULT_OK) data?.data?.let { importToVault(it) }
        if (requestCode == 705) {
            if (resultCode != RESULT_OK) {
                // If Android denies the permanent removal, roll back the encrypted copies
                // so the same originals are not displayed both in Library and Hidden.
                pendingHideVaultFiles.forEach { it.delete() }
                Toast.makeText(this, "未获系统删除授权，原照片保留在图库", Toast.LENGTH_LONG).show()
            }
            pendingHideVaultFiles = emptyList()
            refreshMedia()
            if (page == Page.HIDDEN) showVault()
        }
        if (requestCode == 706) {
            if (resultCode == RESULT_OK) {
                pendingRestoreVaultFile?.delete()
                Toast.makeText(this, "原照片已从最近删除恢复，隐藏副本已移除", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "未恢复系统原件，隐藏副本仍保留", Toast.LENGTH_LONG).show()
            }
            pendingRestoreVaultFile = null
            val completion = pendingRestoreCompletion
            pendingRestoreCompletion = null
            refreshMedia()
            if (page == Page.HIDDEN) showVault()
            completion?.invoke()
        }
        if (requestCode == 702 || requestCode == 703 || requestCode == 704) {
            if (resultCode == RESULT_OK) activeViewerDialog?.dismiss()
            exitSelection()
            refreshMedia()
        }
    }

    private class SimpleTextWatcher(val changed: (String) -> Unit) : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { changed(s?.toString() ?: "") }
        override fun afterTextChanged(s: android.text.Editable?) {}
    }
}


private class CropOverlay(
    context: android.content.Context,
    private val sourceWidth: Int,
    private val sourceHeight: Int
) : View(context) {
    private val frame = android.graphics.RectF()
    private val imageFrame = android.graphics.RectF()
    private val borderPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = 2.5f * resources.displayMetrics.density
    }
    private val shadePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(145, 0, 0, 0)
        style = android.graphics.Paint.Style.FILL
    }
    private val gridPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 255, 255, 255)
        strokeWidth = 1f * resources.displayMetrics.density
    }
    private var ratio: Float? = null
    private var dragging = false
    private var lastX = 0f
    private var lastY = 0f
    private var normalized = android.graphics.RectF(0f, 0f, 1f, 1f)

    fun setCropRatio(value: Float?) {
        ratio = value
        if (value == null) {
            normalized.set(0f, 0f, 1f, 1f)
            visibility = GONE
        } else {
            visibility = VISIBLE
            val sourceRatio = sourceWidth.toFloat() / sourceHeight.toFloat()
            val w: Float
            val h: Float
            if (sourceRatio > value) {
                h = 1f
                w = (value / sourceRatio).coerceIn(0.05f, 1f)
            } else {
                w = 1f
                h = (sourceRatio / value).coerceIn(0.05f, 1f)
            }
            normalized.set((1f - w) / 2f, (1f - h) / 2f, (1f + w) / 2f, (1f + h) / 2f)
        }
        invalidate()
    }

    fun normalizedCropRect(): android.graphics.RectF? =
        if (ratio == null) null else android.graphics.RectF(normalized)

    private fun updateFrames() {
        if (width <= 0 || height <= 0) return
        val scale = minOf(width.toFloat() / sourceWidth, height.toFloat() / sourceHeight)
        val imageW = sourceWidth * scale
        val imageH = sourceHeight * scale
        val left = (width - imageW) / 2f
        val top = (height - imageH) / 2f
        imageFrame.set(left, top, left + imageW, top + imageH)
        frame.set(
            left + normalized.left * imageW,
            top + normalized.top * imageH,
            left + normalized.right * imageW,
            top + normalized.bottom * imageH
        )
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        if (ratio == null) return
        updateFrames()
        canvas.drawRect(imageFrame.left, imageFrame.top, imageFrame.right, frame.top, shadePaint)
        canvas.drawRect(imageFrame.left, frame.bottom, imageFrame.right, imageFrame.bottom, shadePaint)
        canvas.drawRect(imageFrame.left, frame.top, frame.left, frame.bottom, shadePaint)
        canvas.drawRect(frame.right, frame.top, imageFrame.right, frame.bottom, shadePaint)
        canvas.drawRect(frame, borderPaint)
        val x1 = frame.left + frame.width() / 3f
        val x2 = frame.left + frame.width() * 2f / 3f
        val y1 = frame.top + frame.height() / 3f
        val y2 = frame.top + frame.height() * 2f / 3f
        canvas.drawLine(x1, frame.top, x1, frame.bottom, gridPaint)
        canvas.drawLine(x2, frame.top, x2, frame.bottom, gridPaint)
        canvas.drawLine(frame.left, y1, frame.right, y1, gridPaint)
        canvas.drawLine(frame.left, y2, frame.right, y2, gridPaint)
        val handle = 5f * resources.displayMetrics.density
        val corners = arrayOf(
            frame.left to frame.top, frame.right to frame.top,
            frame.left to frame.bottom, frame.right to frame.bottom
        )
        corners.forEach { (x, y) -> canvas.drawCircle(x, y, handle, borderPaint.apply { style = android.graphics.Paint.Style.FILL }) }
        borderPaint.style = android.graphics.Paint.Style.STROKE
    }

    private var activeCorner = -1

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (ratio == null) return false
        updateFrames()
        val density = resources.displayMetrics.density
        when (event.action) {
            android.view.MotionEvent.ACTION_DOWN -> {
                val hit = 30f * density
                val corners = arrayOf(
                    frame.left to frame.top, frame.right to frame.top,
                    frame.left to frame.bottom, frame.right to frame.bottom
                )
                activeCorner = corners.indexOfFirst { (x, y) ->
                    kotlin.math.hypot((event.x - x).toDouble(), (event.y - y).toDouble()) <= hit
                }
                if (activeCorner < 0 && !frame.contains(event.x, event.y)) return false
                dragging = true
                lastX = event.x
                lastY = event.y
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                if (activeCorner >= 0) {
                    val sourceRatio = sourceWidth.toFloat() / sourceHeight.toFloat()
                    val normalizedRatio = (ratio ?: return false) / sourceRatio
                    val anchorX = if (activeCorner == 0 || activeCorner == 2) normalized.right else normalized.left
                    val anchorY = if (activeCorner == 0 || activeCorner == 1) normalized.bottom else normalized.top
                    val signX = if (activeCorner == 0 || activeCorner == 2) -1f else 1f
                    val signY = if (activeCorner == 0 || activeCorner == 1) -1f else 1f
                    val pointerX = ((event.x - imageFrame.left) / imageFrame.width()).coerceIn(0f, 1f)
                    val pointerY = ((event.y - imageFrame.top) / imageFrame.height()).coerceIn(0f, 1f)
                    val requestedWidth = maxOf(
                        abs(pointerX - anchorX),
                        abs(pointerY - anchorY) * normalizedRatio
                    )
                    val availableWidthX = if (signX > 0f) 1f - anchorX else anchorX
                    val availableHeight = if (signY > 0f) 1f - anchorY else anchorY
                    val maxWidth = minOf(availableWidthX, availableHeight * normalizedRatio)
                    val minWidth = minOf(0.08f, maxWidth)
                    val cropWidth = requestedWidth.coerceIn(minWidth, maxWidth)
                    val cropHeight = cropWidth / normalizedRatio
                    val movingX = anchorX + signX * cropWidth
                    val movingY = anchorY + signY * cropHeight
                    normalized.set(
                        minOf(anchorX, movingX),
                        minOf(anchorY, movingY),
                        maxOf(anchorX, movingX),
                        maxOf(anchorY, movingY)
                    )
                } else {
                    val dx = (event.x - lastX) / imageFrame.width()
                    val dy = (event.y - lastY) / imageFrame.height()
                    val w = normalized.width()
                    val h = normalized.height()
                    val left = (normalized.left + dx).coerceIn(0f, 1f - w)
                    val top = (normalized.top + dy).coerceIn(0f, 1f - h)
                    normalized.set(left, top, left + w, top + h)
                }
                lastX = event.x
                lastY = event.y
                invalidate()
                return true
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                dragging = false
                activeCorner = -1
                parent?.requestDisallowInterceptTouchEvent(false)
                performClick()
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
