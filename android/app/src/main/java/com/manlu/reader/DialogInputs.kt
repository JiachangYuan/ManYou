package com.manlu.reader

import android.content.Context
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout

/**
 * 统一的弹窗输入框入口：app 里所有代码创建的输入框都从这里拿，
 * 样式指向 themes.xml 的 ManLuInput（与服务器弹窗等 XML 布局同源），
 * 避免各弹窗各写一套圆角 / 内边距 / 文字色。
 */
object DialogInputs {

    /**
     * 创建统一样式的输入框。
     * @param hint 占位文字
     * @param isPassword 密码框（密文显示）
     */
    fun inflate(context: Context, hint: String, isPassword: Boolean = false): EditText {
        val input = LayoutInflater.from(context)
            .inflate(R.layout.view_input, null) as EditText
        input.hint = hint
        input.inputType = if (isPassword) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT
        }
        return input
    }

    /**
     * AlertDialog.setView 的包装容器：系统弹窗的内容默认贴边，
     * 这里补上与卡片式布局一致的水平边距，输入框不会顶到弹窗边缘。
     */
    fun wrapped(context: Context, input: EditText, horizontalDp: Int = 16): View {
        val d = context.resources.displayMetrics.density
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            leftMargin = (horizontalDp * d).toInt()
            rightMargin = (horizontalDp * d).toInt()
            topMargin = (6 * d).toInt()
            bottomMargin = (6 * d).toInt()
        }
        return FrameLayout(context).apply { addView(input, lp) }
    }
}
