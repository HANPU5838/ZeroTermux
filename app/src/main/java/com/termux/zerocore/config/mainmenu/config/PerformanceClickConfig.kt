package com.termux.zerocore.config.mainmenu.config

import android.app.Activity
import android.content.Context
import android.graphics.drawable.Drawable
import android.view.View
import com.termux.R
import com.termux.zerocore.config.mainmenu.MainMenuConfig
import com.termux.zerocore.dialog.PerformanceDialog

class PerformanceClickConfig : BaseMenuClickConfig() {

    override fun getType(): Int = MainMenuConfig.CODE_COMMON_FUNCTIONS

    override fun getIcon(context: Context): Drawable? =
        context.getDrawable(R.drawable.ic_performance)

    override fun getString(context: Context): String =
        context.getString(R.string.perf_title)

    override fun onClick(view: View?, context: Context?) {
        val activity = context as? Activity ?: return
        if (activity.isFinishing) return
        PerformanceDialog(activity).show()
    }
}
