package com.example.cloudcable

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class PlayerActivity : Activity() {

    data class CableChannel(
        val number: Int,
        val name: String,
        val group: String,
        val streamApi: String
    )

    data class StreamCandidate(val url: String, val headers: Map<String, String>)

    private val okHttp = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView

    // Overlay Views (2-Column EPG-Free Drawer + Bottom Banner + Number Pad Display)
    private lateinit var drawerOverlay: LinearLayout
    private lateinit var groupListView: ListView
    private lateinit var channelListView: ListView
    private lateinit var infoBanner: TextView
    private lateinit var numPadView: TextView

    private val allChannels = mutableListOf<CableChannel>()
    private val groupNames = mutableListOf<String>()
    private var filteredChannels = listOf<CableChannel>()
    private var currentChannelIndex = 0
    private var selectedGroupIndex = 0

    @Volatile
    private var tuneToken = 0

    private var digitBuffer = ""
    private val hideBannerRunnable = Runnable { infoBanner.visibility = View.GONE }
    private val commitDigitsRunnable = Runnable {
        val targetNum = digitBuffer.toIntOrNull()
        digitBuffer = ""
        numPadView.visibility = View.GONE
        if (targetNum != null) {
            val idx = allChannels.indexOfFirst { it.number == targetNum }
            if (idx >= 0) {
                playChannelByGlobalIndex(idx)
            } else {
                Toast.makeText(this, "Channel $targetNum not found", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        // 1. Full-screen Video Surface
        playerView = PlayerView(this).apply {
            useController = false
            isFocusable = false
        }
        root.addView(
            playerView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // 2. Left 2-Column EPG-Free Channel Drawer (Categories on Col 1, Channels on Col 2)
        drawerOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#D910141C"))
            visibility = View.GONE
        }

        val leftCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 32, 12, 32)
            setBackgroundColor(Color.parseColor("#E6181E29"))
        }

        val syncTopBtn = Button(this).apply {
            text = "⚙ Sync Plugins"
            textSize = 14f
            setOnClickListener { showBridgeSyncDialog() }
        }
        leftCol.addView(syncTopBtn)

        groupListView = ListView(this).apply {
            choiceMode = ListView.CHOICE_MODE_SINGLE
            dividerHeight = 1
        }
        leftCol.addView(
            groupListView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        )

        channelListView = ListView(this).apply {
            setPadding(16, 32, 24, 32)
            dividerHeight = 1
        }

        drawerOverlay.addView(leftCol, LinearLayout.LayoutParams(340, LinearLayout.LayoutParams.MATCH_PARENT))
        drawerOverlay.addView(channelListView, LinearLayout.LayoutParams(520, LinearLayout.LayoutParams.MATCH_PARENT))

        root.addView(
            drawerOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.START
            )
        )

        // 3. Clean Bottom Channel Zapping Banner (Shows for 3.5s on channel flip)
        infoBanner = TextView(this).apply {
            setBackgroundColor(Color.parseColor("#CC10141C"))
            setTextColor(Color.WHITE)
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(48, 28, 48, 28)
            visibility = View.GONE
        }
        val bannerParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ).apply {
            setMargins(60, 0, 60, 48)
        }
        root.addView(infoBanner, bannerParams)

        // 4. Top-Right Remote Number Entry Box (e.g., typing 105)
        numPadView = TextView(this).apply {
            setBackgroundColor(Color.parseColor("#DD1E88E5"))
            setTextColor(Color.WHITE)
            textSize = 28f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(36, 18, 36, 18)
            visibility = View.GONE
        }
        val numParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply {
            setMargins(0, 48, 60, 0)
        }
        root.addView(numPadView, numParams)

        setContentView(root)
        wireDrawerEvents()

        loadCachedChannels()
        if (allChannels.isEmpty()) {
            showBridgeSyncDialog()
        } else {
            val prefs = getSharedPreferences("cable_player_prefs", MODE_PRIVATE)
            val lastIdx = prefs.getInt("last_channel_idx", 0).coerceIn(0, allChannels.lastIndex)
            refreshDrawerAdapters()
            playChannelByGlobalIndex(lastIdx)
        }
    }

    private fun wireDrawerEvents() {
        groupListView.setOnItemClickListener { _, _, position, _ ->
            selectedGroupIndex = position
            updateChannelColumn(groupNames[position])
            channelListView.requestFocus()
        }

        groupListView.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                selectedGroupIndex = position
                updateChannelColumn(groupNames[position])
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        })

        channelListView.setOnItemClickListener { _, _, position, _ ->
            val ch = filteredChannels.getOrNull(position) ?: return@setOnItemClickListener
            val globalIdx = allChannels.indexOfFirst { it.number == ch.number }
            if (globalIdx >= 0) {
                closeDrawer()
                playChannelByGlobalIndex(globalIdx)
            }
        }
    }

    private fun refreshDrawerAdapters() {
        groupNames.clear()
        groupNames.add("All Channels (${allChannels.size})")
        val distinctGroups = allChannels.map { it.group }.distinct()
        groupNames.addAll(distinctGroups)

        val groupAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_activated_1, groupNames)
        groupListView.adapter = groupAdapter
        selectedGroupIndex = 0
        updateChannelColumn(groupNames.first())
    }

    private fun updateChannelColumn(groupLabel: String) {
        filteredChannels = if (selectedGroupIndex == 0) {
            allChannels
        } else {
            allChannels.filter { it.group == groupLabel }
        }
        val labels = filteredChannels.map { "${it.number}   ${it.name}" }
        channelListView.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
    }

    private fun openDrawer() {
        if (allChannels.isEmpty()) {
            showBridgeSyncDialog()
            return
        }
        infoBanner.visibility = View.GONE
        drawerOverlay.visibility = View.VISIBLE

        val activeCh = allChannels.getOrNull(currentChannelIndex)
        val posInFiltered = if (activeCh != null) {
            filteredChannels.indexOfFirst { it.number == activeCh.number }.coerceAtLeast(0)
        } else 0

        channelListView.setSelection(posInFiltered)
        channelListView.requestFocus()
    }

    private fun closeDrawer() {
        drawerOverlay.visibility = View.GONE
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val code = event.keyCode

// When EPG-free drawer is open, Back closes it cleanly
if (drawerOverlay.visibility == View.VISIBLE) {
if (code == KeyEvent.KEYCODE_BACK) {
closeDrawer()
return true
}
return super.dispatchKeyEvent(event)
}
// When watching full-screen video:
when (code) {
KeyEvent.KEYCODE_DPAD_CENTER,
KeyEvent.KEYCODE_ENTER,
KeyEvent.KEYCODE_GUIDE -> {
openDrawer()
return true
}
KeyEvent.KEYCODE_MENU,
KeyEvent.KEYCODE_SETTINGS -> {
showBridgeSyncDialog()
return true
}
KeyEvent.KEYCODE_DPAD_UP,
KeyEvent.KEYCODE_CHANNEL_UP -> {
if (allChannels.isNotEmpty()) {
val next = (currentChannelIndex + 1) % allChannels.size
playChannelByGlobalIndex(next)
}
return true
}
KeyEvent.KEYCODE_DPAD_DOWN,
KeyEvent.KEYCODE_CHANNEL_DOWN -> {
if (allChannels.isNotEmpty()) {
val prev = if (currentChannelIndex - 1 < 0) allChannels.lastIndex else currentChannelIndex - 1
playChannelByGlobalIndex(prev)
}
return true
}
in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
val digit = code - KeyEvent.KEYCODE_0
handleDigitInput(digit)
return true
}
}
}
return super.dispatchKeyEvent(event)
}
private fun handleDigitInput(digit: Int) {
if (digitBuffer.length < 5) {
digitBuffer += digit.toString()
}
numPadView.text = "CH $digitBuffer"
numPadView.visibility = View.VISIBLE
mainHandler.removeCallbacks(commitDigitsRunnable)
mainHandler.postDelayed(commitDigitsRunnable, 1600)
}
private fun showInfoBanner(ch: CableChannel, status: String = "") {
val suffix = if (status.isNotEmpty()) "  •  $status" else ""
infoBanner.text = "${ch.number}   ${ch.name}\n[${ch.group}]$suffix"
infoBanner.visibility = View.VISIBLE
mainHandler.removeCallbacks(hideBannerRunnable)
mainHandler.postDelayed(hideBannerRunnable, 4000)
}
private fun playChannelByGlobalIndex(index: Int) {
val ch = allChannels.getOrNull(index) ?: return
currentChannelIndex = index
getSharedPreferences("cable_player_prefs", MODE_PRIVATE)
.edit().putInt("last_channel_idx", index).apply()
val myToken = ++tuneToken
player?.stop()
showInfoBanner(ch, "Tuning...")
Thread {
try {
val req = Request.Builder().url(ch.streamApi).build()
val json = okHttp.newCall(req).execute().use {
JSONObject(it.body?.string() ?: "{}")
}
if (myToken != tuneToken) return@Thread
val streams = json.optJSONArray("streams")
val candidates = mutableListOf()
if (streams != null) {
for (i in 0 until streams.length()) {
val s = streams.getJSONObject(i)
val url = s.optString("url").trim()
if (!url.startsWith("http")) continue
val headersMap = mutableMapOf<String, String>()
val reqHeaders = s.optJSONObject("behaviorHints")
?.optJSONObject("proxyHeaders")
?.optJSONObject("request")
?: s.optJSONObject("headers")
reqHeaders?.keys()?.forEach { k -> headersMap[k] = reqHeaders.getString(k) }
candidates.add(StreamCandidate(url, headersMap))
}
}
mainHandler.post {
if (myToken != tuneToken) return@post
if (candidates.isEmpty()) {
showInfoBanner(ch, "No active stream")
} else {
startExoCandidate(ch, candidates, 0, myToken)
}
}
} catch (e: Exception) {
mainHandler.post {
if (myToken == tuneToken) showInfoBanner(ch, "Bridge offline")
}
}
}.start()
}
private fun startExoCandidate(
ch: CableChannel,
candidates: List,
candIdx: Int,
token: Int
) {
if (token != tuneToken) return
val cand = candidates.getOrNull(candIdx) ?: run {
showInfoBanner(ch, "Stream unavailable")
return
}
player?.release()
val dsFactory = OkHttpDataSource.Factory(okHttp).setDefaultRequestProperties(cand.headers)
player = ExoPlayer.Builder(this)
.setMediaSourceFactory(DefaultMediaSourceFactory(dsFactory))
.build().apply {
playerView.player = this
addListener(object : Player.Listener {
override fun onPlaybackStateChanged(state: Int) {
if (state == Player.STATE_READY && token == tuneToken) {
showInfoBanner(ch, "LIVE")
}
}
override fun onPlayerError(error: PlaybackException) {
if (token == tuneToken) {
startExoCandidate(ch, candidates, candIdx + 1, token)
}
}
})
setMediaItem(MediaItem.fromUri(cand.url))
prepare()
playWhenReady = true
}
}
// Dialog to pick plugins & sync 10,000+ channels straight into fast local JSON cache
private fun showBridgeSyncDialog() {
val defaultLocal = "http:" + "//127.0.0.1:8080"
val prefs = getSharedPreferences("bridge_prefs", MODE_PRIVATE)
val savedUrl = prefs.getString("bridge_url", defaultLocal) ?: defaultLocal
val urlInput = EditText(this).apply {
setText(savedUrl)
isSingleLine = true
}
val fetchBtn = Button(this).apply { text = "1. Fetch Installed Plugins" }
val statusView = TextView(this).apply {
text = "Ensure CNCVerse-Bridge Server is running, then tap Fetch."
setPadding(0, 10, 0, 10)
}
val checkContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
val saveBtn = Button(this).apply {
text = "2. Save & Open Channel List"
isEnabled = false
}
val box = LinearLayout(this).apply {
orientation = LinearLayout.VERTICAL
setPadding(48, 36, 48, 36)
addView(urlInput)
addView(fetchBtn)
addView(statusView)
addView(checkContainer)
addView(saveBtn)
}
val dialog = AlertDialog.Builder(this)
.setTitle("Sync CloudStream Plugins (EPG-Free Mode)")
.setView(ScrollView(this).apply { addView(box) })
.create()
data class CatMeta(val id: String, val name: String, val type: String, val genres: List)
val foundCats = mutableListOf<Pair<CatMeta, CheckBox>>()
fetchBtn.setOnClickListener {
val base = urlInput.text.toString().trim().removeSuffix("/")
prefs.edit().putString("bridge_url", base).apply()
fetchBtn.isEnabled = false
statusView.text = "Reading $base/manifest.json ..."
checkContainer.removeAllViews()
foundCats.clear()
Thread {
try {
val req = Request.Builder().url("$base/manifest.json").build()
val manifest = okHttp.newCall(req).execute().use {
JSONObject(it.body?.string() ?: "{}")
}
val arr = manifest.optJSONArray("catalogs") ?: JSONArray()
val parsed = mutableListOf()
for (i in 0 until arr.length()) {
val c = arr.getJSONObject(i)
val id = c.optString("id")
val name = c.optString("name", id)
val type = c.optString("type", "tv")
val genres = mutableListOf()
val extras = c.optJSONArray("extra")
if (extras != null) {
for (e in 0 until extras.length()) {
val ex = extras.getJSONObject(e)
if (ex.optString("name") == "genre") {
val opts = ex.optJSONArray("options") ?: continue
for (g in 0 until opts.length()) genres.add(opts.getString(g))
}
}
}
if (id.isNotEmpty()) parsed.add(CatMeta(id, name, type, genres))
}
runOnUiThread {
fetchBtn.isEnabled = true
if (parsed.isEmpty()) {
statusView.text = "No plugins found! Enable plugins in CNCVerse-Bridge."
return@runOnUiThread
}
statusView.text = "Select plugins to load:"
val liveWords = listOf("tv", "live", "iptv", "sport", "cric", "tamil", "clown", "playz", "news")
for (cat in parsed) {
val preCheck = liveWords.any {
cat.name.contains(it, true) || cat.id.contains(it, true) || cat.type.equals("tv", true)
}
val cb = CheckBox(this).apply {
text = "${cat.name} (${cat.genres.size + 1} groups)"
isChecked = preCheck
}
checkContainer.addView(cb)
foundCats.add(cat to cb)
}
if (foundCats.none { it.second.isChecked }) {
foundCats.forEach { it.second.isChecked = true }
}
saveBtn.isEnabled = true
saveBtn.requestFocus()
}
} catch (e: Exception) {
runOnUiThread {
fetchBtn.isEnabled = true
statusView.text = "Error: ${e.message}"
}
}
}.start()
}
saveBtn.setOnClickListener {
val base = urlInput.text.toString().trim().removeSuffix("/")
val chosen = foundCats.filter { it.second.isChecked }.map { it.first }
if (chosen.isEmpty()) return@setOnClickListener
saveBtn.isEnabled = false
fetchBtn.isEnabled = false
Thread {
val synced = mutableListOf()
val seenIds = mutableSetOf()
var num = 101
for (cat in chosen) {
val endpoints = mutableListOf<Pair<String, String>>()
endpoints.add(cat.name to "$base/catalog/${cat.type}/${cat.id}.json")
for (g in cat.genres) {
val enc = URLEncoder.encode(g, "UTF-8").replace("+", "%20")
endpoints.add("${cat.name} • $g" to "$base/catalog/${cat.type}/${cat.id}/genre=$enc.json")
}
for ((groupTitle, url) in endpoints) {
runOnUiThread { statusView.text = "Loading $groupTitle (${synced.size} ch)..." }
val metas = try {
val r = Request.Builder().url(url).build()
okHttp.newCall(r).execute().use {
JSONObject(it.body?.string() ?: "{}").optJSONArray("metas")
}
} catch (_: Exception) { null } ?: continue
for (m in 0 until metas.length()) {
val item = metas.getJSONObject(m)
val itemId = item.optString("id")
if (itemId.isEmpty() || !seenIds.add(itemId)) continue
val itemType = item.optString("type", cat.type)
val chName = item.optString("name", "Channel $num")
val encId = URLEncoder.encode(itemId, "UTF-8").replace("+", "%20")
val streamApi = "$base/stream/$itemType/$encId.json"
synced.add(CableChannel(num++, chName, groupTitle, streamApi))
}
}
}
saveChannelsToCache(synced)
runOnUiThread {
allChannels.clear()
allChannels.addAll(synced)
refreshDrawerAdapters()
dialog.dismiss()
if (allChannels.isNotEmpty()) {
playChannelByGlobalIndex(0)
openDrawer()
} else {
Toast.makeText(this, "0 channels returned by selected plugins", Toast.LENGTH_LONG).show()
}
}
}.start()
}
dialog.show()
}
private fun cacheFile(): File = File(filesDir, "epg_free_channels.json")
private fun saveChannelsToCache(list: List) {
val arr = JSONArray()
for (ch in list) {
arr.put(JSONObject().apply {
put("n", ch.number)
put("t", ch.name)
put("g", ch.group)
put("u", ch.streamApi)
})
}
cacheFile().writeText(arr.toString(), Charsets.UTF_8)
}
private fun loadCachedChannels() {
allChannels.clear()
val f = cacheFile()
if (!f.exists()) return
try {
val arr = JSONArray(f.readText(Charsets.UTF_8))
for (i in 0 until arr.length()) {
val o = arr.getJSONObject(i)
allChannels.add(
CableChannel(
o.getInt("n"),
o.getString("t"),
o.getString("g"),
o.getString("u")
)
)
}
} catch (_: Exception) {}
}
override fun onStop() {
super.onStop()
tuneToken++
player?.release()
player = null
}
}
