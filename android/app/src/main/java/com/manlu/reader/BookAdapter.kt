package com.manlu.reader

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.manlu.reader.databinding.ItemBookBinding

class BookAdapter(
    private val onTap: (Book) -> Unit,
    /** 长按把被按的卡片一起传出去，菜单就能贴着卡片弹出而不是居中 */
    private val onLongTap: (Book, View) -> Unit,
) : RecyclerView.Adapter<BookAdapter.Holder>() {

    private val items = mutableListOf<Book>()
    private val covers = HashMap<String, Bitmap>()

    /** 书架缩放时动态调整封面宽高比，不重新绑定整张列表也能即时生效 */
    var coverRatio: Float = 0.70f

    // ---------- 多选模式（批量删除 / 批量隐私） ----------

    /** 进入后点击 / 长按卡片一律切换选中，正常打开与长按菜单挂起 */
    var selectionMode = false
        set(value) {
            if (field == value) return
            field = value
            if (!value) selected.clear()
            notifyDataSetChanged()
        }

    /** 选中的书目 id（LinkedHashSet 保持点选顺序） */
    val selected = LinkedHashSet<String>()

    /** 多选模式下点击卡片回调 */
    var onToggleSelect: ((Book) -> Unit)? = null

    fun toggleSelected(bookId: String): Boolean {
        if (!selected.add(bookId)) selected.remove(bookId)
        val index = items.indexOfFirst { it.id == bookId }
        if (index >= 0) notifyItemChanged(index)
        return selected.contains(bookId)
    }

    fun isSelected(bookId: String): Boolean = selected.contains(bookId)

    fun submit(list: List<Book>) {
        items.clear()
        items.addAll(list)
        // 列表刷新后丢弃已不存在的选中项，避免批量操作作用到幽灵书目
        if (selected.isNotEmpty()) selected.retainAll(items.map { it.id }.toSet())
        notifyDataSetChanged()
    }

    fun hasCover(bookId: String): Boolean = covers.containsKey(bookId)

    fun setCover(bookId: String, bmp: Bitmap?) {
        if (bmp != null) covers[bookId] = bmp
        val index = items.indexOfFirst { it.id == bookId }
        if (index >= 0) notifyItemChanged(index)
    }

    class Holder(val binding: ItemBookBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemBookBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val book = items[position]
        val ctx = holder.binding.root.context
        holder.binding.tvTitle.text = book.name
        val cover = covers[book.id]
        holder.binding.imgCover.ratio = coverRatio
        if (cover != null) {
            holder.binding.imgCover.setImageBitmap(cover)
            holder.binding.imgCover.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
        } else {
            holder.binding.imgCover.setImageDrawable(null)
            holder.binding.imgCover.scaleType = android.widget.ImageView.ScaleType.CENTER
        }
        val progress = BookStore.getProgress(ctx, book.id)
        holder.binding.tvProgress.text = when {
            book.isRemote && progress > 0 -> "流式 · 读到 ${progress + 1} 页"
            book.isRemote -> "流式阅读"
            progress <= 0 -> "未读"
            else -> "读到 ${progress + 1} 页"
        }

        if (selectionMode) {
            val sel = selected.contains(book.id)
            holder.binding.tvBadge.visibility = View.VISIBLE
            holder.binding.tvBadge.text = if (sel) "✓" else "○"
            holder.binding.card.alpha = if (sel) 1f else 0.55f
            holder.binding.card.setOnClickListener { onToggleSelect?.invoke(book) }
            holder.binding.card.setOnLongClickListener { onToggleSelect?.invoke(book); true }
        } else {
            holder.binding.tvBadge.visibility = View.GONE
            holder.binding.card.alpha = 1f
            holder.binding.card.setOnClickListener { onTap(book) }
            holder.binding.card.setOnLongClickListener { onLongTap(book, holder.binding.card); true }
        }
    }
}
