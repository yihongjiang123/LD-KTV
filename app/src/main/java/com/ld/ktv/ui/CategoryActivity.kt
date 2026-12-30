package com.ld.ktv.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.ld.ktv.R
import com.ld.ktv.data.Song
import com.ld.ktv.net.Async
import com.ld.ktv.play.PlaybackHub
import com.ld.ktv.source.Playlist
import com.ld.ktv.source.SourceManager
import com.ld.ktv.util.ImageLoader
import com.ld.ktv.util.Transitions
import com.ld.ktv.util.toast

/**
 * 分类歌单页：两级导航，目录全部走网易云（用户确认两源互补）。
 * 一级：分类卡片网格 → 二级：该分类下的热门歌单 → 三级：歌单歌曲列表。
 */
class CategoryActivity : BaseActivity() {

    /** 固定中文分类（网易云歌单分类 cat，2026-12 实测可用）。 */
    private val categories = listOf(
        "流行" to "流行金曲",
        "华语" to "华语经典",
        "经典" to "经典老歌",
        "古风" to "古风国风",
        "影视原声" to "影视金曲",
        "对唱" to "情歌对唱",
        "网络歌曲" to "网络热歌",
        "民谣" to "民谣精选"
    )

    private enum class Level { CATEGORY, PLAYLIST, SONG }

    private lateinit var grid: RecyclerView
    private lateinit var gridEmpty: View
    private lateinit var songList: RecyclerView
    private lateinit var listEmpty: View
    private lateinit var listEmptyText: TextView
    private lateinit var paneGrid: FrameLayout
    private lateinit var paneList: FrameLayout

    private var level = Level.CATEGORY
    private var playlists = emptyList<Playlist>()
    private var songs = emptyList<Song>()
    private var selectedCategory: String? = null
    private var selectedPlaylist: Playlist? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.shell_subpage)
        ShellController.attach(this, getString(R.string.category), onBack = { goBack() })

        val content = findViewById<FrameLayout>(R.id.shellContent)
        // 分别放进两个独立容器：避免两个布局内重复 id（grid/emptyState）相互串找、隐藏未命中的 emptyState 盖在分类卡片上
        paneGrid = FrameLayout(this)
        paneList = FrameLayout(this)
        content.addView(paneGrid, FrameLayout.LayoutParams(-1, -1))
        content.addView(paneList, FrameLayout.LayoutParams(-1, -1))
        LayoutInflater.from(this).inflate(R.layout.content_grid, paneGrid, true)
        LayoutInflater.from(this).inflate(R.layout.content_list, paneList, true)
        paneList.visibility = View.GONE

        grid = paneGrid.findViewById(R.id.grid)
        gridEmpty = paneGrid.findViewById(R.id.emptyState)
        songList = paneList.findViewById(R.id.list)
        listEmpty = paneList.findViewById(R.id.emptyState)
        listEmptyText = paneList.findViewById(R.id.emptyText)

        com.ld.ktv.util.Grids.apply(this, grid, 4, 120)
        songList.layoutManager = LinearLayoutManager(this)

        showCategories()
    }

    // ---------- 一级：分类 ----------

    private fun showCategories() {
        level = Level.CATEGORY
        ShellController.setTitle(this, getString(R.string.category))
        selectedCategory = null
        selectedPlaylist = null
        songList.visibility = View.GONE
        listEmpty.visibility = View.GONE
        grid.visibility = View.VISIBLE
        gridEmpty.visibility = View.GONE
        paneList.visibility = View.GONE
        paneGrid.visibility = View.VISIBLE
        grid.adapter = LabelAdapter(categories.map { it.second }) { cat ->
            val code = categories.firstOrNull { it.second == cat }?.first ?: return@LabelAdapter
            loadPlaylists(code)
        }
        ShellController.setPage(this, 1, 1)
        // 进入分类页直接把遥控器焦点放到第一个分类卡片上，立即可见可选
        grid.post { if (!isFinishing && level == Level.CATEGORY) grid.getChildAt(0)?.requestFocus() }
    }

    // ---------- 二级：歌单 ----------

    private fun loadPlaylists(cat: String) {
        selectedCategory = cat
        ShellController.setTitle(this, cat)
        level = Level.PLAYLIST
        paneGrid.visibility = View.VISIBLE
        paneList.visibility = View.GONE
        grid.visibility = View.VISIBLE
        songList.visibility = View.GONE
        listEmpty.visibility = View.GONE
        gridEmpty.visibility = View.GONE
        val source = SourceManager.get("netease")
        Async.run({ source.playlists(cat) }) { result ->
            if (isFinishing) return@run
            result.onSuccess { list ->
                if (level != Level.PLAYLIST || selectedCategory != cat) return@onSuccess
                playlists = list
                grid.adapter = PlaylistAdapter(list) { playlist -> loadSongs(playlist) }
                gridEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                if (list.isEmpty()) toast("这个分类暂时没有歌单，换一个试试")
                else grid.post { if (!isFinishing && level == Level.PLAYLIST) grid.getChildAt(0)?.requestFocus() }
            }.onFailure {
                if (level != Level.PLAYLIST || selectedCategory != cat) return@onFailure
                gridEmpty.visibility = View.VISIBLE
                toast("歌单加载失败，请检查网络")
            }
        }
        ShellController.setPage(this, 1, 1)
    }

    // ---------- 三级：歌单歌曲 ----------

    private fun loadSongs(playlist: Playlist) {
        selectedPlaylist = playlist
        level = Level.SONG
        paneGrid.visibility = View.GONE
        paneList.visibility = View.VISIBLE
        grid.visibility = View.GONE
        gridEmpty.visibility = View.GONE
        songList.visibility = View.VISIBLE
        listEmpty.visibility = View.GONE
        val songs = mutableListOf<Song>()
        val adapter = SongRowAdapter(
            onPlay = { play(it) },
            onEnqueue = { enqueue(it) }
        )
        songList.adapter = adapter
        val source = SourceManager.get("netease")
        Async.run({ source.playlistSongs(playlist.id) }) { result ->
            if (isFinishing) return@run
            result.onSuccess { list ->
                if (level != Level.SONG || selectedPlaylist?.id != playlist.id) return@onSuccess
                songs.clear()
                songs.addAll(list)
                adapter.submit(songs)
                listEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                if (list.isEmpty()) listEmptyText.text = "这个歌单暂时没有歌曲"
            }.onFailure {
                if (level != Level.SONG || selectedPlaylist?.id != playlist.id) return@onFailure
                listEmpty.visibility = View.VISIBLE
                listEmptyText.text = "歌曲加载失败，请检查网络"
            }
        }
        ShellController.setPage(this, 1, 1)
    }

    /** 逐级返回：歌曲 → 歌单 → 分类 → 退出页面。 */
    private fun goBack() {
        when (level) {
            Level.SONG -> selectedPlaylist?.let { selectedCategory?.let { c -> loadPlaylists(c) } }
                ?: showCategories()
            Level.PLAYLIST -> showCategories()
            Level.CATEGORY -> finish()
        }
    }

    override fun onBackPressed() {
        goBack()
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

    /** 一级分类文字卡。 */
    private class LabelAdapter(
        private val items: List<String>,
        private val onClick: (String) -> Unit
    ) : RecyclerView.Adapter<LabelAdapter.Holder>() {

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_category, parent, false)
            return Holder(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            private val name: TextView = view.findViewById(R.id.tvCategoryName)
            fun bind(title: String) {
                name.text = title
                itemView.isFocusable = true
                itemView.isFocusableInTouchMode = true
                itemView.setOnClickListener { onClick(title) }
            }
        }
    }

    /** 二级歌单卡（封面 + 名称）。 */
    private class PlaylistAdapter(
        private val items: List<Playlist>,
        private val onClick: (Playlist) -> Unit
    ) : RecyclerView.Adapter<PlaylistAdapter.Holder>() {

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_playlist, parent, false)
            return Holder(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            private val cover: ImageView = view.findViewById(R.id.ivPlaylistCover)
            private val fallback: ImageView = view.findViewById(R.id.ivPlaylistFallback)
            private val name: TextView = view.findViewById(R.id.tvPlaylistName)
            fun bind(playlist: Playlist) {
                name.text = playlist.name
                itemView.isFocusable = true
                itemView.isFocusableInTouchMode = true
                // 占位图标垫底，封面加载成功后覆盖
                fallback.visibility = View.VISIBLE
                ImageLoader.load(cover, playlist.cover.takeIf { it.isNotBlank() }, R.drawable.ic_music, "https://music.163.com")
                itemView.setOnClickListener { onClick(playlist) }
            }
        }
    }
}
