package net.eplayhd.app

import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/** Network Stream form: stream URL + headers + DRM, played in [PlayerActivity]. */
class NetworkStreamActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Network Stream"

        val prefs = getSharedPreferences("eplayhd", MODE_PRIVATE)
        val pad = (16 * resources.displayMetrics.density).toInt()

        fun field(hint: String, key: String): EditText {
            return EditText(this).apply {
                this.hint = hint
                setText(prefs.getString(key, ""))
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = pad }
            }
        }

        val urlField = field("Stream Url", "ns_url")
        val cookieField = field("Cookie", "ns_cookie")
        val refererField = field("Referer", "ns_referer")
        val originField = field("Origin", "ns_origin")
        val drmField = field("Drm License", "ns_drm")

        val schemeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@NetworkStreamActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("Default", "ClearKey")
            )
            setSelection(if (prefs.getString("ns_scheme", "Default") == "ClearKey") 1 else 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = pad }
        }

        val playButton = Button(this).apply {
            text = "Play"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                val url = urlField.text.toString().trim()
                if (url.isBlank()) {
                    Toast.makeText(this@NetworkStreamActivity, "Enter a Stream Url", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val scheme = if (schemeSpinner.selectedItemPosition == 1) "clearkey" else "none"
                prefs.edit()
                    .putString("ns_url", url)
                    .putString("ns_cookie", cookieField.text.toString())
                    .putString("ns_referer", refererField.text.toString())
                    .putString("ns_origin", originField.text.toString())
                    .putString("ns_drm", drmField.text.toString())
                    .putString("ns_scheme", if (scheme == "clearkey") "ClearKey" else "Default")
                    .apply()
                startActivity(Intent(this@NetworkStreamActivity, PlayerActivity::class.java).apply {
                    putExtra(PlayerActivity.EXTRA_URL, url)
                    putExtra(PlayerActivity.EXTRA_COOKIE, cookieField.text.toString())
                    putExtra(PlayerActivity.EXTRA_REFERER, refererField.text.toString())
                    putExtra(PlayerActivity.EXTRA_ORIGIN, originField.text.toString())
                    putExtra(PlayerActivity.EXTRA_DRM_SCHEME, scheme)
                    putExtra(PlayerActivity.EXTRA_DRM_LICENSE, drmField.text.toString())
                })
            }
        }

        val note = TextView(this).apply {
            text = "Paste a stream link (HLS / DASH) with its Cookie, Referer and Origin if the source needs them. For DRM-protected streams choose ClearKey and paste the licence key (kid:key or the key-set JSON)."
            setPadding(0, 0, 0, pad)
        }

        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(note)
            addView(urlField)
            addView(cookieField)
            addView(refererField)
            addView(originField)
            addView(drmField)
            addView(schemeSpinner)
            addView(playButton)
        }
        setContentView(ScrollView(this).apply { addView(form) })
    }
}
