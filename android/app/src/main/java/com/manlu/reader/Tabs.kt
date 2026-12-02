package com.manlu.reader

import android.content.Intent
import android.content.res.ColorStateList
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/** 底部三个主 Tab：阅读中 / 浏览 / 设置 */
object Tabs {

    const val SHELF = 0
    const val BROWSE = 1
    const val SETTINGS = 2

    fun setup(activity: AppCompatActivity, current: Int) {
        val tabs = intArrayOf(R.id.tabShelf, R.id.tabBrowse, R.id.tabSettings)
        val icons = intArrayOf(R.id.iconShelf, R.id.iconBrowse, R.id.iconSettings)
        val labels = intArrayOf(R.id.labelShelf, R.id.labelBrowse, R.id.labelSettings)

        for (i in tabs.indices) {
            val selected = i == current
            val color = if (selected) ThemeColors.color(activity)
            else ContextCompat.getColor(activity, R.color.text_secondary)
            activity.findViewById<ImageView>(icons[i]).imageTintList = ColorStateList.valueOf(color)
            activity.findViewById<TextView>(labels[i]).setTextColor(color)
            activity.findViewById<android.view.View>(tabs[i]).setOnClickListener {
                if (i != current) {
                    open(activity, i)
                } else if (i == BROWSE && activity is BrowseActivity) {
                    // 已经在浏览 Tab：再按一次回到服务器主页，给明确反馈
                    activity.returnToBrowseHome()
                }
            }
        }
    }

    /**
     * 三个主 Tab 都是 singleTask：已有实例直接带回前台，不存在才创建。
     * 系统会清理目标上面的其它主 Tab；浏览页的目录与滚动位置由 BrowseSession
     * 在 onStop 保存、下次进入时恢复，因此不依赖危险的 Activity 栈重排。
     *
     * 不再使用 REORDER_TO_FRONT：它会把后台 Activity 直接插到栈顶，部分系统
     * 在旋转 / 快速连续切换时会出现生命周期乱序和黑屏。singleTask 是 Android
     * 对「每个主入口最多一个实例」的原生语义，状态恢复由应用自己明确负责。
     */
    fun open(activity: AppCompatActivity, index: Int) {
        val cls = when (index) {
            SHELF -> MainActivity::class.java
            BROWSE -> BrowseActivity::class.java
            else -> SettingsActivity::class.java
        }
        if (activity::class.java == cls) return
        activity.startActivity(Intent(activity, cls))
        // 旧页保持、新页短淡入；窗口底色与页面底色一致，首帧不会闪白。
        activity.overridePendingTransition(R.anim.tab_switch_enter, R.anim.tab_switch_exit)
    }

    /**
     * 系统返回键统一回书架。CLEAR_TOP 会清掉栈里其余 Tab 实例，
     * 避免「从设置返回却落到浏览、再返回又落到设置」这种来回跳。
     * 浏览页的目录层级另外由 BrowseSession 持久化，回书架再进也能续上。
     */
    fun home(activity: AppCompatActivity) {
        if (activity is MainActivity) return
        activity.startActivity(
            Intent(activity, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        )
        activity.overridePendingTransition(R.anim.tab_switch_enter, R.anim.tab_switch_exit)
    }
}
