package net.eplayhd.app

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** Push-notification inbox: every FCM message the app received, newest first.
    Tapping one opens its match/page inside the app. Until Firebase is set
    up and pushes are sent from the admin panel, this list stays empty.
    Data source, storage and tap/clear behavior are unchanged from the
    original inbox; only the presentation is redesigned (Stitch tokens,
    cards, staggered entrance, pulsing empty-state bell). */
class NotificationsActivity : AppCompatActivity() {

    private var bellPulse: ObjectAnimator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Notifications"
        PushService.markRead(this)

        val density = resources.displayMetrics.density
        // TV Mode: every code-built size below is multiplied by this
        // factor (1.0 on the phone path, so phone sizes are unchanged).
        val tvScale = TvMode.scale(this)
        val pad = (16 * density * tvScale).toInt()
        val items = PushService.loadInbox(this)
        val textColor = ContextCompat.getColor(this, R.color.text_primary)
        val mutedColor = ContextCompat.getColor(this, R.color.text_secondary)

        // Header row: bell tile, title, styled CLEAR ALL.
        val headerIcon = FrameLayout(this).apply {
            background = ContextCompat.getDrawable(context, R.drawable.bg_logo_tile)
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_bell)
                    setColorFilter(ContextCompat.getColor(context, R.color.white))
                },
                FrameLayout.LayoutParams((24 * density * tvScale).toInt(), (24 * density * tvScale).toInt()).apply {
                    gravity = Gravity.CENTER
                }
            )
        }
        val titleColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                TextView(context).apply {
                    text = "Notifications"
                    setTextColor(textColor)
                    textSize = 20f
                    typeface = Typeface.DEFAULT_BOLD
                }
            )
            addView(
                TextView(context).apply {
                    text = "Live match alerts from ePlayHD"
                    setTextColor(mutedColor)
                    textSize = 12f
                }
            )
        }
        val clearButton = Button(this).apply {
            text = "Clear all"
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(context, R.color.on_primary))
            background = ContextCompat.getDrawable(context, R.drawable.bg_hd_chip)
            setPadding((14 * density * tvScale).toInt(), 0, (14 * density * tvScale).toInt(), 0)
            minimumHeight = 0
            minHeight = 0
            setOnClickListener {
                PushService.clearInbox(this@NotificationsActivity)
                Toast.makeText(this@NotificationsActivity, "Notifications cleared", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, (20 * density * tvScale).toInt(), pad, (12 * density * tvScale).toInt())
            addView(headerIcon, LinearLayout.LayoutParams((44 * density * tvScale).toInt(), (44 * density * tvScale).toInt()))
            addView(
                titleColumn,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (12 * density * tvScale).toInt()
                }
            )
            addView(
                clearButton,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    (36 * density * tvScale).toInt()
                )
            )
        }
        header.alpha = 0f
        header.animate().alpha(1f).setDuration(250).start()

        // Empty state: pulsing bell in a circle tile, title, explainer.
        val emptyBell = FrameLayout(this).apply {
            background = ContextCompat.getDrawable(context, R.drawable.bg_circle_outline)
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_bell)
                    setColorFilter(ContextCompat.getColor(context, R.color.white))
                },
                FrameLayout.LayoutParams((36 * density * tvScale).toInt(), (36 * density * tvScale).toInt()).apply {
                    gravity = Gravity.CENTER
                }
            )
        }
        val empty = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad, 0, pad, 0)
            addView(emptyBell, LinearLayout.LayoutParams((72 * density * tvScale).toInt(), (72 * density * tvScale).toInt()))
            addView(
                TextView(context).apply {
                    text = "No notifications yet."
                    setTextColor(textColor)
                    textSize = 17f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (16 * density * tvScale).toInt() }
            )
            addView(
                TextView(context).apply {
                    text = "Live match alerts sent from ePlayHD will appear here."
                    setTextColor(mutedColor)
                    textSize = 13f
                    gravity = Gravity.CENTER
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (6 * density * tvScale).toInt()
                    marginStart = (32 * density * tvScale).toInt()
                    marginEnd = (32 * density * tvScale).toInt()
                }
            )
        }

        val list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@NotificationsActivity)
            clipToPadding = false
            setPadding(0, (8 * density * tvScale).toInt(), 0, pad)
            adapter = NotificationsAdapter(items) { push ->
                val url = push.url.takeIf { it.startsWith("https://eplayhd.net") }
                    ?: MainActivity.HOME_URL
                startActivity(Intent(this@NotificationsActivity, MainActivity::class.java).apply {
                    putExtra(MainActivity.EXTRA_URL, url)
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                })
                finish()
            }
        }

        val isEmpty = items.isEmpty()
        empty.visibility = if (isEmpty) View.VISIBLE else View.GONE
        list.visibility = if (isEmpty) View.GONE else View.VISIBLE
        if (isEmpty) {
            empty.alpha = 0f
            empty.animate().alpha(1f).setDuration(300).setStartDelay(100).start()
            bellPulse = ObjectAnimator.ofPropertyValuesHolder(
                emptyBell,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.08f, 1f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.08f, 1f)
            ).apply {
                duration = 1400
                repeatCount = ObjectAnimator.INFINITE
                start()
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.background))
            addView(
                header,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            addView(
                empty,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0, 1f
                )
            )
            addView(
                list,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0, 1f
                )
            )
        }
        // TV Mode: scale every code-built text size on this screen.
        TvMode.applyTextSizes(root, TvMode.isEnabled(this))
        setContentView(root)
    }

    override fun onDestroy() {
        bellPulse?.cancel()
        bellPulse = null
        super.onDestroy()
    }
}
