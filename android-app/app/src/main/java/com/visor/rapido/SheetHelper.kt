package com.visor.rapido

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog

data class SheetActionItem(
    @DrawableRes val iconRes: Int,
    val title: String,
    val subtitle: String? = null,
    @ColorRes val tintRes: Int = R.color.accent,
    val onClick: () -> Unit
)

object SheetHelper {
    fun showActions(context: Context, title: String, items: List<SheetActionItem>) {
        val dialog = BottomSheetDialog(context)
        val view = LayoutInflater.from(context).inflate(R.layout.sheet_action_list, null)
        view.findViewById<TextView>(R.id.sheetTitle).text = title
        val container = view.findViewById<LinearLayout>(R.id.sheetItemsContainer)

        items.forEach { item ->
            val row = LayoutInflater.from(context).inflate(R.layout.sheet_action_row, container, false)
            val icon = row.findViewById<ImageView>(R.id.actionIcon)
            val titleView = row.findViewById<TextView>(R.id.actionTitle)
            val subView = row.findViewById<TextView>(R.id.actionSubtitle)

            icon.setImageResource(item.iconRes)
            icon.setColorFilter(ContextCompat.getColor(context, item.tintRes))
            titleView.text = item.title
            if (!item.subtitle.isNullOrBlank()) {
                subView.text = item.subtitle
                subView.visibility = View.VISIBLE
            }
            row.setOnClickListener {
                dialog.dismiss()
                item.onClick()
            }
            container.addView(row)
        }

        dialog.setContentView(view)
        dialog.show()
    }
}
