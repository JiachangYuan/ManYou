package com.manlu.reader

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.manlu.reader.databinding.DialogAddServerBinding

/**
 * 服务器新增 / 编辑弹窗（浏览页与设置页共用）。
 *
 * 不用系统默认 AlertDialog 的标题栏 + 原生下划线输入框，改为与设置页、
 * 三级菜单完全相同的卡片式布局：圆角白卡片、居中标题、细分隔线、
 * 分组小标题、独立的操作卡片，强调色统一跟随主题色。
 *
 * 校验失败时不会关闭弹窗，用户改完可以直接再点保存。
 */
object ServerDialogs {

    fun add(context: Context, onSaved: () -> Unit) = show(context, null, onSaved)

    fun edit(context: Context, existing: ServerConfig, onSaved: () -> Unit) =
        show(context, existing, onSaved)

    private fun show(context: Context, existing: ServerConfig?, onSaved: () -> Unit) {
        val b = DialogAddServerBinding.inflate(LayoutInflater.from(context))
        val dialog = AlertDialog.Builder(context)
            .setView(b.root)
            .setCancelable(true)
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val segments = listOf(
            Triple(
                b.btnWebdav, "webdav",
                "示例：http://192.168.0.25:5005/dav（群晖为 /dav 或 /webdav）"
            ),
            Triple(
                b.btnSmb, "smb",
                "示例：smb://192.168.0.25/share（可留空路径，浏览时再选共享）"
            ),
            Triple(
                b.btnOpds, "opds",
                "示例：http://192.168.0.25:25600/opds/v1.2/catalog\n" +
                    "Komga 需在「服务器设置→用户」开启「页面流式传输」，才能逐页免缓存阅读"
            ),
        )

        var type = existing?.type ?: "webdav"

        fun selectType(t: String) {
            type = t
            val dim = ContextCompat.getColor(context, R.color.text_secondary)
            segments.forEach { (view, key, hint) ->
                val on = key == t
                view.background = ContextCompat.getDrawable(
                    context,
                    if (on) R.drawable.segment_on else R.drawable.input_bg
                )
                view.setTextColor(if (on) Color.WHITE else dim)
                if (on) b.tvTypeHint.text = hint
            }
        }

        segments.forEach { (view, key, _) -> view.setOnClickListener { selectType(key) } }

        if (existing != null) {
            b.tvTitle.text = "编辑服务器"
            b.tvDelete.visibility = View.VISIBLE
            b.etName.setText(existing.name)
            b.etUrl.setText(existing.url)
            b.etUser.setText(existing.user)
            b.etPass.setText(existing.pass)
        }
        selectType(type)

        b.tvDelete.setOnClickListener {
            OptionDialogs.actions(
                context, "删除服务器", listOf("删除「${existing?.name ?: ""}」", "取消")
            ) { which ->
                if (which != 0 || existing == null) return@actions
                BookStore.removeServer(context, existing)
                Toast.makeText(context, "已删除", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                onSaved()
            }
        }

        b.btnCancel.setOnClickListener { dialog.dismiss() }
        b.btnSave.setOnClickListener {
            val name = b.etName.text.toString().trim()
            val url = b.etUrl.text.toString().trim()
            if (name.isBlank() || url.isBlank()) {
                Toast.makeText(context, "名称和地址不能为空", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cfg = ServerConfig(
                type,
                name,
                url,
                b.etUser.text.toString().trim(),
                b.etPass.text.toString(),
            )
            if (existing == null) BookStore.addServer(context, cfg)
            else BookStore.replaceServer(context, existing, cfg)
            Toast.makeText(
                context,
                if (existing == null) "已添加" else "已保存",
                Toast.LENGTH_SHORT
            ).show()
            dialog.dismiss()
            onSaved()
        }

        dialog.show()
        val dm = context.resources.displayMetrics
        dialog.window?.setLayout(
            (dm.widthPixels * 0.9f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }
}
