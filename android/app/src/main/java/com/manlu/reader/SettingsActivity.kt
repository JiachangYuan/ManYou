package com.manlu.reader

import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.manlu.reader.databinding.ActivitySettingsBinding
import java.util.concurrent.Executors

class SettingsActivity : ThemedActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private val bg = Executors.newSingleThreadExecutor()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    /** 从画质增强页返回时，档位 / 预设可能已变，刷新右侧当前值 */
    override fun onResume() {
        super.onResume()
        if (::binding.isInitialized) {
            updateReadingLabels()
            refreshServers()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        Tabs.setup(this, Tabs.SETTINGS)

        binding.btnTheme.setOnClickListener { chooseTheme() }
        binding.btnAccent.setOnClickListener { chooseAccent() }

        binding.tvVersion.text = "漫游 " + versionName()

        binding.btnPageAnim.setOnClickListener { choosePageAnim() }
        binding.btnDirection.setOnClickListener { chooseDirection() }
        binding.btnFilter.setOnClickListener { chooseFilter() }
        binding.btnEnhance.setOnClickListener { EnhanceActivity.open(this, null) }
        binding.btnAdjust.setOnClickListener { chooseAdjust() }
        binding.swCrop.isChecked = BookStore.autoCrop(this)
        binding.swCrop.setOnCheckedChangeListener { _, checked ->
            BookStore.setAutoCrop(this, checked)
        }
        binding.btnScaleMode.setOnClickListener {
            ScaleModes.showDialog(this, BookStore.scaleMode(this)) { key ->
                BookStore.setScaleMode(this, key)
                updateReadingLabels()
            }
        }
        binding.btnReaderBg.setOnClickListener {
            ReaderBgs.showDialog(this, BookStore.readerBg(this)) { key ->
                BookStore.setReaderBg(this, key)
                updateReadingLabels()
            }
        }

        binding.swOpdsHistory.isChecked = BookStore.opdsHistory(this)
        binding.swOpdsHistory.setOnCheckedChangeListener { _, checked ->
            BookStore.setOpdsHistory(this, checked)
        }

        bg.execute {
            val size = Archive.cacheSize(this)
            main.post { binding.btnClearCache.text = "清除图片缓存（${"%.1f".format(size / 1048576.0)} MB）" }
        }
        binding.btnClearCache.setOnClickListener {
            bg.execute {
                Archive.clearCaches(this)
                main.post {
                    binding.btnClearCache.text = "清除图片缓存（0.0 MB）"
                    Toast.makeText(this, "缓存已清除（书架封面将自动重建）", Toast.LENGTH_SHORT).show()
                }
            }
        }

        updatePinLabel()
        binding.btnPin.setOnClickListener { askPin() }

        binding.btnAddServer.setOnClickListener {
            ServerDialogs.add(this) { refreshServers() }
        }
        refreshServers()
        updateReadingLabels()
    }

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (_: Exception) {
        ""
    }

    private fun updateReadingLabels() {
        binding.tvPageAnim.text = PageAnims.label(BookStore.pageAnim(this))
        binding.tvDirection.text = ReadModes.label(BookStore.readMode(this))
        binding.tvScaleMode.text = ScaleModes.label(BookStore.scaleMode(this))
        binding.tvReaderBg.text = ReaderBgs.label(BookStore.readerBg(this))
        binding.tvFilter.text = PageFilters.label(BookStore.filter(this))
        binding.tvEnhance.text = BookStore.enhanceSummary(this)
        binding.tvAdjust.text = ImageAdjust.label(BookStore.imageAdjust(this))
        binding.tvTheme.text = UiModes.label(UiModes.key(BookStore.uiMode(this)))
        binding.tvAccent.text = ThemeColors.label(this)
        binding.vAccentDot.background?.mutate()?.setTint(ThemeColors.color(this))
    }

    /** 选主题色：写入偏好后立刻重建本页，其它页面在回到前台时由 ThemedActivity 自动重建 */
    private fun chooseAccent() {
        OptionDialogs.showColors(this, ThemeColors.currentKey(this)) { key ->
            if (key == ThemeColors.currentKey(this)) return@showColors
            ThemeColors.setKey(this, key)
            recreate()
        }
    }

    /** 三态主题：跟随系统 / 始终浅色 / 始终深色 */
    private fun chooseTheme() {
        OptionDialogs.show(
            this, "外观主题", UiModes.keys, UiModes.labels,
            UiModes.key(BookStore.uiMode(this))
        ) { key ->
            BookStore.setUiMode(this, UiModes.mode(key))
            updateReadingLabels()
        }
    }

    private fun choosePageAnim() {
        OptionDialogs.show(
            this, "翻页动画", PageAnims.keys,
            PageAnims.keys.map { PageAnims.label(it) }, BookStore.pageAnim(this)
        ) { key ->
            BookStore.setPageAnim(this, key)
            updateReadingLabels()
        }
    }

    private fun chooseDirection() {
        OptionDialogs.show(
            this, "阅读方向 / 模式", ReadModes.keys, ReadModes.labels, BookStore.readMode(this)
        ) { key ->
            BookStore.setReadMode(this, key)
            updateReadingLabels()
        }
    }

    private fun chooseFilter() {
        OptionDialogs.show(
            this, "图片滤镜", PageFilters.keys, PageFilters.labels, BookStore.filter(this)
        ) { key ->
            BookStore.setFilter(this, key)
            updateReadingLabels()
        }
    }

    private fun chooseAdjust() {
        OptionDialogs.show(
            this, "伽马 / 文档漂白", ImageAdjust.keys, ImageAdjust.labels,
            BookStore.imageAdjust(this)
        ) { key ->
            BookStore.setImageAdjust(this, key)
            updateReadingLabels()
        }
    }

    private fun updatePinLabel() {
        val pin = BookStore.pin(this)
        binding.btnPin.text = if (pin.isNullOrBlank()) "设置隐私模式密码（未设置）"
        else "修改隐私模式密码（已设置）"
    }

    private fun askPin() {
        val input = DialogInputs.inflate(this, "输入新密码，留空并确定则清除", isPassword = true)
        AlertDialog.Builder(this)
            .setTitle("隐私模式密码")
            .setView(DialogInputs.wrapped(this, input))
            .setPositiveButton("确定") { _, _ ->
                BookStore.setPin(this, input.text.toString().trim().ifBlank { null })
                updatePinLabel()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 服务器列表：点击编辑、长按删除，和浏览页共用同一套 CRUD */
    private fun refreshServers() {
        val list = BookStore.servers(this)
        val host = binding.llServers
        host.removeAllViews()
        val pad = (14 * resources.displayMetrics.density).toInt()
        if (list.isEmpty()) {
            host.addView(TextView(this).apply {
                text = "还没有添加服务器"
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                textSize = 12f
                setPadding(pad, pad, pad, pad)
            })
            return
        }
        list.forEachIndexed { i, cfg ->
            val label = when (cfg.type) {
                "smb" -> "SMB"
                "opds" -> "OPDS"
                else -> "WebDAV"
            }
            host.addView(TextView(this).apply {
                text = "$label · ${cfg.name}"
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                textSize = 13f
                setPadding(pad, pad, pad, pad)
                val ripple = TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
                if (ripple.resourceId != 0) setBackgroundResource(ripple.resourceId)
                setOnClickListener {
                    ServerDialogs.edit(this@SettingsActivity, cfg) { refreshServers() }
                }
                setOnLongClickListener {
                    confirmDeleteServer(cfg)
                    true
                }
            })
            if (i < list.size - 1) {
                host.addView(View(this).apply {
                    setBackgroundColor(ContextCompat.getColor(context, R.color.separator))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (0.5f * resources.displayMetrics.density).toInt().coerceAtLeast(1)
                    )
                })
            }
        }
    }

    private fun confirmDeleteServer(cfg: ServerConfig) {
        AlertDialog.Builder(this)
            .setTitle("删除服务器")
            .setMessage("确定删除「${cfg.name}」？只移除本机连接配置，不会删除服务器上的文件。")
            .setPositiveButton("删除") { _, _ ->
                BookStore.removeServer(this, cfg)
                refreshServers()
                Toast.makeText(this, "已删除", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 返回键始终回书架：Tab 实例现在会留在栈里，不能直接 finish 露出上一个 Tab */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        Tabs.home(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        bg.shutdown()
    }
}
