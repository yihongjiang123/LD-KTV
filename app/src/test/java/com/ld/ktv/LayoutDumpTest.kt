package com.ld.ktv

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** 把真实 measure/layout 之后的控件几何与样式导出成 JSON，供离线渲染核对（不是像素渲染，只是布局快照）。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h432dp-land-xhdpi")
class LayoutDumpTest {

    private fun dump(name: String, act: android.app.Activity) {
        val root = act.window.decorView
        root.measure(
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(864, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, 1920, 864)
        val out = StringBuilder("[\n")
        fun walk(v: View) {
            if (v.visibility != View.VISIBLE) return
            val loc = IntArray(2)
            v.getLocationInWindow(loc)
            val idName = try {
                if (v.id != View.NO_ID) act.resources.getResourceEntryName(v.id) else ""
            } catch (e: Exception) { "" }
            val bg = when (val b = v.background) {
                is ColorDrawable -> b.color
                is GradientDrawable -> try { b.color?.defaultColor ?: 0 } catch (e: Exception) { 0 }
                else -> 0
            }
            val tv = v as? TextView
            val text = tv?.text?.toString() ?: ""
            val tc = tv?.currentTextColor ?: 0
            val ts = tv?.textSize ?: 0f
            out.append("{\"id\":\"$idName\",\"cls\":\"${v.javaClass.simpleName}\",\"x\":${loc[0]},\"y\":${loc[1]},\"w\":${v.width},\"h\":${v.height},\"bg\":${bg},\"text\":\"${text.replace("\"","'")}\",\"tc\":$tc,\"ts\":${ts}},\n")
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        out.append("]\n")
        File("/tmp/geom_$name.json").writeText(out.toString())
    }

    @Test fun dumpLogin() = dump("login", Robolectric.buildActivity(com.ld.ktv.ui.LoginActivity::class.java).setup().get())
    @Test fun dumpMain() = dump("main", Robolectric.buildActivity(com.ld.ktv.ui.MainActivity::class.java).setup().get())
}
