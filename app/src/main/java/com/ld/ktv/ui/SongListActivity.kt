package com.ld.ktv.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.ld.ktv.R
import com.ld.ktv.data.Song
import com.ld.ktv.data.SongStore
import com.ld.ktv.play.PlaybackHub
import com.ld.ktv.source.SourceManager
import com.ld.ktv.util.Transitions
import com.ld.ktv.util.toast

/** 收藏 / 最近演唱：编号列表，支持数字快捷键跳到对应歌号。 */
class SongListActivity : BaseActivity() {

    companion object {
        const val EXTRA_MODE = "mode"
        const val MODE_RECENT = "recent"
        const val MODE_FAVORITE = "favorite"
    }

    private lateinit var list: RecyclerView
    private lateinit var adapter: SongRowAdapter
    private lateinit var emptyView: View
    private lateinit var emptyText: TextView
    private var mode: String = MODE_RECENT

    private val jumper = NumberJumper { index -> jumpTo(index) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.shell_subpage)
        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_RECENT

        val title = if (mode == MODE_FAVORITE) getString(R.string.favorites) else getString(R.string.recent_sing)
        ShellController.attach(this, title)

        val content = findViewById<FrameLayout>(R.id.shellContent)
        android.view.LayoutInflater.from(this).inflate(R.layout.content_list, content, true)
        list = content.findViewById(R.id.list)
        emptyView = content.findViewById(R.id.emptyState)
        emptyText = content.findViewById(R.id.emptyText)

        adapter = SongRowAdapter(
            showFavorite = true,
            onPlay = { play(it) },
            onFavoriteChanged = { _, _ ->
                if (mode == MODE_FAVORITE) reload(keepIndex = true)
            },
            onEnqueue = { song ->
                PlaybackHub.enqueue(song)
                toast("已加入待唱，队列 ${PlaybackHub.queueSnapshot().size} 首")
            }
        )
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
    }

    override fun onResume() {
        super.onResume()
        PlaybackHub.addListener(hubListener)
        reload()
        ShellController.renderStatus(this)
    }

    override fun onPause() {
        PlaybackHub.removeListener(hubListener)
        super.onPause()
    }

    private val hubListener: () -> Unit = { runOnUiThread { ShellController.renderStatus(this) } }

    private fun reload(keepIndex: Boolean = false) {
        val sourceId = SourceManager.current().id
        val songs: List<Song> =
            if (mode == MODE_FAVORITE) SongStore.favorites(sourceId) else SongStore.recents(sourceId)
        adapter.submit(songs)
        val empty = songs.isEmpty()
        emptyView.visibility = if (empty) View.VISIBLE else View.GONE
        list.visibility = if (empty) View.GONE else View.VISIBLE
        emptyText.text =
            if (mode == MODE_FAVORITE) getString(R.string.empty_fav) else getString(R.string.empty_recent)
        ShellController.setPage(this, 1, 1)
        if (!empty && !keepIndex) {
            list.post {
                list.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    ?: list.requestFocus()
            }
        }
    }

    private fun jumpTo(number: Int) {
        if (number < 1 || number > adapter.itemCount) return
        list.scrollToPosition(number - 1)
        list.post {
            list.findViewHolderForAdapterPosition(number - 1)?.itemView?.requestFocus()
        }
    }

    private fun play(song: Song) {
        startActivity(PlayerActivity.intentOf(this, song))
        Transitions.apply(this)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val digit = when (event.keyCode) {
                KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> '0'
                KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_NUMPAD_1 -> '1'
                KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_NUMPAD_2 -> '2'
                KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_NUMPAD_3 -> '3'
                KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_NUMPAD_4 -> '4'
                KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_NUMPAD_5 -> '5'
                KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_NUMPAD_6 -> '6'
                KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_NUMPAD_7 -> '7'
                KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_NUMPAD_8 -> '8'
                KeyEvent.KEYCODE_9, KeyEvent.KEYCODE_NUMPAD_9 -> '9'
                else -> null
            }
            if (digit != null) {
                jumper.onDigit(digit)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun finish() {
        super.finish()
        Transitions.apply(this)
    }
}
