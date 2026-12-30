package com.ld.ktv.ui

import android.os.Bundle
import android.view.View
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

/** 已点 / 已唱 / 下载 三 tab 合一。 */
class QueueActivity : BaseActivity() {

    private var tab = 0
    private lateinit var adapter: QueueAdapter
    private lateinit var list: RecyclerView
    private lateinit var empty: View
    private lateinit var emptyText: TextView
    private lateinit var tabOrdered: TextView
    private lateinit var tabSung: TextView
    private lateinit var tabDownload: TextView

    private val hubListener: () -> Unit = { runOnUiThread { render() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_queue)

        list = findViewById(R.id.queueList)
        empty = findViewById(R.id.queueEmpty)
        emptyText = findViewById(R.id.queueEmptyText)
        tabOrdered = findViewById(R.id.tabOrdered)
        tabSung = findViewById(R.id.tabSung)
        tabDownload = findViewById(R.id.tabDownload)

        list.layoutManager = LinearLayoutManager(this)
        adapter = QueueAdapter(
            onPlay = { song ->
                PlaybackHub.reportLoading(song)
                startActivity(PlayerActivity.intentOf(this, song))
                Transitions.apply(this)
                finish()
            },
            onTop = { index -> PlaybackHub.moveTop(index); render() },
            onRemove = { index -> PlaybackHub.removeAt(index); render() }
        )
        list.adapter = adapter

        tabOrdered.setOnClickListener { switchTab(0) }
        tabSung.setOnClickListener { switchTab(1) }
        tabDownload.setOnClickListener { switchTab(2) }
    }

    override fun onResume() {
        super.onResume()
        PlaybackHub.addListener(hubListener)
        render()
    }

    override fun onPause() {
        PlaybackHub.removeListener(hubListener)
        super.onPause()
    }

    private fun switchTab(next: Int) {
        if (tab == next) return
        tab = next
        render()
    }

    private fun render() {
        val tabs = listOf(tabOrdered, tabSung, tabDownload)
        tabs.forEachIndexed { i, t ->
            val active = i == tab
            t.isSelected = active
            t.setTextColor(getColor(if (active) R.color.ice else R.color.text_secondary))
            t.typeface = if (active) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
        }

        when (tab) {
            0 -> renderOrdered()
            1 -> renderSung()
            else -> renderDownloaded()
        }
    }

    private fun renderOrdered() {
        val songs = PlaybackHub.queueSnapshot()
        adapter.submit(songs)
        showEmpty(songs.isEmpty(), getString(R.string.queue_empty))
    }

    private fun renderSung() {
        val songs = SongStore.recents(SourceManager.current().id)
        val rowAdapter = SongRowAdapter(
            showFavorite = true,
            onPlay = { play(it) },
            onEnqueue = { enqueue(it) }
        )
        rowAdapter.submit(songs)
        list.adapter = rowAdapter
        showEmpty(songs.isEmpty(), getString(R.string.empty_recent))
    }

    private fun renderDownloaded() {
        list.adapter = adapter
        adapter.submit(emptyList())
        showEmpty(true, getString(R.string.local_hint))
    }

    private fun showEmpty(isEmpty: Boolean, hint: String) {
        empty.visibility = if (isEmpty) View.VISIBLE else View.GONE
        list.visibility = if (isEmpty) View.GONE else View.VISIBLE
        emptyText.text = hint
        if (!isEmpty) {
            list.post { list.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
        }
    }

    private fun play(song: Song) {
        startActivity(PlayerActivity.intentOf(this, song))
        Transitions.apply(this)
    }

    private fun enqueue(song: Song) {
        PlaybackHub.enqueue(song)
        toast("已加入待唱，队列 ${PlaybackHub.queueSnapshot().size} 首")
    }

    override fun finish() {
        super.finish()
        Transitions.apply(this)
    }
}

/** 队列列表：点击即唱，右侧置顶 / 删除。 */
class QueueAdapter(
    private val onPlay: (Song) -> Unit,
    private val onTop: (Int) -> Unit,
    private val onRemove: (Int) -> Unit
) : RecyclerView.Adapter<QueueAdapter.Holder>() {

    private val items = mutableListOf<Song>()

    fun submit(list: List<Song>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): Holder {
        val view = android.view.LayoutInflater.from(parent.context)
            .inflate(R.layout.item_queue_row, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position], position)

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val no: TextView = view.findViewById(R.id.tvNo)
        private val title: TextView = view.findViewById(R.id.tvTitle)
        private val singer: TextView = view.findViewById(R.id.tvSinger)
        private val top: TextView = view.findViewById(R.id.btnTop)
        private val remove: TextView = view.findViewById(R.id.btnRemove)

        fun bind(song: Song, position: Int) {
            no.text = "%02d".format(position + 1)
            title.text = song.name
            singer.text = song.singer
            itemView.setOnClickListener { onPlay(song) }
            top.setOnClickListener { onTop(position) }
            remove.setOnClickListener { onRemove(position) }
        }
    }
}
