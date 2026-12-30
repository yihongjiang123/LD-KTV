package com.ld.ktv

import android.view.View
import com.ld.ktv.ui.ArtistActivity
import com.ld.ktv.ui.CategoryActivity
import com.ld.ktv.ui.LocalActivity
import com.ld.ktv.ui.RankActivity
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 目录类新页面：能正常创建、共享框架控件存在。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h432dp-land-xhdpi")
class CatalogSmokeTest {

    private fun shellIds() = listOf(
        R.id.shellMvWindow, R.id.shellStatus, R.id.shellLeftBody, R.id.shellContent,
        R.id.shellCrumbTitle, R.id.shellBack, R.id.shellPageInfo, R.id.shellPrev, R.id.shellNext,
        R.id.shellBarQueue, R.id.shellBarAccomp, R.id.shellBarSkip, R.id.shellBarPlay,
        R.id.shellBarReplay, R.id.shellBarTune
    )

    @Test
    fun rankActivityInflatesShell() {
        val act = Robolectric.buildActivity(RankActivity::class.java).setup().get()
        shellIds().forEach { assertNotNull("缺控件 $it", act.findViewById<View>(it)) }
        assertNotNull(act.findViewById<View>(R.id.grid))
        assertNotNull(act.findViewById<View>(R.id.list))
    }

    @Test
    fun artistActivityInflatesShell() {
        val act = Robolectric.buildActivity(ArtistActivity::class.java).setup().get()
        shellIds().forEach { assertNotNull("缺控件 $it", act.findViewById<View>(it)) }
        assertNotNull(act.findViewById<View>(R.id.grid))
        assertNotNull(act.findViewById<View>(R.id.langRow) ?: act.findViewById<View>(R.id.tabRow))
    }

    @Test
    fun categoryActivityInflatesShell() {
        val act = Robolectric.buildActivity(CategoryActivity::class.java).setup().get()
        shellIds().forEach { assertNotNull("缺控件 $it", act.findViewById<View>(it)) }
        assertNotNull(act.findViewById<View>(R.id.grid))
    }

    @Test
    fun localActivityInflatesShell() {
        val act = Robolectric.buildActivity(LocalActivity::class.java).setup().get()
        shellIds().forEach { assertNotNull("缺控件 $it", act.findViewById<View>(it)) }
        assertNotNull(act.findViewById<View>(R.id.list))
    }
}
