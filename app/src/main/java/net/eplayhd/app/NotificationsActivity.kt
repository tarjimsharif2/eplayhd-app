package net.eplayhd.app

import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Push-notification inbox: every FCM message the app received, newest first.
    Tapping one opens its match/page inside the app. Until Firebase is set
    up and pushes are sent from the admin panel, this list stays empty. */
class NotificationsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Notifications"
        PushService.markRead(this)

        val pad = (16 * resources.displayMetrics.density).toInt()
        val items = PushService.loadInbox(this)
        val fmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())

        val empty = TextView(this).apply {
            text = "No notifications yet.\nLive match alerts sent from ePlayHD will appear here."
            setPadding(pad, pad, pad, pad)
            visibility = if (items.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
        }

        val labels = items.map { p ->
            "${p.title}\n${p.body}\n${fmt.format(Date(p.time))}"
        }
        val list = ListView(this).apply {
            adapter = ArrayAdapter(
                this@NotificationsActivity,
                android.R.layout.simple_list_item_1,
                labels
            )
            setOnItemClickListener { _, _, position, _ ->
                val push = items[position]
                val url = push.url.takeIf { it.startsWith("https://eplayhd.net") }
                    ?: MainActivity.HOME_URL
                startActivity(Intent(this@NotificationsActivity, MainActivity::class.java).apply {
                    putExtra(MainActivity.EXTRA_URL, url)
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                })
                finish()
            }
        }

        val clearButton = Button(this).apply {
            text = "Clear all"
            setOnClickListener {
                PushService.clearInbox(this@NotificationsActivity)
                Toast.makeText(this@NotificationsActivity, "Notifications cleared", Toast.LENGTH_SHORT).show()
                finish()
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(
                clearButton,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            addView(empty)
            addView(
                list,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0, 1f
                )
            )
        }
        setContentView(root)
    }
}
