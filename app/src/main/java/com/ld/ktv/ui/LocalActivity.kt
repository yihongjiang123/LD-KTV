package com.ld.ktv.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import com.ld.ktv.R
import com.ld.ktv.play.PlaybackHub
import com.ld.ktv.util.Transitions

/** 本地页：已缓存到本机的歌曲。当前缓存未保存歌曲元数据，先展示空态。 */
class LocalActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.shell_subpage)
        ShellController.attach(this, getString(R.string.local))

        val content = findViewById<FrameLayout>(R.id.shellContent)
        LayoutInflater.from(this).inflate(R.layout.content_list, content, true)
        content.findViewById<TextView>(R.id.emptyText).text = getString(R.string.local_hint)
        ShellController.setPage(this, 1, 1)
    }

    override fun onResume() {
        super.onResume()
        PlaybackHub.addListener(hubListener)
        ShellController.renderStatus(this)
    }

    override fun onPause() {
        PlaybackHub.removeListener(hubListener)
        super.onPause()
    }

    private val hubListener: () -> Unit = { runOnUiThread { ShellController.renderStatus(this) } }

    override fun finish() {
        super.finish()
        Transitions.apply(this)
    }
}
