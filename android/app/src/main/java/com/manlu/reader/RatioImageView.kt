package com.manlu.reader

import android.content.Context
import android.util.AttributeSet
import android.view.View
import androidx.appcompat.widget.AppCompatImageView

/**
 * 强制宽高比的封面容器。
 * 漫画单行本开本（A5/B6 等）宽高比约 1:1.41~1.42，默认 ratio=0.70（宽/高）。
 */
class RatioImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : AppCompatImageView(context, attrs) {

    var ratio: Float = 0.70f

    init {
        context.obtainStyledAttributes(attrs, R.styleable.RatioImageView).apply {
            ratio = getFloat(R.styleable.RatioImageView_ratio, 0.70f)
            recycle()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val mode = View.MeasureSpec.getMode(widthMeasureSpec)
        val w = if (mode == View.MeasureSpec.UNSPECIFIED) suggestedMinimumWidth
        else View.MeasureSpec.getSize(widthMeasureSpec)
        val h = (w / ratio).toInt().coerceAtLeast(1)
        // setMeasuredDimension 接收像素值，不能把 MeasureSpec 当尺寸传进去
        setMeasuredDimension(w, h)
    }
}
