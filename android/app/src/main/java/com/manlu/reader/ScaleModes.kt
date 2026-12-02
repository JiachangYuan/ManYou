package com.manlu.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.view.View
import java.util.Random

/**
 * 分页阅读器的缩放模式，参考 iOS 版「显示 → 分页阅读器选项 → 缩放模式」。
 * 五个档位与系统设置保持一致，选中项用蓝底蓝字高亮。
 */
object ScaleModes {
    const val FIT_SCREEN = "fit_screen"
    const val FIT_WIDTH = "fit_width"
    const val FIT_WIDTH_SHRINK = "fit_width_shrink"
    const val FIT_HEIGHT = "fit_height"
    const val ORIGINAL = "original"

    val keys = listOf(FIT_SCREEN, FIT_WIDTH, FIT_WIDTH_SHRINK, FIT_HEIGHT, ORIGINAL)
    val labels = listOf("适应屏幕", "适应宽度", "适合宽度（只收缩）", "适应高度", "原始大小")

    val default = FIT_SCREEN

    fun label(key: String): String {
        val i = keys.indexOf(key)
        return if (i >= 0) labels[i] else labels[0]
    }

    /** 传 anchor 时贴着触发行弹出（阅读器三级菜单），不传则保持屏幕居中 */
    fun showDialog(ctx: Context, current: String, anchor: View? = null, onPick: (String) -> Unit) =
        if (anchor != null) OptionDialogs.showAt(ctx, anchor, "缩放模式", keys, labels, current, onPick)
        else OptionDialogs.show(ctx, "缩放模式", keys, labels, current, onPick)
}

/** 阅读器页面背景色（含纸张纹理） */
object ReaderBgs {
    const val PAPER = "paper"

    val keys = listOf("black", "gray", "white", "sepia", PAPER)
    val labels = listOf("黑色", "深灰", "白色", "纸张色", "纸张纹理")
    val default = "black"

    fun label(key: String): String {
        val i = keys.indexOf(key)
        return if (i >= 0) labels[i] else labels[0]
    }

    fun color(key: String): Int = when (key) {
        "gray" -> Color.parseColor("#2B2B30")
        "white" -> Color.parseColor("#F5F5F7")
        "sepia" -> Color.parseColor("#F3E7D0")
        PAPER -> Color.parseColor("#F0E7D6")
        else -> Color.parseColor("#101012")
    }

    /** 程序生成的纸张噪点纹理，平铺成背景（不引用任何外部美术资源） */
    fun texture(ctx: Context): BitmapDrawable {
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        val rnd = Random(20261115L)
        for (y in 0 until size) {
            for (x in 0 until size) {
                val n = rnd.nextInt(15) - 7
                val r = (242 + n).coerceIn(0, 255)
                val g = (232 + n).coerceIn(0, 255)
                val b = (212 + n / 2).coerceIn(0, 255)
                bmp.setPixel(x, y, Color.rgb(r, g, b))
            }
        }
        return BitmapDrawable(ctx.resources, bmp).apply {
            setTileModeXY(Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        }
    }

    /** 传 anchor 时贴着触发行弹出（阅读器三级菜单），不传则保持屏幕居中 */
    fun showDialog(ctx: Context, current: String, anchor: View? = null, onPick: (String) -> Unit) =
        if (anchor != null) OptionDialogs.showAt(ctx, anchor, "背景颜色", keys, labels, current, onPick)
        else OptionDialogs.show(ctx, "背景颜色", keys, labels, current, onPick)
}
