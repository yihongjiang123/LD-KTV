package com.ld.ktv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.ld.ktv.R
import com.ld.ktv.data.Song
import com.ld.ktv.data.SongStore

/**
 * 点歌 / 列表页的编号列表：歌号大字 + 歌名 + 歌手。
 * 每行右侧有收藏按钮，方向键右键进入，左键回到行。
 */
class SongRowAdapter(
    private val showFavorite: Boolean = true,
    private val onPlay: (Song) -> Unit,
    private val onFavoriteChanged: (Song, Boolean) -> Unit = { _, _ -> },
    private val onEnqueue: (Song) -> Unit = {}
) : RecyclerView.Adapter<SongRowAdapter.Holder>() {

    private val items = mutableListOf<Song>()

    fun submit(list: List<Song>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    fun songAt(position: Int): Song? = items.getOrNull(position)

    fun count(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_song_row, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position], position)
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val title: TextView = view.findViewById(R.id.tvTitle)
        private val singer: TextView = view.findViewById(R.id.tvSinger)
        private val fav: TextView = view.findViewById(R.id.btnFav)
        private val queue: TextView = view.findViewById(R.id.btnQueue)

        fun bind(song: Song, position: Int) {
            title.text = song.name
            singer.text = song.singer
            fav.visibility = if (showFavorite) View.VISIBLE else View.GONE
            val favored = SongStore.isFavorite(song)
            fav.text = if (favored) "已收藏" else "收藏"
            fav.setTextColor(
                if (favored) itemView.context.getColor(R.color.ice)
                else itemView.context.getColor(R.color.text_primary)
            )

            queue.visibility = if (showFavorite) View.VISIBLE else View.GONE
            queue.setOnClickListener { onEnqueue(song) }
            queue.setOnKeyListener { _, keyCode, event ->
                if (event.action == android.view.KeyEvent.ACTION_DOWN &&
                    keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT
                ) {
                    fav.requestFocus()
                    true
                } else false
            }

            itemView.setOnClickListener { onPlay(song) }
            itemView.setOnKeyListener { _, keyCode, event ->
                if (event.action == android.view.KeyEvent.ACTION_DOWN &&
                    (keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT) && showFavorite
                ) {
                    queue.requestFocus()
                    true
                } else false
            }
            if (showFavorite) {
                fav.setOnClickListener {
                    val nowFav = SongStore.toggleFavorite(song)
                    fav.text = if (nowFav) "已收藏" else "收藏"
                    fav.setTextColor(
                        if (nowFav) itemView.context.getColor(R.color.ice)
                        else itemView.context.getColor(R.color.text_primary)
                    )
                    onFavoriteChanged(song, nowFav)
                }
                fav.setOnKeyListener { _, keyCode, event ->
                    if (event.action == android.view.KeyEvent.ACTION_DOWN &&
                        keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT
                    ) {
                        itemView.requestFocus()
                        true
                    } else false
                }
            }
        }
    }
}
