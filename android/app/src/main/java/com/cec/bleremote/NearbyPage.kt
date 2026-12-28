package com.cec.bleremote

/* NearbyPage.kt - repeaters (HearHam.com) and airport frequencies (OurAirports) around the phone, as a map and a list. */

import android.Manifest
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class NearbyPage(private val a: MainActivity) : Page {
    private class Spot(val name: String, val mhz: Double, val am: Boolean, val info: String, val km: Float, val lat: Double, val lon: Double, val off: Double = 0.0, val tone: Double? = null)
    private val u = a.u
    override val view: View
    private val list = u.col()
    private val note = u.text("", 12.5f, C.SUB)
    private val chips = ArrayList<android.widget.TextView>()
    private var filter = 0
    private var spots = listOf<Spot>()
    private var shown = listOf<Spot>()
    private val map = SlippyMap(a, u) { hits -> tapped(hits.mapNotNull { shown.getOrNull(it) }) }
    private var busy = false

    init {
        val root = u.col(14)
        root.addView(u.title("Nearby"))
        val r = u.row()
        listOf("All", "Repeaters", "Airports").forEachIndexed { i, s ->
            val c = u.chip(s, i == 0) { filter = i; chips.forEachIndexed { n, t -> u.setChip(t, n == i) }; render() }
            chips.add(c); r.addView(c, u.wlp())
        }
        root.addView(r, u.lp(bottom = 8))
        root.addView(u.button("Refresh", Ui.B.PRIMARY) { load(true) }, u.lp(bottom = 8))
        root.addView(note, u.lp(bottom = 8))
        map.visibility = View.GONE
        root.addView(map, u.lp(h = u.dp(300), bottom = 10))
        root.addView(list)
        root.addView(u.text("Repeaters from HearHam.com (user-contributed); airports from OurAirports; map from OpenStreetMap.", 11.5f, C.SUB))
        view = u.scroll(root)
    }

    override fun onShow() { if (spots.isEmpty()) load(false) }

    private fun get(name: String, url: String, fresh: Boolean): File {
        val f = File(a.filesDir, name)
        if (fresh || !f.exists()) {
            val tmp = File(a.filesDir, "$name.tmp")
            val c = URL(url).openConnection().apply { connectTimeout = 15000; readTimeout = 30000 }
            c.getInputStream().use { i -> tmp.outputStream().use { i.copyTo(it) } }
            tmp.renameTo(f)
        }
        return f
    }

    private fun csv(line: String): List<String> {
        val out = ArrayList<String>(); val s = StringBuilder(); var q = false
        for (ch in line) when {
            ch == '"' -> q = !q
            ch == ',' && !q -> { out.add(s.toString()); s.setLength(0) }
            else -> s.append(ch)
        }
        out.add(s.toString()); return out
    }

    private fun rows(f: File, each: ((String) -> String) -> Unit) = f.bufferedReader().useLines { lines ->
        var head = emptyMap<String, Int>()
        for (line in lines) {
            val v = csv(line)
            if (head.isEmpty()) head = v.withIndex().associate { it.value to it.index }
            else each { k -> head[k]?.let { v.getOrNull(it) } ?: "" }
        }
    }

    private fun load(fresh: Boolean) {
        if (busy) return
        if (a.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            a.requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 71)
            note.text = "Allow location, then tap Refresh."; return
        }
        val lm = a.getSystemService(LocationManager::class.java)
        val here = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .mapNotNull { try { lm.getLastKnownLocation(it) } catch (_: Exception) { null } }.maxByOrNull { it.time }
        if (here == null) { note.text = "No position yet. Open a map app once, then tap Refresh."; return }
        busy = true; note.text = "Loading (the first time takes a while)…"
        Thread {
            try {
                val out = ArrayList<Spot>()
                fun km(lat: Double, lon: Double): Float {
                    val d = FloatArray(1); Location.distanceBetween(here.latitude, here.longitude, lat, lon, d); return d[0] / 1000
                }
                val j = JSONArray(get("hearham.json", "https://hearham.com/api/repeaters/v1", fresh).readText())
                for (i in 0 until j.length()) {
                    val o = j.getJSONObject(i)
                    if (o.optInt("operational", 1) == 0 || !o.optString("mode").contains("FM", true)) continue
                    val d = km(o.optDouble("latitude"), o.optDouble("longitude"))
                    if (!(d <= 80)) continue
                    val off = o.optLong("offset") / 1e6
                    val tone = o.optString("encode").takeIf { it.isNotBlank() && it != "null" && it != "0" }
                    val info = listOfNotNull(tone?.let { "tone $it" }, if (off != 0.0) "%+.3f MHz".format(off) else null)
                    out.add(Spot(o.optString("callsign"), o.optLong("frequency") / 1e6, false, info.joinToString(" · "), d, o.optDouble("latitude"), o.optDouble("longitude"), off, tone?.toDoubleOrNull()?.takeIf { it in 60.0..260.0 }))
                }
                val base = "https://davidmegginson.github.io/ourairports-data/"
                val near = HashMap<String, Spot>()
                rows(get("airports.csv", base + "airports.csv", fresh)) { g ->
                    val lat = g("latitude_deg").toDoubleOrNull(); val lon = g("longitude_deg").toDoubleOrNull()
                    if (lat != null && lon != null && g("type") != "closed") km(lat, lon).let { if (it <= 80) near[g("ident")] = Spot("", 0.0, true, "", it, lat, lon) }
                }
                rows(get("freqs.csv", base + "airport-frequencies.csv", fresh)) { g ->
                    val id = g("airport_ident"); val d = near[id]; val f = g("frequency_mhz").toDoubleOrNull()
                    if (d != null && f != null && f >= 108 && f < 137) out.add(Spot("$id ${g("type")}", f, true, "", d.km, d.lat, d.lon))
                }
                out.sortBy { it.km }
                a.ui.post { spots = out; busy = false; map.here(here.latitude, here.longitude); render() }
            } catch (e: Exception) {
                a.ui.post { busy = false; note.text = "Could not load: ${e.message}" }
            }
        }.start()
    }

    /* Tone and shift have no CAT command: they are set through the radio's settings menu (PROTOCOL.md 10). */
    private fun find(d: Dock, name: String, path: IntArray = IntArray(0)): Dock.Node? {
        val n = d.node(path)
        if (n.name.trim().equals(name, true)) return n
        if (n.type != Dock.Node.SUB || path.size >= 4 || n.name.trim() == "Channel mode" || n.name.startsWith("Zone")) return null
        for (i in 0 until n.n) find(d, name, path + i)?.let { return it }
        return null
    }

    private fun pick(d: Dock, name: String, match: (String) -> Boolean): Boolean {
        val n = find(d, name) ?: return false
        for (i in 0 until n.n) if (match(d.optionLabel(n.path, i).trim())) return d.choose(n.path, i)
        return false
    }

    /* the Radio page shows this name over the frequency */
    private fun remember(s: Spot, f10: Long) = try {
        val o = JSONObject(a.prefs.getString("nb_names", "{}") ?: "{}")
        o.remove(f10.toString()); o.put(f10.toString(), s.name.trim())
        while (o.length() > 60) o.remove(o.keys().next())
        a.prefs.edit().putString("nb_names", o.toString()).apply()
    } catch (_: Exception) {}

    private fun tune(s: Spot) {
        val f10 = Math.round(s.mhz * 100000)
        if (s.name.isNotBlank()) remember(s, f10)
        if (s.am) { a.link.mode(4); a.link.tune(f10); a.show(a.radio); return }
        a.link.job("Setting up ${s.name}", { j ->
            val d = j.dock
            val failed = ArrayList<String>()
            if (!d.setFreq(f10) || !d.setMode(8)) failed.add("frequency")
            Thread.sleep(400)
            val sign = if (s.off > 0) "+" else "-"
            val dirOk = pick(d, "Direction") { l ->
                if (s.off == 0.0) l.equals("OFF", true) else l.startsWith(sign) || l.equals(if (s.off > 0) "plus" else "minus", true)
            }
            if (!dirOk) failed.add("shift direction")
            if (s.off != 0.0) {
                val n = find(d, "Offset")
                if (n == null || !d.storeText(n.path, String.format(java.util.Locale.US, "%.4f", Math.abs(s.off)))) failed.add("offset")
            }
            val toneOk = pick(d, "TX CTCSS") { l ->
                if (s.tone == null) l.equals("OFF", true)
                else l.filter { it.isDigit() || it == '.' }.toDoubleOrNull()?.let { Math.abs(it - s.tone) < 0.05 } == true
            }
            if (!toneOk) failed.add("TX tone")
            if (!pick(d, "RX CTCSS") { it.equals("OFF", true) }) failed.add("RX tone off")
            failed
        }, { failed ->
            if (failed.isEmpty()) { a.toast("${s.name} set. Check the radio before transmitting."); a.show(a.radio) }
            else a.toast("Not set: ${failed.joinToString()}. Use VFO mode, main screen.")
        }, { a.toast(it) })
    }

    private fun render() {
        list.removeAllViews()
        val show = spots.filter { filter == 0 || (filter == 2) == it.am }.take(150)
        shown = show
        note.text = "${show.size} within 80 km. Tap a pin or a row to tune."
        map.visibility = View.VISIBLE
        map.pins(show.map { SlippyMap.Pin(it.lat, it.lon, if (it.am) C.AMBER else C.ACC) })
        for (s in show) {
            list.addView(u.item(label(s), sub(s), "%.0f km".format(s.km)) { choose(s) }, u.lp(bottom = 6))
        }
    }

    private fun label(s: Spot) = if (s.am) "✈  ${s.name}" else s.name
    private fun sub(s: Spot) = "%.5f MHz %s".format(s.mhz, if (s.am) "AM" else "FM") + if (s.info.isEmpty()) "" else " · ${s.info}"

    private fun choose(s: Spot) {
        if (!a.link.online) a.toast("Not connected")
        else tune(s)
    }

    /* A pin can stand for several entries (an airport's frequencies, repeaters on one site): always ask, so a stray tap never retunes the radio. */
    private fun tapped(hits: List<Spot>) {
        if (hits.isEmpty()) return
        val some = hits.take(12)
        u.pick("Tune the radio to", some.map { "${label(it)}\n${sub(it)} · ${"%.0f km".format(it.km)}" }, -1) { choose(some[it]) }
    }
}

/* A small OpenStreetMap view: plain canvas, no library, so the build stays dependency-free. Drag, pinch, double-tap. */
@SuppressLint("ViewConstructor")
class SlippyMap(ctx: Context, private val u: Ui, private val onTap: (List<Int>) -> Unit) : View(ctx) {
    class Pin(val lat: Double, val lon: Double, val col: Int) {
        val x = (lon + 180) / 360
        val y = Math.toRadians(lat.coerceIn(-85.0, 85.0)).let { (1 - Math.log(Math.tan(it) + 1 / Math.cos(it)) / Math.PI) / 2 }
    }
    private var pins = listOf<Pin>()
    private var me: Pin? = null
    private var cx = 0.5; private var cy = 0.5; private var zoom = 3.0          // the centre (0..1 of the world) and the zoom level
    private val base = 256.0 * maxOf(1f, resources.displayMetrics.density / 1.5f) // screen pixels per tile at a whole zoom level
    private val world get() = base * Math.pow(2.0, zoom)
    private val tiles = LruCache<String, Bitmap>(96)
    private val busy = ConcurrentHashMap.newKeySet<String>()
    private val failed = ConcurrentHashMap<String, Long>()
    private val pool = Executors.newFixedThreadPool(2)                           // OpenStreetMap asks for two connections at most
    private val dir = File(ctx.cacheDir, "tiles").apply { mkdirs() }
    private val bmp = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = u.dpf(1.5f) }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = u.dpf(10f); color = Color.rgb(40, 40, 40) }
    private val src = Rect(); private val dst = RectF()

    init { background = u.round(Color.rgb(221, 221, 221), 14); clipToOutline = true }

    fun pins(p: List<Pin>) { pins = p; invalidate() }
    fun here(lat: Double, lon: Double) {
        val first = me == null
        me = Pin(lat, lon, C.GREEN)
        if (first) { cx = me!!.x; cy = me!!.y; zoom = 9.0 }
        invalidate()
    }

    private fun sx(x: Double): Float { var d = x - cx; if (d > 0.5) d -= 1; if (d < -0.5) d += 1; return (d * world + width / 2.0).toFloat() }
    private fun sy(y: Double) = ((y - cy) * world + height / 2.0).toFloat()

    private fun zoomAt(fx: Float, fy: Float, dz: Double) {
        val wx = cx + (fx - width / 2.0) / world; val wy = cy + (fy - height / 2.0) / world
        zoom = (zoom + dz).coerceIn(3.0, 18.0)
        cx = wx - (fx - width / 2.0) / world; cy = wy - (fy - height / 2.0) / world
        clamp()
    }
    private fun clamp() { cx -= Math.floor(cx); cy = cy.coerceIn(0.0, 1.0); invalidate() }

    private val pinch = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean { zoomAt(d.focusX, d.focusY, Math.log(d.scaleFactor.toDouble()) / Math.log(2.0)); return true }
    })
    private val touch = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean { cx += dx / world; cy += dy / world; clamp(); return true }
        override fun onDoubleTap(e: MotionEvent): Boolean { zoomAt(e.x, e.y, 1.0); return true }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            val r = u.dpf(22f)
            val hits = pins.indices.map { it to Math.hypot((sx(pins[it].x) - e.x).toDouble(), (sy(pins[it].y) - e.y).toDouble()) }.filter { it.second <= r }.sortedBy { it.second }
            if (hits.isNotEmpty()) onTap(hits.map { it.first })
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)   // the page around the map scrolls
        pinch.onTouchEvent(e); if (!pinch.isInProgress) touch.onTouchEvent(e)
        return true
    }

    private fun tile(z: Int, x: Int, y: Int, fetch: Boolean): Bitmap? {
        val key = "$z/$x/$y"
        tiles.get(key)?.let { return it }
        if (!fetch || System.currentTimeMillis() - (failed[key] ?: 0L) < 15000 || !busy.add(key)) return null
        pool.execute {
            try {
                val f = File(dir, "${z}_${x}_$y.png")
                if (!f.exists()) {
                    val c = URL("https://tile.openstreetmap.org/$key.png").openConnection() as HttpURLConnection
                    c.connectTimeout = 10000; c.readTimeout = 15000
                    c.setRequestProperty("User-Agent", "CECRemote-Nearby/1.1 (Android; github.com/KevLar-17/RT950-CECRemote)")
                    val tmp = File(dir, "${z}_${x}_$y.tmp")
                    try { c.inputStream.use { i -> tmp.outputStream().use { i.copyTo(it) } } } finally { c.disconnect() }
                    tmp.renameTo(f)
                }
                val b = BitmapFactory.decodeFile(f.path)
                if (b == null) { f.delete(); failed[key] = System.currentTimeMillis() } else { tiles.put(key, b); postInvalidate() }
            } catch (_: Exception) { failed[key] = System.currentTimeMillis() }
            busy.remove(key)
        }
        return null
    }

    override fun onDraw(c: Canvas) {
        val z = Math.floor(zoom).toInt().coerceIn(0, 19); val n = 1 shl z
        val s = world / n                                                         // the size of one tile on the screen
        val left = cx * n - width / 2.0 / s; val top = cy * n - height / 2.0 / s
        for (ty in Math.floor(top).toInt()..Math.floor(top + height / s).toInt()) {
            if (ty < 0 || ty >= n) continue
            for (tx in Math.floor(left).toInt()..Math.floor(left + width / s).toInt()) {
                val x = Math.floorMod(tx, n)
                dst.set(((tx - left) * s).toFloat(), ((ty - top) * s).toFloat(), ((tx + 1 - left) * s).toFloat(), ((ty + 1 - top) * s).toFloat())
                val b = tile(z, x, ty, true)
                if (b != null) c.drawBitmap(b, null, dst, bmp)
                else if (z > 0) tile(z - 1, x / 2, ty / 2, false)?.let { p ->          // until it arrives: the quarter of the tile one level up
                    val hw = p.width / 2; val hh = p.height / 2
                    src.set((x % 2) * hw, (ty % 2) * hh, (x % 2 + 1) * hw, (ty % 2 + 1) * hh)
                    c.drawBitmap(p, src, dst, bmp)
                }
            }
        }
        val r = u.dpf(6f)
        edge.color = Color.rgb(9, 12, 18)
        for (p in pins) { fill.color = p.col; val x = sx(p.x); val y = sy(p.y); c.drawCircle(x, y, r, fill); c.drawCircle(x, y, r, edge) }
        me?.let { p ->
            val x = sx(p.x); val y = sy(p.y)
            fill.color = Color.WHITE; c.drawCircle(x, y, r * 1.5f, fill); fill.color = p.col; c.drawCircle(x, y, r, fill); c.drawCircle(x, y, r * 1.5f, edge)
        }
        val credit = "© OpenStreetMap contributors"; val w = ink.measureText(credit); val pad = u.dpf(4f)
        fill.color = Color.argb(190, 255, 255, 255)
        c.drawRect(width - w - pad * 2, height - ink.textSize - pad * 2, width.toFloat(), height.toFloat(), fill)
        c.drawText(credit, width - w - pad, height - pad - ink.descent() / 2, ink)
    }
}
