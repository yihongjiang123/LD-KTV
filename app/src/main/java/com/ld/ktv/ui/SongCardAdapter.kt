package com.ld.ktv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.ld.ktv.R
import com.ld.ktv.data.Song

/** 首页横向卡片列表（最近演唱 / 收藏）。 */
class SongCardAdapter(
    private val onClick: (Song) -> Unit
) : RecyclerView.Adapter<SongCardAdapter.Holder>() {

    private val items = mutableListOf<Song>()

    fun submit(list: List<Song>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_song_card, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val title: TextView = view.findViewById(R.id.tvTitle)
        private val singer: TextView = view.findViewById(R.id.tvSinger)

        fun bind(song: Song) {
            title.text = song.name
            singer.text = song.singer
            itemView.setOnClickListener { onClick(song) }
        }
    }
}
