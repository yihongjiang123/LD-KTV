package com.ld.ktv.ui

import android.app.Dialog
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import com.ld.ktv.R

/**
 * 底部抽屉式确认弹窗（退出软件 / 播放中返回）。
 * 用原生 Dialog 实现，窗口贴底 + 上滑动画，避免额外依赖。
 */
object BottomSheets {

    fun confirm(
        context: Context,
        title: String,
        message: String,
        onCancel: () -> Unit = {},
        onConfirm: () -> Unit
    ) {
        val dialog = Dialog(context, R.style.SheetDialog)
        val view = View.inflate(context, R.layout.dialog_confirm, null)
        dialog.setContentView(view)

        view.findViewById<TextView>(R.id.tvTitle).text = title
        view.findViewById<TextView>(R.id.tvMessage).text = message
        val confirmBtn = view.findViewById<TextView>(R.id.btnConfirm)
        val cancelBtn = view.findViewById<TextView>(R.id.btnCancel)

        confirmBtn.setOnClickListener {
            dialog.dismiss()
            onConfirm()
        }
        cancelBtn.setOnClickListener {
            dialog.dismiss()
            onCancel()
        }
        dialog.setOnCancelListener { onCancel() }

        dialog.window?.let { window ->
            window.setBackgroundDrawableResource(android.R.color.transparent)
            window.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            window.setGravity(Gravity.BOTTOM)
            window.setWindowAnimations(R.style.SheetDialogAnim)
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            val params = window.attributes
            params.dimAmount = 0.6f
            window.attributes = params
        }

        dialog.show()
        // 默认焦点在"取消"，避免误触确认
        cancelBtn.post { cancelBtn.requestFocus() }
    }
}
