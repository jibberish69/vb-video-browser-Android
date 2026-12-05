package app.videobrowser.player.ui

import android.content.Context
import android.view.Menu
import android.widget.LinearLayout
import app.videobrowser.player.R
import app.videobrowser.player.util.*
import com.google.android.material.bottomsheet.BottomSheetDialog

internal fun showActionSheet(context: Context, title: String, menu: Menu) {
    val sheet = BottomSheetDialog(context)
    val list = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(14), dp(18), dp(18))
        addView(context.text(title, 19f, R.color.text, bold = true).apply {
            setPadding(dp(8), 0, dp(8), dp(10))
            androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
        })
    }
    for (i in 0 until menu.size()) {
        val item = menu.getItem(i)
        if (!item.isVisible) continue
        list.addView(context.text(item.title.toString(), 16f, R.color.text).apply {
            named("sheet:${item.itemId}")
            minHeight = dp(48)
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
            val ripple = android.util.TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)) setBackgroundResource(ripple.resourceId)
            isEnabled = item.isEnabled
            isFocusable = true
            setOnClickListener { sheet.dismiss(); menu.performIdentifierAction(item.itemId, 0) }
        }, lp(MATCH, WRAP))
    }
    sheet.setContentView(androidx.core.widget.NestedScrollView(context).apply { addView(list) })
    PrivacyDialogs.protect(sheet, context)
    sheet.show()
}
