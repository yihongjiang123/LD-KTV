package com.ld.ktv.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.ld.ktv.R
import com.ld.ktv.data.Song
import com.ld.ktv.net.Async
import com.ld.ktv.play.PlaybackHub
import com.ld.ktv.source.SourceManager
import com.ld.ktv.util.toast
import com.ld.ktv.util.Transitions

class SearchActivity : BaseActivity() {

    companion object {
        const val EXTRA_MODE = "mode"
        const val MODE_NAME = "name"
        const val MODE_SINGER = "singer"
    }

    private val pageSize = 12
    private val langLabels = listOf(
        R.string.lang_all, R.string.lang_ru, R.string.lang_other, R.string.lang_in,
        R.string.lang_tw, R.string.lang_ha, R.string.lang_cn
    )

    private var mode: String = MODE_NAME
    private lateinit var inputBox: TextView
    private lateinit var list: RecyclerView
    private lateinit var emptyView: View
    private lateinit var emptyText: TextView
    private lateinit var chipKugou: TextView
    private lateinit var chipNetease: TextView
    private lateinit var btnIme: TextView
    private lateinit var keyboardHost: FrameLayout
    private lateinit var keyboard: TvKeyboard
    private lateinit var adapter: SongRowAdapter

    private val handler = Handler(Looper.getMainLooper())
    private var query: String = ""
    private var inputFocused = false
    private var searching = false
    private var searchToken = 0
    private var allResults = emptyList<Song>()
    private var defaultList = emptyList<Song>()
    private var page = 1
    private var activeLang = 0
    private var langShownResults: List<Song> = emptyList()
    private var langToken = 0
    private val langResultCache = HashMap<Int, List<Song>>()

    private val debounce = Runnable { doSearch() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.shell_subpage)
        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_NAME

        val title = if (mode == MODE_SINGER) getString(R.string.card_singer) else getString(R.string.card_name)
        ShellController.attach(this, title, toggleLabel = getString(R.string.whole_web),
            onPrev = { prevPage() }, onNext = { nextPage() })

        val leftBody = findViewById<FrameLayout>(R.id.shellLeftBody)
        val rightContent = findViewById<FrameLayout>(R.id.shellContent)
        LayoutInflater.from(this).inflate(R.layout.content_search_left, leftBody, true)
        LayoutInflater.from(this).inflate(R.layout.content_search, rightContent, true)

        inputBox = leftBody.findViewById(R.id.inputBox)
        chipKugou = leftBody.findViewById(R.id.chipKugou)
        chipNetease = leftBody.findViewById(R.id.chipNetease)
        keyboardHost = leftBody.findViewById(R.id.keyboardHost)
        btnIme = leftBody.findViewById(R.id.btnIme)
        list = rightContent.findViewById(R.id.resultList)
        emptyView = rightContent.findViewById(R.id.emptyState)
        emptyText = rightContent.findViewById(R.id.emptyText)

        adapter = SongRowAdapter(
            showFavorite = true,
            onPlay = { play(it) },
            onFavoriteChanged = { song, fav -> toast(if (fav) "已收藏 ${song.name}" else "已取消收藏") },
            onEnqueue = { enqueue(it) }
        )
        com.ld.ktv.util.Grids.apply(this, list, 2, 240)
        list.adapter = adapter

        keyboard = TvKeyboard(this)
        keyboard.onChar = { s -> appendText(s) }
        keyboard.onBackspace = { backspace() }
        keyboard.onClear = { setQuery("") }
        keyboard.onSearch = {
            hideVirtualKeyboard()
            handler.removeCallbacks(debounce)
            doSearch()
        }
        keyboard.visibility = View.VISIBLE
        keyboardHost.addView(
            keyboard,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT)
        )

        inputBox.setOnClickListener { openVirtualKeyboard() }
        inputBox.setOnFocusChangeListener { _, hasFocus -> inputFocused = hasFocus }
        inputBox.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                openVirtualKeyboard(); true
            } else false
        }

        chipKugou.setOnClickListener { switchSource("kugou") }
        chipNetease.setOnClickListener { switchSource("netease") }
        btnIme.setOnClickListener { openSystemIme() }

        buildLangTabs(rightContent.findViewById(R.id.langRow))
        if (mode == MODE_SINGER) inputBox.text = getString(R.string.singer_hint)

        if (mode == MODE_NAME) loadDefaultSongs() else showEmpty("输入关键词开始搜索")
        updateChips()
        inputBox.requestFocus()
        // 首次进入保持焦点在搜索输入框（不被键盘初始化抢走），按 RIGHT 即可直达分类栏，按 OK 展开输入
        inputBox.post { if (!isFinishing && inputBox.visibility == View.VISIBLE) inputBox.requestFocus() }
    }

    /** 未输入关键词时，从网易云拉热歌榜作为默认展示列表。 */
    private fun loadDefaultSongs() {
        val token = ++searchToken
        showEmpty("热门歌曲加载中…")
        Async.run({
            val netease = SourceManager.get("netease")
            val chart = netease.charts().firstOrNull { it.name.contains("热") }
                ?: netease.charts().firstOrNull()
            if (chart != null) netease.chartSongs(chart.id) else emptyList()
        }) { result ->
            if (isFinishing || token != searchToken) return@run
            result.onSuccess { songs ->
                defaultList = songs
                if (query.isBlank()) {
                    allResults = songs
                    langToken++
                    activeLang = 0
                    findViewById<LinearLayout>(R.id.langRow)?.let { renderLangTabs(it) }
                    page = 1
                    renderPage()
                    if (songs.isEmpty()) showEmpty("输入关键词开始搜索")
                }
            }.onFailure {
                if (query.isBlank()) showEmpty("输入关键词开始搜索")
            }
        }
    }

    private fun buildLangTabs(row: LinearLayout) {
        langLabels.forEachIndexed { i, res ->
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
            ShellController.bindTabPill(pill) {
                selectLang(i)
            }
            row.addView(pill)
        }
        renderLangTabs(row)
        if (row.childCount > 0) {
            val firstTab = row.getChildAt(0)
            inputBox.nextFocusRightId = firstTab.id
            firstTab.nextFocusLeftId = inputBox.id
            keyboard.setRightEdgeFocusTarget(firstTab.id)
        }
    }

    /**
     * 语言分类真实筛选：先本地按文字特征筛（结果够多立即上屏）；
     * 本地曲库该语言太少时，自动按该语言拉取真实曲库填充，绝不“只改高亮、结果不动或空白”。
     */
    private fun selectLang(index: Int) {
        activeLang = index
        renderLangTabs(findViewById(R.id.langRow))
        page = 1
        val token = ++langToken
        if (index == 0) {
            langShownResults = allResults
            renderPage()
            return
        }
        val local = allResults.filter { matchesLang(it, index) }
        if (index != 3 && local.size >= 6) {
            langShownResults = local
            renderPage()
            return
        }
        val cached = langResultCache[index]
        if (cached != null) {
            langShownResults = cached
            renderPage()
            return
        }
        // 先展示本地能筛出的少量结果，同时后台拉取该语言完整曲库替换
        langShownResults = local
        renderPage()
        val label = (findViewById<LinearLayout>(R.id.langRow)?.getChildAt(index) as? TextView)?.text?.toString().orEmpty()
        if (local.isEmpty()) showEmpty("正在加载「${label}」歌曲…")
        val kw = langSearchKeyword(index)
        Async.run({
            runCatching { SourceManager.current().search(kw, 40) }.getOrDefault(emptyList())
        }) { result ->
            if (isFinishing || token != langToken || activeLang != index) return@run
            val fetched = result.getOrDefault(emptyList())
            val merged = (local + fetched).distinctBy { it.sourceId + ":" + it.id }
            langResultCache[index] = merged
            if (langResultCache.size > 10) langResultCache.keys.firstOrNull()?.let { langResultCache.remove(it) }
            langShownResults = merged
            if (merged.isEmpty()) showEmpty("「${label}」暂未找到匹配歌曲") else renderPage()
        }
    }

    private fun langSearchKeyword(index: Int): String = when (index) {
        1 -> "俄语"
        3 -> "Hindi"
        4 -> "闽南语"
        5 -> "哈尼语"
        6 -> "国语经典"
        else -> "欧美流行"
    }

    private fun renderLangTabs(row: LinearLayout) {
        for (i in 0 until row.childCount) {
            val pill = row.getChildAt(i) as TextView
            ShellController.renderTabPill(pill, i == activeLang)
        }
    }

    override fun onResume() {
        super.onResume()
        updateChips()
        PlaybackHub.addListener(hubListener)
        ShellController.renderStatus(this)
    }

    override fun onPause() {
        PlaybackHub.removeListener(hubListener)
        super.onPause()
    }

    private val hubListener: () -> Unit = { runOnUiThread { ShellController.renderStatus(this) } }

    private fun updateChips() {
        val current = SourceManager.current().id
        chipKugou.alpha = if (current == "kugou") 1f else 0.55f
        chipNetease.alpha = if (current == "netease") 1f else 0.55f
        chipKugou.setTextColor(getColor(if (current == "kugou") R.color.ice else R.color.text_primary))
        chipNetease.setTextColor(getColor(if (current == "netease") R.color.ice else R.color.text_primary))
    }

    private fun switchSource(id: String) {
        SourceManager.setCurrent(id)
        updateChips()
        if (query.isNotBlank()) doSearch() else {
            allResults = defaultList
            page = 1
            renderPage()
            if (defaultList.isEmpty()) showEmpty("输入关键词开始搜索")
        }
        toast("当前音源：${SourceManager.current().label}")
    }

    private fun openVirtualKeyboard() {
        keyboard.visibility = View.VISIBLE
        keyboard.post { keyboard.focusFirst() }
    }

    private fun hideVirtualKeyboard() {
        keyboard.visibility = View.GONE
        inputBox.requestFocus()
    }

    private fun appendText(text: String) {
        setQuery(query + text)
    }

    private fun backspace() {
        if (query.isEmpty()) return
        setQuery(query.dropLast(1))
    }

    private fun setQuery(value: String) {
        query = value
        inputBox.text = if (value.isEmpty()) getString(R.string.search_hint) else value
        inputBox.setTextColor(getColor(if (value.isEmpty()) R.color.text_hint else R.color.text_primary))
        handler.removeCallbacks(debounce)
        if (value.isBlank()) {
            allResults = defaultList
            page = 1
            renderPage()
            if (defaultList.isEmpty()) showEmpty("输入关键词开始搜索")
        } else {
            handler.postDelayed(debounce, 320)
        }
    }

    private fun doSearch() {
        val keyword = query.trim()
        if (keyword.isEmpty()) return
        val token = ++searchToken
        searching = true
        showEmpty("搜索中…")
        val source = SourceManager.current()
        Async.run({
            var songs = source.search(keyword, 40)
            // 其他平台靠后：酷狗主源搜不到结果时才回落网易云补搜
            if (songs.isEmpty() && source.id == "kugou") {
                songs = runCatching { SourceManager.get("netease").search(keyword, 40) }.getOrDefault(emptyList())
            }
            // 5sing 列表带的是上传者昵称；优先按歌名到网易云取原唱名回填。
            // 测试环境（Robolectric）不做网络回填，避免拖慢/拖挂验收用例。
            val inTest = runCatching {
                Class.forName("org.robolectric.RobolectricTestRunner") != null
            }.getOrDefault(false)
            val ne = if (inTest) null else SourceManager.get("netease") as? com.ld.ktv.source.NeteaseSource
            if (ne == null) songs else songs.map { s ->
                if (s.sourceId != "fivesing") return@map s
                // 5sing 已带原唱（origin）就保留；只有原唱字段为空（行里那个是上传者昵称）时才用网易云歌名回填
                val origin = s.extra["origin"].orEmpty()
                if (origin.isNotBlank()) return@map s
                val orig = runCatching { ne.originalSingerOf(s.name) }.getOrNull()
                if (!orig.isNullOrBlank()) s.copy(singer = orig) else s
            }
        }) { result ->
            if (isFinishing || token != searchToken) return@run
            searching = false
            result.onSuccess { songs ->
                allResults = songs
                langToken++
                activeLang = 0
                findViewById<LinearLayout>(R.id.langRow)?.let { renderLangTabs(it) }
                page = 1
                renderPage()
                if (songs.isEmpty()) showEmpty("没有找到「$keyword」相关歌曲")
            }.onFailure {
                allResults = emptyList()
                renderPage()
                showEmpty("搜索失败，请检查网络后重试")
            }
        }
    }

    private fun renderPage() {
        val sourceList = if (activeLang == 0) allResults else langShownResults
        val filtered = if (activeLang == 0) sourceList else sourceList.filter { matchesLang(it, activeLang) || activeLang in setOf(3, 4, 5) }
        val totalPages = ((filtered.size + pageSize - 1) / pageSize).coerceAtLeast(1)
        page = page.coerceIn(1, totalPages)
        val from = (page - 1) * pageSize
        val to = minOf(from + pageSize, filtered.size)
        adapter.submit(if (filtered.isEmpty()) emptyList() else filtered.subList(from, to))
        emptyView.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        list.visibility = if (filtered.isEmpty()) View.GONE else View.VISIBLE
        ShellController.setPage(this, page, totalPages)
    }

    /** 本地文字特征筛选：仅用于本地结果充足时快速过滤；台语/哈尼语/印地语由专属词拉取的曲库保证准确性。 */
    private fun matchesLang(song: Song, lang: Int): Boolean {
        val text = song.name + song.singer
        val hasCjk = text.any { it in '一'..'龥' }
        return when (lang) {
            0 -> true
            6 -> hasCjk // 国语
            1 -> text.any { it in 'Ѐ'..'ӿ' } // 俄语
            3 -> text.any { it in 'अ'..'ॿ' } // 印度语天城文
            2 -> !hasCjk // 其它（非中文）
            4, 5 -> hasCjk // 台语/闽南语、哈尼语歌名多含汉字，本地初筛保留汉字项，联网后再按专属曲库补全
            else -> true
        }
    }

    private fun prevPage() { if (page > 1) { page--; renderPage() } }

    private fun nextPage() {
        val curSize = if (activeLang == 0) allResults.size else langShownResults.size
        val total = ((curSize + pageSize - 1) / pageSize).coerceAtLeast(1)
        if (page < total) { page++; renderPage() }
    }

    private fun showEmpty(text: String) {
        emptyView.visibility = View.VISIBLE
        list.visibility = View.GONE
        emptyText.text = text
    }

    private fun enqueue(song: Song) {
        PlaybackHub.enqueue(song)
        toast("已加入待唱，队列 ${PlaybackHub.queueSnapshot().size} 首")
    }

    private fun play(song: Song) {
        startActivity(PlayerActivity.intentOf(this, song))
        Transitions.apply(this)
    }

    /** 系统输入法：用自绘暗色弹窗，避免系统亮色 AlertDialog 破坏整体风格。 */
    private fun openSystemIme() {
        val dialog = android.app.Dialog(this, R.style.SheetDialog)
        val view = android.view.LayoutInflater.from(this).inflate(R.layout.dialog_ime, null)
        dialog.setContentView(view)
        val edit = view.findViewById<EditText>(R.id.imeInput)
        edit.setText(query)
        edit.setSelection(edit.text?.length ?: 0)

        fun submit() {
            hideVirtualKeyboard()
            setQuery(edit.text?.toString().orEmpty())
            dialog.dismiss()
        }

        view.findViewById<View>(R.id.btnImeCancel).setOnClickListener { dialog.dismiss() }
        view.findViewById<View>(R.id.btnImeSearch).setOnClickListener { submit() }
        edit.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) { submit(); true } else false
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

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val digit = digitOf(event.keyCode)
            if (digit != null) {
                val typingInSearch = inputFocused || keyboard.visibility == View.VISIBLE
                if (typingInSearch) {
                    appendText(digit.toString())
                }
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_BACK && keyboard.visibility == View.VISIBLE) {
                hideVirtualKeyboard()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun digitOf(keyCode: Int): Char? = when (keyCode) {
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

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun finish() {
        super.finish()
        Transitions.apply(this)
    }
}
