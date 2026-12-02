package com.manlu.reader

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.manlu.reader.databinding.ItemOpdsBinding

/**
 * OPDS 目录网格：封面预览 + 标题，点击进入下一级目录或打开漫画。
 *
 * 目录仍然是多级的，这里只是把「文件列表」换成「带封面预览的书架样式」。
 * 目录项的封面由 BrowseActivity 取其第一个子节点回填（setCover）。
 * 末尾保留一个很轻的页脚：接近底部时自动加载，加载中只显示省略号，不再需要手动点。
 */
class OpdsAdapter(
    private val auth: () -> AuthCredentials?,
    private val onTap: (RemoteClient.OpdsEntry) -> Unit,
    private val onLongTap: (RemoteClient.OpdsEntry, View) -> Unit,
    private val onMore: () -> Unit,
) : RecyclerView.Adapter<OpdsAdapter.Holder>() {

    private val items = mutableListOf<RemoteClient.OpdsEntry>()
    /** 目录项 url → 子节点封面地址 */
    private val coverOverrides = HashMap<String, String>()
    private var nextUrl: String? = null
    private var footerLoading = false
    private var footerError = false

    /** 封面宽高比：漫画开本固定比例，浏览页缩放只改列数 */
    private var coverRatio = 0.70f

    /** 只更新比例值，可见项由 BrowseActivity 直接改 RatioImageView，避免整表重绑导致封面闪烁 */
    fun setCoverRatio(r: Float) {
        coverRatio = r
    }

    fun submit(list: List<RemoteClient.OpdsEntry>, next: String?) {
        items.clear()
        items.addAll(list)
        coverOverrides.clear()
        nextUrl = next
        footerLoading = false
        footerError = false
        notifyDataSetChanged()
    }

    /** 渐进回填：只插入条目，不改变页脚状态 */
    fun appendBatch(list: List<RemoteClient.OpdsEntry>) {
        if (list.isEmpty()) return
        val start = items.size
        items.addAll(list)
        notifyItemRangeInserted(start, list.size)
        if (nextUrl != null) notifyItemChanged(items.size)
    }

    fun append(list: List<RemoteClient.OpdsEntry>, next: String?) {
        val start = items.size
        items.addAll(list)
        nextUrl = next
        notifyDataSetChanged()
    }

    fun setNext(next: String?) {
        if (nextUrl == next) return
        nextUrl = next
        notifyDataSetChanged()
    }

    fun setFooterLoading(on: Boolean) {
        if (footerLoading == on) return
        footerLoading = on
        if (on) footerError = false
        if (nextUrl != null) notifyItemChanged(items.size)
    }

    fun setFooterError(on: Boolean) {
        footerError = on
        footerLoading = false
        if (nextUrl != null) notifyItemChanged(items.size)
    }

    fun hasFooterError(): Boolean = footerError

    fun realCount(): Int = items.size

    fun entryAt(i: Int): RemoteClient.OpdsEntry? = items.getOrNull(i)

    /** 主线程调用：回填某个目录项的子节点封面 */
    fun setCover(url: String, thumb: String) {
        if (thumb.isBlank() || coverOverrides[url] == thumb) return
        coverOverrides[url] = thumb
        val i = items.indexOfFirst { it.url == url }
        if (i >= 0) notifyItemChanged(i)
    }

    class Holder(val binding: ItemOpdsBinding) : RecyclerView.ViewHolder(binding.root)

    override fun getItemCount(): Int = items.size + if (nextUrl != null) 1 else 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemOpdsBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val b = holder.binding
        if (position >= items.size) {
            b.imgCover.setImageDrawable(null)
            b.imgCover.tag = null
            b.imgCover.visibility = View.INVISIBLE
            b.tvFolder.visibility = View.VISIBLE
            b.tvFolder.textSize = 22f
            b.tvFolder.text = when {
                footerLoading -> "⋯"
                footerError -> "↻"
                else -> "↓"
            }
            b.tvTitle.text = when {
                footerLoading -> "加载中…"
                footerError -> "加载失败 · 点此重试"
                else -> "继续加载"
            }
            b.tvMeta.text = ""
            b.card.setOnClickListener { onMore() }
            b.card.setOnLongClickListener(null)
            return
        }
        val e = items[position]
        if (b.imgCover.ratio != coverRatio) {
            b.imgCover.ratio = coverRatio
            b.imgCover.requestLayout()
        }
        b.tvTitle.text = e.title
        b.card.setOnClickListener { onTap(e) }
        b.card.setOnLongClickListener { onLongTap(e, b.card); true }

        // 目录项：优先用子节点封面；书籍项：用 feed 自带的缩略图
        val thumb = coverOverrides[e.url] ?: e.thumb
        b.imgCover.tag = thumb
        b.imgCover.setImageDrawable(null)
        b.imgCover.visibility = View.VISIBLE
        b.imgCover.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
        b.tvFolder.visibility = View.VISIBLE
        // 封面还没加载出来时的占位：目录用文件夹，漫画（叶节点）用图书，别再拿标题首字充数
        b.tvFolder.textSize = if (e.isCatalog) 30f else 28f
        b.tvFolder.text = if (e.isCatalog) "📁" else "📖"

        // 目录只在封面下方用文字标注，预览图内不再叠加角标
        b.tvMeta.text = if (e.isCatalog) "目录" else buildString {
            append(e.ext.uppercase())
            if (e.size > 0) {
                append(" · ")
                append(formatSize(e.size))
            }
        }

        if (thumb.isNotBlank()) {
            val width = b.imgCover.layoutParams.width.takeIf { it > 0 } ?: 320
            Thumbs.load(b.root.context, thumb, auth(), width) { url, bmp ->
                if (b.imgCover.tag == url && bmp != null) {
                    b.imgCover.setImageBitmap(bmp)
                    b.tvFolder.visibility = View.GONE
                }
            }
        }
    }

    private fun formatSize(bytes: Long): String = when {
        bytes <= 0 -> ""
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        bytes < 1024L * 1024 * 1024 -> "%.0f MB".format(bytes / 1048576.0)
        else -> "%.1f GB".format(bytes / 1073741824.0)
    }
}
