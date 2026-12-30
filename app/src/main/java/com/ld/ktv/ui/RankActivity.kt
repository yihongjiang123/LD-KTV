package com.ld.ktv.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.ld.ktv.R
import com.ld.ktv.data.Song
import com.ld.ktv.net.Async
import com.ld.ktv.play.PlaybackHub
import com.ld.ktv.source.Chart
import com.ld.ktv.source.SourceManager
import com.ld.ktv.util.Transitions
import com.ld.ktv.util.toast

/** 排行榜：左侧榜单分类网格，右侧编号歌曲排行。 */
class RankActivity : BaseActivity() {

    private val pageSize = 12
    private var charts = emptyList<Chart>()
    private var songs = emptyList<Song>()
    private var selectedChartId: String? = null
    private var page = 1

    private lateinit var chartGrid: RecyclerView
    private lateinit var chartAdapter: ChartAdapter
    private var chartToken = 0
    private lateinit var songList: RecyclerView
    private lateinit var leftEmpty: View
    private lateinit var rightEmpty: View
    private lateinit var rightEmptyText: TextView
    private lateinit var songAdapter: SongRowAdapter

    private val hubListener: () -> Unit = { runOnUiThread { ShellController.renderStatus(this) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.shell_subpage)
        ShellController.attach(this, getString(R.string.rank))

        val leftBody = findViewById<FrameLayout>(R.id.shellLeftBody)
        val rightContent = findViewById<FrameLayout>(R.id.shellContent)
        LayoutInflater.from(this).inflate(R.layout.content_grid, leftBody, true)
        LayoutInflater.from(this).inflate(R.layout.content_list, rightContent, true)

        chartGrid = leftBody.findViewById(R.id.grid)
        songList = rightContent.findViewById(R.id.list)
        leftEmpty = leftBody.findViewById(R.id.emptyState)
        rightEmpty = rightContent.findViewById(R.id.emptyState)
        rightEmptyText = rightContent.findViewById(R.id.emptyText)

        com.ld.ktv.util.Grids.apply(this, chartGrid, 3, 110)
        songList.layoutManager = LinearLayoutManager(this)
        songAdapter = SongRowAdapter(
            onPlay = { play(it) },
            onEnqueue = { enqueue(it) }
        )
        songList.adapter = songAdapter

        loadCharts()
    }

    private fun loadCharts() {
        val source = SourceManager.get("netease")
        Async.run({ source.charts() }) { result ->
            if (isFinishing) return@run
            result.onSuccess { list ->
                charts = list
                chartAdapter = ChartAdapter(charts) { chart -> selectChart(chart) }
                chartGrid.adapter = chartAdapter
                leftEmpty.visibility = if (charts.isEmpty()) View.VISIBLE else View.GONE
                if (charts.isNotEmpty()) selectChart(charts.first())
                chartGrid.post { if (!isFinishing && charts.isNotEmpty()) chartGrid.getChildAt(0)?.requestFocus() }
            }.onFailure {
                leftEmpty.visibility = View.VISIBLE
                rightEmptyText.text = "榜单加载失败，请检查网络"
            }
        }
    }

    private fun selectChart(chart: Chart) {
        selectedChartId = chart.id
        if (::chartAdapter.isInitialized) chartAdapter.selectedId = chart.id
        page = 1
        val token = ++chartToken
        rightEmpty.visibility = View.GONE
        val source = SourceManager.get("netease")
        Async.run({ source.chartSongs(chart.id) }) { result ->
            if (isFinishing || token != chartToken || selectedChartId != chart.id) return@run
            result.onSuccess { list ->
                songs = list
                renderPage()
            }.onFailure {
                songs = emptyList()
                renderPage()
                rightEmptyText.text = "歌曲加载失败，请检查网络"
            }
        }
    }

    private fun renderPage() {
        val totalPages = ((songs.size + pageSize - 1) / pageSize).coerceAtLeast(1)
        page = page.coerceIn(1, totalPages)
        val from = (page - 1) * pageSize
        val to = minOf(from + pageSize, songs.size)
        songAdapter.submit(if (songs.isEmpty()) emptyList() else songs.subList(from, to))
        rightEmpty.visibility = if (songs.isEmpty()) View.VISIBLE else View.GONE
        songList.visibility = if (songs.isEmpty()) View.GONE else View.VISIBLE
        ShellController.setPage(this, page, totalPages)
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

    /** 左侧榜单网格。 */
    private class ChartAdapter(
        private val items: List<Chart>,
        private val onClick: (Chart) -> Unit
    ) : RecyclerView.Adapter<ChartAdapter.Holder>() {

        var selectedId: String? = null
            set(value) {
                field = value
                notifyDataSetChanged()
            }

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_chart, parent, false)
            return Holder(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            private val name: TextView = view.findViewById(R.id.tvChartName)
            fun bind(chart: Chart) {
                name.text = chart.name
                itemView.isSelected = (chart.id == selectedId)
                itemView.isFocusable = true
                itemView.isFocusableInTouchMode = true
                itemView.setOnClickListener { onClick(chart) }
            }
        }
    }
}
