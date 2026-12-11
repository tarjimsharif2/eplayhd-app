package net.eplayhd.app

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Inbox cards for NotificationsActivity. Same items, same tap behavior
    as the old ListView; only the presentation is new: cards with a
    staggered fade-and-rise entrance, animated once per position so
    scrolling back never replays it. */
class NotificationsAdapter(
    private val items: List<PushService.Companion.SavedPush>,
    private val onClick: (PushService.Companion.SavedPush) -> Unit
) : RecyclerView.Adapter<NotificationsAdapter.Holder>() {

    private val fmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())
    private val animatedPositions = mutableSetOf<Int>()

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.itemNotificationTitle)
        val body: TextView = view.findViewById(R.id.itemNotificationBody)
        val time: TextView = view.findViewById(R.id.itemNotificationTime)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_notification, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val push = items[position]
        holder.title.text = push.title
        holder.body.text = push.body
        holder.body.visibility = if (push.body.isBlank()) View.GONE else View.VISIBLE
        holder.time.text = fmt.format(Date(push.time))
        holder.itemView.setOnClickListener { onClick(push) }
        // TV Mode: scaled text (12dp card radius) + orange focus ring.
        TvMode.applyTextSizes(holder.itemView, TvMode.isEnabled(holder.itemView.context))
        TvMode.applyFocusRing(holder.itemView, 12)

        if (animatedPositions.add(position)) {
            holder.itemView.alpha = 0f
            holder.itemView.translationY = 24f
            holder.itemView.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(300)
                .setStartDelay((minOf(position, 8) * 60).toLong())
                .start()
        } else {
            holder.itemView.alpha = 1f
            holder.itemView.translationY = 0f
        }
    }
}
