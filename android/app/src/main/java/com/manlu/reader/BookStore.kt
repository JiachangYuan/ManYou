package com.manlu.reader

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import org.json.JSONArray
import org.json.JSONObject

/** 书籍模型：uri 为 SAF 内容地址、file:// 缓存路径，或 http(s) 远端地址（流式阅读） */
data class Book(
    val id: String,
    val uri: String,
    val name: String,
    val size: Long,
    val type: String, // "zip" "rar" "7z" "pdf" "folder"
    val isPrivate: Boolean = false,
    /** 远端书籍（OPDS/WebDAV）需要的认证 */
    val user: String = "",
    val pass: String = "",
    /** OPDS 页流（Komga / OPDS-PSE）模板，含 {pageNumber} 占位符；为空表示不支持 */
    val pseUrl: String = "",
    val pseCount: Int = 0,
) {
    val isRemote: Boolean get() = uri.startsWith("http://", true) || uri.startsWith("https://", true)
}

/** 服务器配置（WebDAV / SMB / OPDS） */
data class ServerConfig(
    val type: String, // "webdav" "smb" "opds"
    val name: String,
    val url: String,
    val user: String,
    val pass: String,
)

/** 书架 / 进度 / 书签 / 密码本 / 服务器 / 偏好 的本地持久化 */
object BookStore {

    private const val PREF = "manreader"
    private const val KEY_BOOKS = "books"
    private const val KEY_PROGRESS = "progress_"
    private const val KEY_BM = "bm_"
    private const val KEY_PW = "passwords"
    private const val KEY_SERVERS = "servers"
    private const val KEY_PIN = "pin"
    private const val KEY_READ_DIR = "read_dir"
    private const val KEY_FILTER = "filter"
    private const val KEY_WAIFU_PRESET = "waifu_preset"
    private const val KEY_ANIME_PRESET = "anime_preset"
    private const val KEY_LAST_READ = "last_read"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    // ---------- 书架 ----------

    fun books(ctx: Context): List<Book> {
        val arr = JSONArray(prefs(ctx).getString(KEY_BOOKS, "[]") ?: "[]")
        val list = mutableListOf<Book>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            list.add(
                Book(
                    id = o.getString("id"),
                    uri = o.getString("uri"),
                    name = o.getString("name"),
                    size = o.optLong("size", 0),
                    type = o.getString("type"),
                    isPrivate = o.optBoolean("private", false),
                    user = o.optString("user", ""),
                    pass = o.optString("pass", ""),
                    pseUrl = o.optString("pse_url", ""),
                    pseCount = o.optInt("pse_count", 0),
                )
            )
        }
        return list
    }

    fun saveBooks(ctx: Context, list: List<Book>) {
        val arr = JSONArray()
        list.forEach { b ->
            arr.put(
                JSONObject()
                    .put("id", b.id)
                    .put("uri", b.uri)
                    .put("name", b.name)
                    .put("size", b.size)
                    .put("type", b.type)
                    .put("private", b.isPrivate)
                    .put("user", b.user)
                    .put("pass", b.pass)
                    .put("pse_url", b.pseUrl)
                    .put("pse_count", b.pseCount)
                )
        }
        prefs(ctx).edit().putString(KEY_BOOKS, arr.toString()).apply()
    }

    fun addBooks(ctx: Context, add: List<Book>) {
        val existing = books(ctx)
        val merged = LinkedHashMap<String, Book>()
        existing.forEach { merged[it.uri] = it }
        add.forEach { merged.putIfAbsent(it.uri, it) }
        saveBooks(ctx, merged.values.toList())
    }

    fun updateBook(ctx: Context, uri: String, update: (Book) -> Book) {
        saveBooks(ctx, books(ctx).map { if (it.uri == uri) update(it) else it })
    }

    fun removeBook(ctx: Context, uri: String) {
        saveBooks(ctx, books(ctx).filterNot { it.uri == uri })
    }

    // ---------- 进度 / 书签 ----------

    fun getProgress(ctx: Context, bookId: String): Int =
        prefs(ctx).getInt(KEY_PROGRESS + bookId, 0)

    fun setProgress(ctx: Context, bookId: String, page: Int) {
        prefs(ctx).edit().putInt(KEY_PROGRESS + bookId, page).apply()
    }

    fun getBookmarks(ctx: Context, bookId: String): MutableSet<Int> =
        prefs(ctx).getStringSet(KEY_BM + bookId, emptySet())?.map { it.toInt() }?.toMutableSet()
            ?: mutableSetOf()

    fun toggleBookmark(ctx: Context, bookId: String, page: Int): Boolean {
        val set = getBookmarks(ctx, bookId)
        val added = if (set.contains(page)) { set.remove(page); false } else { set.add(page); true }
        prefs(ctx).edit().putStringSet(KEY_BM + bookId, set.map { it.toString() }.toSet()).apply()
        return added
    }

    // ---------- 密码本 ----------

    fun passwords(ctx: Context): List<String> {
        val set = prefs(ctx).getStringSet(KEY_PW, emptySet()) ?: emptySet()
        return set.toList()
    }

    fun addPassword(ctx: Context, pw: String) {
        if (pw.isBlank()) return
        val set = prefs(ctx).getStringSet(KEY_PW, emptySet())?.toMutableSet() ?: mutableSetOf()
        set.add(pw)
        prefs(ctx).edit().putStringSet(KEY_PW, set).apply()
    }

    // ---------- 服务器 ----------

    fun servers(ctx: Context): List<ServerConfig> {
        val arr = JSONArray(prefs(ctx).getString(KEY_SERVERS, "[]") ?: "[]")
        val list = mutableListOf<ServerConfig>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            list.add(
                ServerConfig(
                    type = o.getString("type"),
                    name = o.getString("name"),
                    url = o.getString("url"),
                    user = o.optString("user", ""),
                    pass = o.optString("pass", ""),
                )
            )
        }
        return list
    }

    private fun saveServers(ctx: Context, list: List<ServerConfig>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject()
                    .put("type", it.type).put("name", it.name).put("url", it.url)
                    .put("user", it.user).put("pass", it.pass)
            )
        }
        prefs(ctx).edit().putString(KEY_SERVERS, arr.toString()).apply()
    }

    /** 同名同类型的服务器视为同一条：新增时直接覆盖，避免列表里出现重复 */
    fun addServer(ctx: Context, s: ServerConfig) {
        val list = servers(ctx).filterNot { it.name == s.name && it.type == s.type }.toMutableList()
        list.add(s)
        saveServers(ctx, list)
    }

    /** 编辑：按「旧名称 + 旧类型」定位，允许改名和换类型 */
    fun replaceServer(ctx: Context, old: ServerConfig, new: ServerConfig) {
        val list = servers(ctx).map { if (it == old) new else it }.toMutableList()
        // 如果改名后撞上了已有项，去掉被撞的那条，保证唯一
        val dedup = LinkedHashMap<String, ServerConfig>()
        list.forEach { dedup["${it.type}|${it.name}"] = it }
        saveServers(ctx, dedup.values.toList())
    }

    fun removeServer(ctx: Context, name: String, type: String) {
        saveServers(ctx, servers(ctx).filterNot { it.name == name && it.type == type })
    }

    fun removeServer(ctx: Context, s: ServerConfig) = removeServer(ctx, s.name, s.type)

    // ---------- 隐私 ----------

    fun pin(ctx: Context): String? = prefs(ctx).getString(KEY_PIN, null)

    fun setPin(ctx: Context, pin: String?) {
        val e = prefs(ctx).edit()
        if (pin.isNullOrBlank()) e.remove(KEY_PIN) else e.putString(KEY_PIN, pin)
        e.apply()
    }

    // ---------- 偏好 ----------

    fun readDirection(ctx: Context): String = ReadModes.direction(readMode(ctx))

    fun setReadDirection(ctx: Context, dir: String) {
        prefs(ctx).edit().putString(KEY_READ_DIR, dir).apply()
    }

    /** 阅读模式：单页/双页/滚动 × 左开/右开；未设置过则从旧的方向偏好迁移 */
    fun readMode(ctx: Context): String {
        val saved = prefs(ctx).getString("read_mode", null)
        return saved ?: ReadModes.fromLegacy(
            prefs(ctx).getString(KEY_READ_DIR, "ltr") ?: "ltr"
        )
    }

    fun setReadMode(ctx: Context, mode: String) {
        prefs(ctx).edit()
            .putString("read_mode", mode)
            .putString(KEY_READ_DIR, ReadModes.direction(mode))
            .apply()
    }

    // ---------- 画质增强 ----------

    fun enhanceMode(ctx: Context): String {
        val mode = EnhanceModes.normalize(
            prefs(ctx).getString("enhance_mode", EnhanceModes.default) ?: EnhanceModes.default
        )
        // 0.29.0 曾把轻量模型放在 Waifu2x 档下；升级后自动迁到独立的「轻量 AI」档
        if (mode == EnhanceModes.WAIFU2X && CompactModels.contains(waifuPreset(ctx))) {
            return EnhanceModes.LIGHT
        }
        return mode
    }

    fun setEnhanceMode(ctx: Context, mode: String) {
        prefs(ctx).edit().putString("enhance_mode", mode).apply()
    }

    /** 设置行右侧一行：档位 + 当前官方预设 */
    fun enhanceSummary(ctx: Context): String = EnhanceModes.summary(
        enhanceMode(ctx), waifuPreset(ctx), animePreset(ctx)
    )

    fun autoCrop(ctx: Context): Boolean = prefs(ctx).getBoolean("auto_crop", false)

    fun setAutoCrop(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("auto_crop", on).apply()
    }

    fun imageAdjust(ctx: Context): String =
        prefs(ctx).getString("image_adjust", ImageAdjust.default) ?: ImageAdjust.default

    fun setImageAdjust(ctx: Context, key: String) {
        prefs(ctx).edit().putString("image_adjust", key).apply()
    }

    fun enhanceOptions(ctx: Context): EnhanceOptions = EnhanceOptions(
        mode = enhanceMode(ctx),
        autoCrop = autoCrop(ctx),
        adjust = imageAdjust(ctx),
        waifuPreset = waifuPreset(ctx),
        animePreset = animePreset(ctx),
    )

    // ---------- 模型预设（官方 waifu2x / Anime4K 强度档） ----------

    fun waifuPreset(ctx: Context): String = SrModels.normalize(
        prefs(ctx).getString(KEY_WAIFU_PRESET, SrModels.default) ?: SrModels.default
    )

    fun setWaifuPreset(ctx: Context, key: String) {
        prefs(ctx).edit().putString(KEY_WAIFU_PRESET, SrModels.normalize(key)).apply()
    }

    fun animePreset(ctx: Context): String = Anime4kPresets.normalize(
        prefs(ctx).getString(KEY_ANIME_PRESET, Anime4kPresets.default) ?: Anime4kPresets.default
    )

    fun setAnimePreset(ctx: Context, key: String) {
        prefs(ctx).edit().putString(KEY_ANIME_PRESET, Anime4kPresets.normalize(key)).apply()
    }

    // ---------- 最近阅读页：画质增强对比预览的样张 ----------

    fun lastRead(ctx: Context): SampleBook? {
        val s = prefs(ctx).getString(KEY_LAST_READ, null) ?: return null
        return runCatching {
            val o = JSONObject(s)
            SampleBook(
                uri = o.getString("uri"),
                name = o.optString("name", ""),
                size = o.optLong("size", 0),
                type = o.optString("type", "zip"),
                user = o.optString("user", ""),
                pass = o.optString("pass", ""),
                page = o.optInt("page", 0).coerceAtLeast(0),
                pseUrl = o.optString("pse_url", ""),
                pseCount = o.optInt("pse_count", 0),
            )
        }.getOrNull()?.takeIf { it.uri.isNotBlank() }
    }

    fun setLastRead(ctx: Context, b: SampleBook) {
        val o = JSONObject()
            .put("uri", b.uri).put("name", b.name).put("size", b.size)
            .put("type", b.type).put("user", b.user).put("pass", b.pass)
            .put("page", b.page)
            .put("pse_url", b.pseUrl).put("pse_count", b.pseCount)
        prefs(ctx).edit().putString(KEY_LAST_READ, o.toString()).apply()
    }

    fun filter(ctx: Context): String =
        prefs(ctx).getString(KEY_FILTER, "none") ?: "none"

    fun setFilter(ctx: Context, f: String) {
        prefs(ctx).edit().putString(KEY_FILTER, f).apply()
    }

    fun pageAnim(ctx: Context): String =
        prefs(ctx).getString("page_anim", "slide") ?: "slide"

    fun setPageAnim(ctx: Context, anim: String) {
        prefs(ctx).edit().putString("page_anim", anim).apply()
    }

    /** 浏览页网格缩放：每行列数；0 = 按屏幕尺寸自动 */
    fun gridCols(ctx: Context): Int = prefs(ctx).getInt("grid_cols", 0).coerceIn(0, 8)

    fun setGridCols(ctx: Context, n: Int) {
        prefs(ctx).edit().putInt("grid_cols", n.coerceIn(0, 8)).apply()
    }

    /**
     * 网格卡片封面宽高比（宽/高）。调研：日漫单行本开本 182×128mm ≈ 0.70，
     * 美漫标准刊约 0.65，通用取漫画开本 0.70；卡片高度 = 列宽 / 该比例 + 信息区，
     * 不再依赖屏幕高度。
     */
    const val MANGA_COVER_RATIO = 0.70f

    /** 缩放模式：适应屏幕 / 适应宽度 / 适合宽度(只收缩) / 适应高度 / 原始大小 */
    fun scaleMode(ctx: Context): String =
        prefs(ctx).getString("scale_mode", ScaleModes.default) ?: ScaleModes.default

    fun setScaleMode(ctx: Context, mode: String) {
        prefs(ctx).edit().putString("scale_mode", mode).apply()
    }

    /** 阅读器页面背景色 */
    fun readerBg(ctx: Context): String =
        prefs(ctx).getString("reader_bg", ReaderBgs.default) ?: ReaderBgs.default

    fun setReaderBg(ctx: Context, key: String) {
        prefs(ctx).edit().putString("reader_bg", key).apply()
    }

    /** OPDS 点开一本书时的默认动作：ask | read | add */
    fun opdsOpenAction(ctx: Context): String =
        prefs(ctx).getString("opds_open_action", "ask") ?: "ask"

    fun setOpdsOpenAction(ctx: Context, action: String) {
        prefs(ctx).edit().putString("opds_open_action", action).apply()
    }

    /** 是否把 OPDS 流式阅读的书自动记入「阅读中」 */
    fun opdsHistory(ctx: Context): Boolean = prefs(ctx).getBoolean("opds_history", false)

    fun setOpdsHistory(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("opds_history", on).apply()
    }

    /** 主题色：blue / orange / red / green / purple / teal / pink */
    fun accentKey(ctx: Context): String =
        prefs(ctx).getString("accent_key", ThemeColors.DEFAULT) ?: ThemeColors.DEFAULT

    fun setAccentKey(ctx: Context, key: String) {
        prefs(ctx).edit().putString("accent_key", key).apply()
    }

    fun uiMode(ctx: Context): Int =
        prefs(ctx).getInt("ui_mode", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)

    /** 三态主题：跟随系统 / 始终浅色 / 始终深色，默认跟随系统 */
    fun setUiMode(ctx: Context, mode: Int) {
        val m = when (mode) {
            AppCompatDelegate.MODE_NIGHT_YES, AppCompatDelegate.MODE_NIGHT_NO -> mode
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        prefs(ctx).edit().putInt("ui_mode", m).apply()
        AppCompatDelegate.setDefaultNightMode(m)
    }

    fun darkMode(ctx: Context): Boolean = uiMode(ctx) == AppCompatDelegate.MODE_NIGHT_YES

    /** 兼容旧的布尔开关调用 */
    fun setDarkMode(ctx: Context, dark: Boolean) =
        setUiMode(ctx, if (dark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO)

    fun applySavedUiMode(ctx: Context) {
        AppCompatDelegate.setDefaultNightMode(uiMode(ctx))
    }
}

/** 外观主题选项：跟系统 / 浅色 / 深色 */
object UiModes {
    const val SYSTEM = "system"
    const val LIGHT = "light"
    const val DARK = "dark"

    val keys = listOf(SYSTEM, LIGHT, DARK)
    val labels = listOf("跟随系统", "始终浅色", "始终深色")

    fun key(mode: Int): String = when (mode) {
        AppCompatDelegate.MODE_NIGHT_YES -> DARK
        AppCompatDelegate.MODE_NIGHT_NO -> LIGHT
        else -> SYSTEM
    }

    fun mode(key: String): Int = when (key) {
        DARK -> AppCompatDelegate.MODE_NIGHT_YES
        LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
        else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    }

    fun label(key: String): String = labels.getOrElse(keys.indexOf(key)) { labels[0] }
}

/** 翻页动画选项 */
object PageAnims {
    val keys = listOf("none", "fade", "slide", "cover", "flip")

    fun label(key: String): String = when (key) {
        "none" -> "无动画"
        "fade" -> "淡入淡出"
        "slide" -> "滑动"
        "cover" -> "覆盖"
        "flip" -> "仿真翻页"
        else -> "滑动"
    }
}
