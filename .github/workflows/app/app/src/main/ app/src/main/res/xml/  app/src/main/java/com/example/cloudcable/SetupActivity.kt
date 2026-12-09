package com.example.cloudcable

import android.app.Activity
import android.content.ContentValues
import android.media.tv.TvContract
import android.media.tv.TvInputInfo
import android.os.Bundle
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class SetupActivity : Activity() {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    data class CatalogEntry(
        val id: String,
        val name: String,
        val type: String,
        val genres: List<String>
    )

    private val loadedCatalogs = mutableListOf<CatalogEntry>()
    private val checkBoxes = mutableListOf<Pair<CatalogEntry, CheckBox>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val inputId = intent.getStringExtra(TvInputInfo.EXTRA_INPUT_ID)
        if (inputId == null) {
            Toast.makeText(this, "Open from Blue Live Channels -> Set up your sources", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val prefs = getSharedPreferences("bridge_prefs", MODE_PRIVATE)
        val savedUrl = prefs.getString("bridge_url", "http://127.0.0.1:8080") ?: "http://127.0.0.1:8080"

        val titleView = TextView(this).apply {
            text = "Universal CloudStream -> Cable TV Setup"
            textSize = 20f
        }
        val urlInput = EditText(this).apply {
            setText(savedUrl)
            isSingleLine = true
        }
        val loadBtn = Button(this).apply {
            text = "1. Load All Enabled Plugins from Bridge"
        }
        val liveOnlyCheck = CheckBox(this).apply {
            text = "Prioritize Live / TV catalogs (uncheck to include VOD catalogs too)"
            isChecked = true
        }
        val statusText = TextView(this).apply {
            text = "Make sure CNCVerse-Bridge Server is started first."
            textSize = 14f
        }
        val catalogContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val syncBtn = Button(this).apply {
            text = "2. Sync Selected Plugins to TV Guide"
            isEnabled = false
        }

        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(60, 40, 60, 40)
            addView(titleView)
            addView(urlInput)
            addView(liveOnlyCheck)
            addView(loadBtn)
            addView(statusText)
            addView(catalogContainer)
            addView(syncBtn)
        }

        setContentView(ScrollView(this).apply { addView(rootLayout) })
        loadBtn.requestFocus()

        loadBtn.setOnClickListener {
            val base = urlInput.text.toString().trim().removeSuffix("/")
            prefs.edit().putString("bridge_url", base).apply()
            loadBtn.isEnabled = false
            statusText.text = "Fetching plugins from $base/manifest.json ..."
            catalogContainer.removeAllViews()
            checkBoxes.clear()
            loadedCatalogs.clear()

            Thread {
                try {
                    val manifest = fetchJson("$base/manifest.json")
                    val arr = manifest.optJSONArray("catalogs")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val cat = arr.getJSONObject(i)
                            val catId = cat.optString("id")
                            val catName = cat.optString("name", catId)
                            val catType = cat.optString("type", "tv")

                            val genreList = mutableListOf<String>()
                            val extras = cat.optJSONArray("extra")
                            if (extras != null) {
                                for (e in 0 until extras.length()) {
                                    val ex = extras.getJSONObject(e)
                                    if (ex.optString("name") == "genre") {
                                        val opts = ex.optJSONArray("options") ?: continue
                                        for (g in 0 until opts.length()) {
                                            genreList.add(opts.getString(g))
                                        }
                                    }
                                }
                            }
                            loadedCatalogs.add(CatalogEntry(catId, catName, catType, genreList))
                        }
                    }

                    runOnUiThread {
                        loadBtn.isEnabled = true
                        if (loadedCatalogs.isEmpty()) {
                            statusText.text = "No catalogs found! Enable plugins inside CNCVerse-Bridge first."
                        } else {
                            statusText.text = "Found ${loadedCatalogs.size} plugin catalogs. Select which ones to import:"
                            for (entry in loadedCatalogs) {
                                val isLikelyLive = entry.type.equals("tv", true) ||
                                    entry.type.equals("channel", true) ||
                                    entry.name.contains("live", true) ||
                                    entry.name.contains("tv", true) ||
                                    entry.name.contains("iptv", true) ||
                                    entry.name.contains("sport", true) ||
                                    entry.name.contains("cric", true)

                                val cb = CheckBox(this).apply {
                                    text = "${entry.name}  [type: ${entry.type}, categories: ${entry.genres.size}]"
                                    isChecked = if (liveOnlyCheck.isChecked) isLikelyLive else true
                                }
                                catalogContainer.addView(cb)
                                checkBoxes.add(entry to cb)
                            }
                            // If filter left everything unchecked, check all by default so user isn't stuck
                            if (checkBoxes.none { it.second.isChecked }) {
                                checkBoxes.forEach { it.second.isChecked = true }
                            }
                            syncBtn.isEnabled = true
                            syncBtn.requestFocus()
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        loadBtn.isEnabled = true
                        statusText.text = "Connection error: ${e.message}"
                    }
                }
            }.start()
        }

        syncBtn.setOnClickListener {
            val base = urlInput.text.toString().trim().removeSuffix("/")
            val selected = checkBoxes.filter { it.second.isChecked }.map { it.first }
            if (selected.isEmpty()) {
                Toast.makeText(this, "Select at least one plugin!", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            syncBtn.isEnabled = false
            loadBtn.isEnabled = false
            statusText.text = "Syncing channels from ${selected.size} catalogs..."

            Thread {
                try {
                    val total = syncSelectedCatalogs(inputId, base, selected) { progressMsg ->
                        runOnUiThread { statusText.text = progressMsg }
                    }
                    runOnUiThread {
                        Toast.makeText(this, "Added $total channels to Live Channels!", Toast.LENGTH_LONG).show()
                        setResult(RESULT_OK)
                        finish()
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        syncBtn.isEnabled = true
                        loadBtn.isEnabled = true
                        statusText.text = "Sync failed: ${e.message}"
                    }
                }
            }.start()
        }
    }

    private fun fetchJson(url: String): JSONObject {
        val req = Request.Builder().url(url).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw Exception("HTTP ${resp.code}")
            return JSONObject(resp.body?.string() ?: "{}")
        }
    }

    private fun syncSelectedCatalogs(
        inputId: String,
        bridgeBase: String,
        selected: List<CatalogEntry>,
        onProgress: (String) -> Unit
    ): Int {
        contentResolver.delete(TvContract.buildChannelsUriForInput(inputId), null, null)

        var chNumber = 101
        var addedCount = 0
        val seenIds = mutableSetOf<String>()

        for ((index, cat) in selected.withIndex()) {
            onProgress("Scanning (${index + 1}/${selected.size}): ${cat.name} ...")

            val endpoints = mutableListOf("$bridgeBase/catalog/${cat.type}/${cat.id}.json")
            for (genre in cat.genres) {
                val enc = URLEncoder.encode(genre, "UTF-8").replace("+", "%20")
                endpoints.add("$bridgeBase/catalog/${cat.type}/${cat.id}/genre=$enc.json")
            }

            for (url in endpoints) {
                val metas = try { fetchJson(url).optJSONArray("metas") } catch (_: Exception) { null } ?: continue
                for (m in 0 until metas.length()) {
                    val item = metas.getJSONObject(m)
                    val itemId = item.optString("id")
                    if (itemId.isEmpty() || !seenIds.add(itemId)) continue

val itemType = item.optString("type", cat.type)
val rawTitle = item.optString("name", "Channel $chNumber")
val displayTitle = "[${cat.name}] $rawTitle"
val encId = URLEncoder.encode(itemId, "UTF-8").replace("+", "%20")
val streamApiUrl = "$bridgeBase/stream/$itemType/$encId.json"
val values = ContentValues().apply {
put(TvContract.Channels.COLUMN_INPUT_ID, inputId)
put(TvContract.Channels.COLUMN_DISPLAY_NUMBER, (chNumber++).toString())
put(TvContract.Channels.COLUMN_DISPLAY_NAME, displayTitle)
put(TvContract.Channels.COLUMN_TYPE, TvContract.Channels.TYPE_OTHER)
put(TvContract.Channels.COLUMN_SERVICE_TYPE, TvContract.Channels.SERVICE_TYPE_AUDIO_VIDEO)
put(TvContract.Channels.COLUMN_INTERNAL_PROVIDER_DATA, streamApiUrl.toByteArray(Charsets.UTF_8))
}
contentResolver.insert(TvContract.Channels.CONTENT_URI, values)
addedCount++
}
}
}
return addedCount
}
}
