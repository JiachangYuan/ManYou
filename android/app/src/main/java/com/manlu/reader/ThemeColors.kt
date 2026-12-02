package com.manlu.reader

import android.content.Context
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * 主题色：设置页里选中的颜色会写进 SharedPreferences，
 * 由 ThemedActivity 在 setContentView 之前 setTheme() 到对应的主题变体。
 *
 * 所有「蓝色」的位置（Tab、按钮文字、对勾、进度条、选中态、开关、输入框光标）
 * 在 XML 里都引用 ?attr/colorPrimary，Kotlin 里则用 ThemeColors.color()，
 * 因此换色是全局一次生效，不需要逐处硬编码。
 */
object ThemeColors {

    data class Choice(
        val key: String,
        val label: String,
        val colorRes: Int,
        val themeRes: Int,
    )

    const val DEFAULT = "blue"

    val choices = listOf(
        Choice("blue", "经典蓝", R.color.tint_blue, R.style.Theme_Roam_Blue),
        Choice("orange", "活力橙", R.color.tint_orange, R.style.Theme_Roam_Orange),
        Choice("red", "珊瑚红", R.color.tint_red, R.style.Theme_Roam_Red),
        Choice("green", "青草绿", R.color.tint_green, R.style.Theme_Roam_Green),
        Choice("purple", "紫罗兰", R.color.tint_purple, R.style.Theme_Roam_Purple),
        Choice("teal", "湖水青", R.color.tint_teal, R.style.Theme_Roam_Teal),
        Choice("pink", "玫瑰粉", R.color.tint_pink, R.style.Theme_Roam_Pink),
    )

    val keys: List<String> = choices.map { it.key }
    val labels: List<String> = choices.map { it.label }

    fun currentKey(ctx: Context): String {
        val k = BookStore.accentKey(ctx)
        return if (choices.any { it.key == k }) k else DEFAULT
    }

    fun setKey(ctx: Context, key: String) = BookStore.setAccentKey(ctx, key)

    fun choice(ctx: Context): Choice =
        choices.firstOrNull { it.key == currentKey(ctx) } ?: choices[0]

    fun label(ctx: Context): String = choice(ctx).label

    fun themeRes(key: String): Int =
        choices.firstOrNull { it.key == key }?.themeRes ?: R.style.Theme_Roam_Blue

    /** 运行时取当前主题色（会自动按浅色 / 深色选对应的明度） */
    fun color(ctx: Context): Int = ContextCompat.getColor(ctx, choice(ctx).colorRes)

    /** 选项列表里的小圆点，用各自的颜色而不是当前主题色 */
    fun swatch(ctx: Context, key: String): Int {
        val res = choices.firstOrNull { it.key == key }?.colorRes ?: R.color.tint_blue
        return ContextCompat.getColor(ctx, res)
    }
}

/** 所有页面统一继承：进入时套用主题色，主题色在别处被改动后自动重建当前页 */
open class ThemedActivity : AppCompatActivity() {

    private var appliedAccent = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedAccent = ThemeColors.currentKey(this)
        setTheme(ThemeColors.themeRes(appliedAccent))
        super.onCreate(savedInstanceState)
    }

    override fun onResume() {
        super.onResume()
        // 从设置页换色后返回：本页还是旧主题，重建一次即可，且只重建一次
        if (appliedAccent != ThemeColors.currentKey(this)) recreate()
    }
}
