package com.cec.bleremote

/* NearbyPage.kt - repeaters (HearHam.com) and airport frequencies (OurAirports) around the phone. */

import android.Manifest
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.view.View
import org.json.JSONArray
import java.io.File
import java.net.URL

class NearbyPage(private val a: MainActivity) : Page {
    private class Spot(val name: String, val mhz: Double, val am: Boolean, val info: String, val km: Float, val off: Double = 0.0, val tone: Double? = null)
    private val u = a.u
    override val view: View
    private val list = u.col()
    private val note = u.text("", 12.5f, C.SUB)
    private val chips = ArrayList<android.widget.TextView>()
    private var filter = 0
    private var spots = listOf<Spot>()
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
        root.addView(list)
        root.addView(u.text("Repeaters from HearHam.com (user-contributed); airports from OurAirports.", 11.5f, C.SUB))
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
                    out.add(Spot(o.optString("callsign"), o.optLong("frequency") / 1e6, false, info.joinToString(" · "), d, off, tone?.toDoubleOrNull()?.takeIf { it in 60.0..260.0 }))
                }
                val base = "https://davidmegginson.github.io/ourairports-data/"
                val near = HashMap<String, Float>()
                rows(get("airports.csv", base + "airports.csv", fresh)) { g ->
                    val lat = g("latitude_deg").toDoubleOrNull(); val lon = g("longitude_deg").toDoubleOrNull()
                    if (lat != null && lon != null && g("type") != "closed") km(lat, lon).let { if (it <= 80) near[g("ident")] = it }
                }
                rows(get("freqs.csv", base + "airport-frequencies.csv", fresh)) { g ->
                    val id = g("airport_ident"); val d = near[id]; val f = g("frequency_mhz").toDoubleOrNull()
                    if (d != null && f != null && f >= 108 && f < 137) out.add(Spot("$id ${g("type")}", f, true, "", d))
                }
                out.sortBy { it.km }
                a.ui.post { spots = out; busy = false; render() }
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

    private fun tune(s: Spot) {
        val f10 = Math.round(s.mhz * 100000)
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
        note.text = "${show.size} within 80 km. Tap to tune."
        for (s in show) {
            val sub = "%.5f MHz %s".format(s.mhz, if (s.am) "AM" else "FM") + if (s.info.isEmpty()) "" else " · ${s.info}"
            list.addView(u.item(s.name, sub, "%.0f km".format(s.km)) {
                if (!a.link.online) a.toast("Not connected")
                else tune(s)
            }, u.lp(bottom = 6))
        }
    }
}
