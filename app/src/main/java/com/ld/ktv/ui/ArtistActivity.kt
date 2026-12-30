package com.ld.ktv.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.ld.ktv.R
import com.ld.ktv.data.Song
import com.ld.ktv.net.Async
import com.ld.ktv.play.PlaybackHub
import com.ld.ktv.source.Artist
import com.ld.ktv.source.SourceManager
import com.ld.ktv.util.ImageLoader
import com.ld.ktv.util.Transitions
import com.ld.ktv.util.toast

/**
 * 歌星页：默认浏览热门歌手网格；左侧搜索框按关键词搜歌手。
 * 点歌手进他的热门歌曲。目录走网易云（两源互补）。
 */
class ArtistActivity : BaseActivity() {

    private val pageSize = 12
    private val tabLabels = listOf(
        R.string.area_all, R.string.area_main_male, R.string.area_main_female,
        R.string.area_hk_male, R.string.area_hk_female, R.string.area_group
    )

    private var stage = 0 // 0 网格 / 1 歌曲
    private var artistPage = 0
    private var artists = emptyList<Artist>()
    private var currentArtist: Artist? = null
    private var songs = emptyList<Song>()
    private var songPage = 1
    private var query = ""
    private var searching = false

    private lateinit var shellContent: FrameLayout
    private var grid: RecyclerView? = null
    private var songList: RecyclerView? = null
    private var songAdapter: SongRowAdapter? = null
    private var activeTab = 0
    private lateinit var inputBox: TextView
    private lateinit var btnIme: TextView
    private lateinit var keyboardHost: FrameLayout
    private lateinit var keyboard: TvKeyboard

    private val handler = Handler(Looper.getMainLooper())
    private val debounce = Runnable { loadArtists() }

    private val hubListener: () -> Unit = { runOnUiThread { ShellController.renderStatus(this) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.shell_subpage)
        ShellController.attach(
            this, getString(R.string.card_singer),
            onBack = { handleBack() },
            onPrev = { prev() },
            onNext = { next() }
        )
        shellContent = findViewById(R.id.shellContent)

        val leftBody = findViewById<FrameLayout>(R.id.shellLeftBody)
        LayoutInflater.from(this).inflate(R.layout.content_artist_search, leftBody, true)
        inputBox = leftBody.findViewById(R.id.inputBox)
        btnIme = leftBody.findViewById(R.id.btnIme)
        keyboardHost = leftBody.findViewById(R.id.keyboardHost)
        inputBox.setOnClickListener { openSystemIme() }
        btnIme.setOnClickListener { openSystemIme() }

        keyboard = TvKeyboard(this)
        keyboard.onChar = { s -> appendText(s) }
        keyboard.onBackspace = { backspace() }
        keyboard.onClear = { setQuery("") }
        keyboard.onSearch = {
            handler.removeCallbacks(debounce)
            loadArtists()
        }
        keyboardHost.addView(
            keyboard,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT)
        )

        showGrid()
        loadArtists()
    }

    // ------------------------------------------------------------ 搜索输入

    private fun appendText(text: String) {
        setQuery(query + text)
    }

    private fun backspace() {
        if (query.isNotEmpty()) setQuery(query.dropLast(1))
    }

    private fun setQuery(value: String) {
        query = value
        inputBox.text = if (value.isEmpty()) getString(R.string.singer_hint) else value
        inputBox.setTextColor(getColor(if (value.isEmpty()) R.color.text_hint else R.color.text_primary))
        handler.removeCallbacks(debounce)
        handler.postDelayed(debounce, 320)
    }

    // ------------------------------------------------------------ 网格阶段

    private fun showGrid() {
        stage = 0
        shellContent.removeAllViews()
        LayoutInflater.from(this).inflate(R.layout.content_artist, shellContent, true)
        val tabs = shellContent.findViewById<LinearLayout>(R.id.tabRow)
        tabLabels.forEachIndexed { i, res ->
            val pill = TextView(this)
            pill.text = getString(res)
            pill.textSize = resources.getDimension(R.dimen.text_caption) / resources.displayMetrics.density
            pill.setPadding(28, 12, 28, 12)
            val lp = android.view.ViewGroup.MarginLayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.marginStart = 16
            pill.layoutParams = lp
            ShellController.bindTabPill(pill) { pickTab(i) }
            tabs.addView(pill)
        }
        // 分类栏与输入框/软键盘双向直达：输入框按 RIGHT 一键到分类栏首项，键盘每行右缘按 RIGHT 也直达分类栏
        if (tabs.childCount > 0) {
            val firstTab = tabs.getChildAt(0)
            inputBox.nextFocusRightId = firstTab.id
            firstTab.nextFocusLeftId = inputBox.id
            keyboard.setRightEdgeFocusTarget(firstTab.id)
        }
        grid = shellContent.findViewById(R.id.grid)
        com.ld.ktv.util.Grids.apply(this, grid!!, 4, 120)
        renderTabs()
        inputBox.post { if (!isFinishing && stage == 0) inputBox.requestFocus() }
    }

    private var artistToken = 0

    private fun pickTab(index: Int) {
        activeTab = index
        renderTabs()
        // 切分类立即清空临时搜索词、回到第一页并按该分类重新拉取真实结果筛选
        query = ""
        artistPage = 0
        stage = 0
        loadArtists()
    }

    private fun renderTabs() {
        val tabs = shellContent.findViewById<LinearLayout>(R.id.tabRow)
        for (i in 0 until tabs.childCount) {
            val pill = tabs.getChildAt(i) as TextView
            ShellController.renderTabPill(pill, i == activeTab)
        }
    }

    private fun loadArtists() {
        searching = true
        val token = ++artistToken
        val cat = activeTab
        val pageNow = artistPage
        val q = query
        val source = SourceManager.get("netease")
        Async.run({
            val r = if (q.isBlank()) source.artistsByCategory(cat, pageNow) else source.searchArtists(q)
            r
        }) { result ->
            if (isFinishing || token != artistToken) return@run
            searching = false
            result.onSuccess { list ->
                artists = list
                val empty = artists.isEmpty()
                grid?.adapter = ArtistAdapter(artists) { openArtist(it) }
                shellContent.findViewById<View>(R.id.emptyState)?.visibility =
                    if (empty) View.VISIBLE else View.GONE
                ShellController.setPage(this, pageNow + 1, maxOf(1, if (artists.size < 30) 1 else pageNow + 2))
            }.onFailure {
                if (token != artistToken) return@onFailure
                artists = emptyList()
                shellContent.findViewById<View>(R.id.emptyState)?.visibility = View.VISIBLE
            }
        }
    }

    // ------------------------------------------------------------ 歌曲阶段

    private fun openArtist(artist: Artist) {
        currentArtist = artist
        stage = 1
        songPage = 1
        ShellController.attach(this, artist.name, onBack = { handleBack() })
        shellContent.removeAllViews()
        LayoutInflater.from(this).inflate(R.layout.content_list, shellContent, true)
        songList = shellContent.findViewById(R.id.list)
        songList!!.layoutManager = GridLayoutManager(this, 2)
        songAdapter = SongRowAdapter(
            onPlay = { play(it) },
            onEnqueue = { enqueue(it) }
        )
        songList!!.adapter = songAdapter

        Async.run({
            val netease = SourceManager.get("netease")
            // 热门歌曲接口取不到时，按歌手名兜底搜索，并只保留该歌手的歌，避免混入无关版本
            val top = netease.artistSongs(artist.id)
            if (top.isNotEmpty()) top
            else netease.search(artist.name, 20).filter { it.singer.contains(artist.name, ignoreCase = true) }
        }) { result ->
            if (isFinishing) return@run
            result.onSuccess { list -> songs = list; renderSongs() }
                .onFailure { songs = emptyList(); renderSongs() }
        }
    }

    private fun renderSongs() {
        val totalPages = ((songs.size + pageSize - 1) / pageSize).coerceAtLeast(1)
        songPage = songPage.coerceIn(1, totalPages)
        val from = (songPage - 1) * pageSize
        val to = minOf(from + pageSize, songs.size)
        songAdapter?.submit(if (songs.isEmpty()) emptyList() else songs.subList(from, to))
        val empty = songs.isEmpty()
        shellContent.findViewById<View>(R.id.emptyState)?.visibility = if (empty) View.VISIBLE else View.GONE
        songList?.visibility = if (empty) View.GONE else View.VISIBLE
        ShellController.setPage(this, songPage, totalPages)
    }

    private fun handleBack() {
        if (stage == 1) {
            showGrid()
            loadArtists()
        } else {
            finish()
        }
    }

    private fun prev() {
        if (stage == 1) {
            if (songPage > 1) { songPage--; renderSongs() }
        } else if (artistPage > 0 && query.isBlank()) {
            artistPage--
            loadArtists()
        }
    }

    private fun next() {
        if (stage == 1) {
            val total = ((songs.size + pageSize - 1) / pageSize).coerceAtLeast(1)
            if (songPage < total) { songPage++; renderSongs() }
        } else if (query.isBlank()) {
            artistPage++
            loadArtists()
        }
    }

    // ------------------------------------------------------------ 歌手搜索（系统输入法弹窗）

    private fun openSystemIme() {
        val dialog = android.app.Dialog(this, R.style.SheetDialog)
        val view = android.view.LayoutInflater.from(this).inflate(R.layout.dialog_ime, null)
        dialog.setContentView(view)
        val edit = view.findViewById<EditText>(R.id.imeInput)
        edit.setText(query)
        edit.setSelection(edit.text?.length ?: 0)

        fun submit() {
            setQuery(edit.text?.toString()?.trim().orEmpty())
            artistPage = 0
            dialog.dismiss()
            handler.removeCallbacks(debounce)
            loadArtists()
        }

        view.findViewById<View>(R.id.btnImeCancel).setOnClickListener { dialog.dismiss() }
        view.findViewById<View>(R.id.btnImeSearch).setOnClickListener { submit() }
        edit.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) { submit(); true } else false
        }

        dialog.window?.let { window ->
            window.setBackgroundDrawableResource(android.R.color.transparent)
            window.setLayout(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
            window.setGravity(android.view.Gravity.BOTTOM)
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        }
        dialog.show()
        edit.requestFocus()
    }

    // ------------------------------------------------------------ 分页 / 生命周期

    override fun onResume() {
        super.onResume()
        PlaybackHub.addListener(hubListener)
        ShellController.renderStatus(this)
    }

    override fun onPause() {
        PlaybackHub.removeListener(hubListener)
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        handleBack()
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

    private class ArtistAdapter(
        private val items: List<Artist>,
        private val onClick: (Artist) -> Unit
    ) : RecyclerView.Adapter<ArtistAdapter.Holder>() {

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_artist, parent, false)
            return Holder(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            private val name: TextView = view.findViewById(R.id.tvArtistName)
            private val avatar: ImageView = view.findViewById(R.id.ivAvatar)
            fun bind(artist: Artist) {
                name.text = artist.name
                ImageLoader.load(avatar, artist.avatar, R.drawable.ic_person, "https://music.163.com/")
                itemView.setOnClickListener { onClick(artist) }
            }
        }
    }
}
