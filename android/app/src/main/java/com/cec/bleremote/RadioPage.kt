package com.cec.bleremote

/* RadioPage.kt - the live radio: frequency (the dial, steps, keypad entry), VFO A/B, mode, the S-meter, squelch / TX state,
   band and favorite buttons, and the repeater / quick settings (shift, offset, tones, squelch, power, bandwidth).
   The radio takes frequency and mode only on its main screen (ui_cat_set_freq / ui_cat_set_mode); the page says so. */

import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class RadioPage(private val a: MainActivity) : Page {
    private val u = a.u
    override val view: View
    private val tvFreq: TextView; private val tvVfo: TextView; private val tvMode: TextView; private val tvSq: TextView; private val tvTx: TextView
    private val tvNote: TextView; private val meter = SMeter(a)
    private val modeChips = ArrayList<Pair<Int, TextView>>()
    private val STEPS = intArrayOf(100, 1000, 2500, 5000, 6250, 10000, 12500, 25000, 100000, 1000000)
    private var step = a.prefs.getInt("step", 12500)
    private var curF10 = 0L; private var wantF10 = 0L; private var wantT = 0L
    private var lastMode = -1
    /* the name shown over the frequency: the radio does not report its channel, so the frequency is looked up among the memory
       channels read on the Memory page, the favorites and the stations tuned from the Nearby page */
    private val tvName = u.text("", 16f, C.ACC, true)
    private var names = HashMap<Long, String>(); private var nameF = -1L
    private val tvTone = u.text("", 13f, C.AMBER, true)          /* the TX tone, as last read with the settings below */
    private val favHint = u.text("Saves the frequency and mode on screen. Hold a favorite to remove it.", 12f, C.DIM)

    /* bands: where a band button goes the first time; later it returns to the frequency last used on that band (f10 = 10 Hz units) */
    private class Band(val name: String, val lo: Long, val hi: Long, val def: Long, val mode: Int)
    private val BANDS = listOf(
        Band("2 m", 14400000, 14800000, 14652000, 0x08), Band("1.25 m", 22200000, 22500000, 22350000, 0x08),
        Band("70 cm", 42000000, 45000000, 44600000, 0x08), Band("Air", 10800000, 13700000, 12150000, 0x04),
        Band("WX", 16240000, 16255000, 16255000, 0x08))
    private val favRow = u.row()

    /* the settings this page shows: found in the radio's settings tree by name (the tree differs between Dock versions) */
    private class Want(val key: String, val title: String, val exact: List<String>, val fuzzy: (String) -> Boolean)
    private class Item(val w: Want, var node: Dock.Node, var text: String?)
    private val WANTS = listOf(
        Want("dir", "Shift direction", listOf("direction", "shift", "shift direction", "offset direction", "offset dir")) { (it.contains("shift") || it.contains("direction")) && !it.contains("scan") },
        Want("off", "Offset", listOf("offset", "offset freq", "offset frequency")) { it.contains("offset") && !it.contains("dir") },
        Want("txt", "TX tone", listOf("tx ctcss", "tx tone", "tx ctcss/dcs", "t-ctcss")) { it.contains("tx") && (it.contains("ctcss") || it.contains("tone")) && !it.contains("dtmf") },
        Want("rxt", "RX tone", listOf("rx ctcss", "rx tone", "rx ctcss/dcs", "r-ctcss")) { it.contains("rx") && (it.contains("ctcss") || it.contains("tone")) && !it.contains("dtmf") },
        Want("sql", "Squelch", listOf("squelch", "sql", "squelch level", "sql level")) { it.contains("squelch") || it.startsWith("sql") },
        Want("pwr", "Power", listOf("power", "tx power", "txpower", "power level")) { n -> n.contains("power") && listOf("save", "auto", "off", "power on", "msg", "down", "key").none { n.contains(it) } },
        Want("bw", "Bandwidth", listOf("bandwidth", "band width", "width", "wide/narrow", "w/n", "narrow")) { it.contains("width") || it.contains("narrow") || it.contains("wide") })
    private val setList = u.col()
    private var items = listOf<Item>()
    private var setLoaded = false; private var setT = 0L
    private val labels = HashMap<String, List<String>>()

    init {
        val root = u.col(14)
        /* the display card */
        val disp = u.card(16)
        val badges = u.row()
        tvVfo = u.badge("VFO -", C.ACC); tvMode = u.badge("--", C.AMBER); tvSq = u.badge("SQL", C.DIM); tvTx = u.badge("TX", C.DIM)
        for (b in listOf(tvVfo, tvMode, tvSq, tvTx)) badges.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = u.dp(6) })
        disp.addView(badges)
        tvName.apply { gravity = Gravity.END; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, u.dp(8), 0, 0) }
        disp.addView(tvName, u.lp())
        tvFreq = u.mono("---.---", 46f, C.TEXT).apply { gravity = Gravity.END; setPadding(0, u.dp(2), 0, u.dp(2)); setOnClickListener { keypad() } }
        disp.addView(tvFreq, u.lp())
        val under = u.row()
        under.addView(tvTone, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        under.addView(u.text("MHz", 11f, C.SUB))
        disp.addView(under, u.lp())
        disp.addView(meter, u.lp(h = u.dp(34), top = 12))
        tvNote = u.text("", 12.5f, C.AMBER).apply { visibility = View.GONE; setPadding(0, u.dp(8), 0, 0) }
        disp.addView(tvNote)
        root.addView(disp, u.lp(bottom = 12))

        /* VFO + mode */
        val r1 = u.row()
        r1.addView(u.button("A / B", Ui.B.SOFT) { if (ok()) a.link.job("VFO", { it.dock.vfoToggle() }) }, u.wlp(1f, 0))
        val modes = u.row()
        for ((m, n) in listOf(0x08 to "FM", 0x88 to "FM-N", 0x04 to "AM", 0x01 to "USB", 0x00 to "LSB")) {
            val c = u.chip(n, false) { if (ok()) { a.link.mode(m); lastMode = m; markModes(m) } }
            modeChips.add(m to c); modes.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = u.dp(6) })
        }
        r1.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(modes) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 3f))
        root.addView(r1, u.lp(bottom = 10))

        /* bands and favorites */
        val bands = u.row()
        for (b in BANDS) bands.addView(u.chip(b.name, false) { band(b) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = u.dp(6) })
        root.addView(u.section("Band"))
        root.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(bands) }, u.lp(bottom = 4))
        root.addView(u.section("Favorites"))
        root.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(favRow) }, u.lp(bottom = 4))
        root.addView(favHint.apply { setPadding(u.dp(6), u.dp(2), u.dp(6), 0) })
        drawFavs()

        /* the dial with up / down / keypad */
        val r2 = u.row()
        val side = u.col()
        fun small(b: TextView) = b.apply { minHeight = u.dp(36); setPadding(u.dp(10), u.dp(6), u.dp(10), u.dp(6)); textSize = 13f }
        /* the step: one small button that opens the list (the row of step chips took a whole section) */
        lateinit var stepBtn: TextView
        stepBtn = small(u.button("Step ${stepLabel(step)}", Ui.B.GHOST) {
            u.pick("Step", STEPS.map { stepLabel(it) + if (it >= 1000) "Hz" else " Hz" }, STEPS.indexOf(step)) { i ->
                step = STEPS[i]; a.prefs.edit().putInt("step", step).apply(); stepBtn.text = "Step ${stepLabel(step)}"
            }
        })
        /* two rows of two small buttons beside a small dial */
        val ra = u.row(); val rb = u.row()
        ra.addView(stepBtn, u.wlp(1f, 0)); ra.addView(small(u.button("Enter", Ui.B.PRIMARY) { keypad() }), u.wlp(1f, 0).apply { leftMargin = u.dp(6) })
        rb.addView(small(u.button("▼", Ui.B.SOFT) { tune(-1) }), u.wlp(1f, 0)); rb.addView(small(u.button("▲", Ui.B.SOFT) { tune(1) }), u.wlp(1f, 0).apply { leftMargin = u.dp(6) })
        side.addView(ra, u.lp(bottom = 6)); side.addView(rb, u.lp())
        r2.addView(side, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.7f))
        r2.addView(Dial(a) { tune(it) }, LinearLayout.LayoutParams(0, u.dp(96), 1f).apply { leftMargin = u.dp(10) })
        root.addView(r2, u.lp(top = 12))

        /* repeater and quick settings */
        root.addView(u.section("Repeater and radio settings"))
        root.addView(setList)
        drawSettings()
        view = u.scroll(root)
        a.link.onStatus = { st -> status(st) }
    }

    private fun stepLabel(h: Int) = when { h >= 1000000 -> "${h / 1000000}M"; h >= 1000 -> if (h % 1000 == 0) "${h / 1000}k" else "${h / 1000.0}k"; else -> "$h" }
    private fun ok(): Boolean {
        if (!a.link.online) { a.toast("Connect to the radio first"); return false }
        val s = a.link.status
        if (s != null && s.ui != 0) { a.toast("The radio is not on its main screen"); return false }
        return true
    }
    private fun markModes(m: Int) { modeChips.forEach { (v, t) -> u.setChip(t, v == m) } }

    private fun showFreq(f10: Long) {
        val mhz = f10 / 100000; val khz = (f10 / 100) % 1000; val hz = f10 % 100
        val s = SpannableString(String.format(Locale.US, "%d.%03d.%02d", mhz, khz, hz))
        s.setSpan(RelativeSizeSpan(0.55f), s.length - 3, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        tvFreq.text = s
    }
    private fun tune(d: Int) {
        if (!ok() || curF10 == 0L) return
        val st = step / 10L
        val base = if (wantF10 != 0L) wantF10 else curF10
        wantF10 = (Math.floorDiv(base, st) + d) * st
        if (d < 0 && base % st != 0L) wantF10 = Math.floorDiv(base, st) * st + (d + 1) * st
        wantT = System.currentTimeMillis()
        showFreq(wantF10); a.link.tune(wantF10)
    }
    private fun keypad() {
        if (!ok()) return
        u.input("Frequency (MHz)", "145.500", if (curF10 > 0) String.format(Locale.US, "%.5f", curF10 / 100000.0) else "", true) { t ->
            val v = t.replace(',', '.').toDoubleOrNull()
            if (v == null || v < 1 || v > 999.99999) { a.toast("1 .. 999.99999 MHz"); return@input }
            wantF10 = Math.round(v * 100000); wantT = System.currentTimeMillis(); showFreq(wantF10); a.link.tune(wantF10)
        }
    }

    fun status(s: Dock.Status) {
        curF10 = s.f10
        if (s.f10 != nameF) { nameF = s.f10; tvName.text = names[s.f10] ?: "" }
        if (wantF10 != 0L && (s.f10 == wantF10 || System.currentTimeMillis() - wantT > 1500)) wantF10 = 0L
        if (wantF10 == 0L) showFreq(s.f10)
        tvVfo.text = "VFO " + when (s.vfoB) { true -> "B"; false -> "A"; null -> "-" }
        tvMode.text = Dock.modeName(s.mode)
        if (s.mode != lastMode) { lastMode = s.mode; markModes(s.mode) }
        tvSq.setTextColor(if (s.sqOpen) C.GREEN else C.DIM); tvSq.text = if (s.sqOpen) "SQL OPEN" else "SQL"
        tvTx.setTextColor(if (s.tx) C.RED else C.DIM)
        meter.tx = s.tx; meter.s = s.s
        if (s.ui != 0) { tvNote.visibility = View.VISIBLE; tvNote.text = "The radio shows another screen: frequency and mode changes need its main screen." }
        else tvNote.visibility = View.GONE
    }

    private fun loadNames() {
        val m = HashMap<Long, String>()
        try { val o = JSONObject(a.prefs.getString("nb_names", "{}") ?: "{}"); for (k in o.keys()) k.toLongOrNull()?.let { m[it] = o.optString(k) } } catch (_: Exception) {}
        val l = favs(); for (i in 0 until l.length()) l.getJSONObject(i).let { m[it.optLong("f")] = it.optString("n") }
        for (z in 9 downTo 0) try {
            val b = java.io.File(a.filesDir, "zone$z.bin").takeIf { it.exists() }?.readBytes() ?: continue
            if (b.size >= 99 * 32) for (i in 98 downTo 0) { val c = Channel(z * 99 + i + 1, b, i * 32); if (!c.empty && c.name.isNotBlank()) m[c.rxF10] = c.name.trim() }
        } catch (_: Exception) {}
        names = m; nameF = -1L
        a.link.status?.let { nameF = it.f10; tvName.text = m[it.f10] ?: "" }
    }

    /* ---------------- bands and favorites ---------------- */
    private fun jump(f10: Long, mode: Int) {
        a.link.mode(mode); lastMode = mode; markModes(mode)
        wantF10 = f10; wantT = System.currentTimeMillis(); showFreq(f10); a.link.tune(f10)
    }
    private fun band(b: Band) {
        if (!ok()) return
        val e = a.prefs.edit()
        BANDS.firstOrNull { curF10 in it.lo..it.hi }?.let { e.putLong("band_" + it.name, curF10) }
        e.apply()
        jump(a.prefs.getLong("band_" + b.name, b.def).takeIf { it in b.lo..b.hi } ?: b.def, b.mode)
    }

    private fun favs(): JSONArray = try { JSONArray(a.prefs.getString("favs", "[]")) } catch (_: Exception) { JSONArray() }
    private fun drawFavs() {
        favRow.removeAllViews()
        val lp = { LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = u.dp(6) } }
        favRow.addView(u.chip("＋ Save this", true) { saveFav() }, lp())
        val l = favs()
        for (i in 0 until l.length()) {
            val o = l.getJSONObject(i); val name = o.optString("n"); val f = o.optLong("f"); val m = o.optInt("m", 0x08)
            val c = u.chip(name, false) { if (ok()) jump(f, m) }
            c.setOnLongClickListener {
                u.confirm(name, String.format(Locale.US, "%.5f MHz %s", f / 100000.0, Dock.modeName(m)) + "\n\nRemove this favorite?", "Remove", true) {
                    val now = favs(); val keep = JSONArray()
                    for (k in 0 until now.length()) { val x = now.getJSONObject(k); if (!(x.optString("n") == name && x.optLong("f") == f)) keep.put(x) }
                    a.prefs.edit().putString("favs", keep.toString()).apply(); drawFavs(); loadNames()
                }
                true
            }
            favRow.addView(c, lp())
        }
        favHint.visibility = if (l.length() == 0) View.VISIBLE else View.GONE
    }
    private fun saveFav() {
        if (curF10 == 0L) { a.toast("Connect to the radio first"); return }
        val f = curF10; val m = if (lastMode >= 0) lastMode else 0x08
        u.input("Name this favorite", "club repeater", String.format(Locale.US, "%.4f", f / 100000.0)) { t ->
            val name = t.ifEmpty { String.format(Locale.US, "%.4f", f / 100000.0) }.take(18)
            a.prefs.edit().putString("favs", favs().put(JSONObject().put("n", name).put("f", f).put("m", m)).toString()).apply()
            drawFavs(); loadNames()
        }
    }

    /* ---------------- repeater and quick settings ---------------- */
    private fun key(p: IntArray) = p.joinToString(".")
    private fun usable(n: Dock.Node) = n.type == Dock.Node.OPT || n.type == Dock.Node.EDIT

    /** the paths found earlier: key -> (path, the node's name then), or null when there are none */
    private fun saved(): Map<String, Pair<IntArray, String>>? = try {
        val o = JSONObject(a.prefs.getString("rs_paths", "{}") ?: "{}"); val m = HashMap<String, Pair<IntArray, String>>()
        for (k in o.keys()) { val e = o.getJSONObject(k); m[k] = e.getString("p").split('.').filter { it.isNotEmpty() }.map { it.toInt() }.toIntArray() to e.getString("n") }
        m.takeIf { it.isNotEmpty() }
    } catch (_: Exception) { null }

    /** one walk through the settings tree: the best match for each wanted setting (an exact name beats a similar one) */
    private fun scan(j: Link.Job): Map<String, Pair<IntArray, String>> {
        val best = HashMap<String, Triple<Int, IntArray, String>>()
        var seen = 0
        fun walk(p: IntArray) {
            if (seen >= 400 || WANTS.all { best[it.key]?.first == 2 }) return
            val n = j.dock.node(p); seen++
            j.progress("Finding the settings (first time only)", seen, 0)
            val name = n.name.trim(); val low = name.lowercase(Locale.US)
            if (p.isNotEmpty() && usable(n)) for (w in WANTS) {
                val score = if (low in w.exact) 2 else if (w.fuzzy(low)) 1 else 0
                if (score > (best[w.key]?.first ?: 0)) best[w.key] = Triple(score, p, name)
            }
            if (n.type == Dock.Node.SUB && p.size < 4 && name != "Channel mode" && !name.startsWith("Zone")) for (i in 0 until minOf(n.n, 60)) walk(p + i)
        }
        walk(IntArray(0))
        return best.mapValues { it.value.second to it.value.third }.also { store(it) }
    }
    private fun store(m: Map<String, Pair<IntArray, String>>) {
        val o = JSONObject()
        for ((k, v) in m) o.put(k, JSONObject().put("p", key(v.first)).put("n", v.second))
        a.prefs.edit().putString("rs_paths", o.toString()).apply()
    }

    /** The current values. The radio's menu moves its items with the mode and the shift (an item comes and goes, the ones after it
        move up or down), so a setting that is not at its place is looked for by name beside it; one that is not there now is
        left out. This never searches the whole menu: that is scan(), on the buttons only. */
    private fun read(j: Link.Job, paths: Map<String, Pair<IntArray, String>>): List<Item> {
        val out = ArrayList<Item>(); val now = HashMap(paths); var moved = false
        val kids = HashMap<String, List<Dock.Node>>()
        fun fits(n: Dock.Node, name: String) = usable(n) && n.name.trim().equals(name, true)
        for (w in WANTS) {
            val (p, name) = paths[w.key] ?: continue
            var n = j.dock.node(p)
            if (!fits(n, name)) {
                if (p.isEmpty()) continue
                val parent = p.copyOf(p.size - 1)
                val l = kids.getOrPut(key(parent)) {
                    val pn = j.dock.node(parent)
                    if (pn.type == Dock.Node.SUB) (0 until minOf(pn.n, 60)).map { j.dock.node(parent + it) } else emptyList()
                }
                n = l.firstOrNull { fits(it, name) } ?: continue
                now[w.key] = n.path to name; moved = true
            }
            out.add(Item(w, n, if (n.type == Dock.Node.EDIT) j.dock.editText(n.path) else null))
        }
        if (moved) store(now)
        return out
    }

    private fun loadSettings(rescan: Boolean) {
        if (!a.link.online) { a.toast("Connect to the radio first"); return }
        a.link.job("Reading the radio's settings", { j ->
            read(j, (if (rescan) null else saved()) ?: scan(j))
        }, { l -> items = l; setLoaded = true; setT = System.currentTimeMillis(); drawSettings() }, { a.toast(it) })
    }

    private fun drawSettings() {
        setList.removeAllViews()
        tvTone.text = items.firstOrNull { it.w.key == "txt" }?.let { "TX tone " + it.node.label.trim() } ?: ""
        if (!setLoaded) {
            setList.addView(u.text("Shift, offset, tones, squelch, power and bandwidth of the radio. The first read looks through the radio's menu and takes a while.", 12.5f, C.SUB), u.lp(bottom = 8))
            setList.addView(u.button("Read from the radio", Ui.B.SOFT) { loadSettings(false) }); return
        }
        for (it in items) {
            val own = it.node.name.trim()
            setList.addView(u.item(it.w.title, if (own.equals(it.w.title, true)) "" else "Radio menu: $own", it.text ?: it.node.label.trim()) { change(it) })
        }
        if (items.isEmpty()) setList.addView(u.text("None of these settings were found in this radio's menu. The Radio Setup tab shows the menu as the radio names it.", 12.5f, C.AMBER), u.lp(bottom = 8))
        else setList.addView(u.text("Changed as from the radio's own menu, for the VFO it shows. Check the radio before transmitting.", 12f, C.DIM).apply { setPadding(u.dp(4), 0, u.dp(4), u.dp(8)) })
        val r = u.row()
        r.addView(u.button("Refresh", Ui.B.GHOST) { loadSettings(false) }, u.wlp(1f, 0))
        r.addView(u.button("Search the menu again", Ui.B.GHOST) { labels.clear(); loadSettings(true) }, u.wlp(1.6f).apply { leftMargin = u.dp(8) })
        setList.addView(r)
    }

    private fun change(it: Item) {
        val p = it.node.path; val title = it.w.title
        val refused = "The radio refused it. Use VFO mode on the radio's main screen."
        if (it.node.type == Dock.Node.EDIT) {
            u.input(title, "", it.text ?: "", true) { v ->
                a.link.job(title, { j -> val ok = j.dock.storeText(p, v); ok to j.dock.editText(p) }, { (ok, t) ->
                    if (!ok) a.toast(refused)
                    it.text = t; drawSettings()
                }, { e -> a.toast(e) })
            }
            return
        }
        val pick = { l: List<String> ->
            u.pick(title, l, it.node.cur) { opt ->
                a.link.job(title, { j -> val ok = j.dock.choose(p, opt); ok to j.dock.node(p) }, { (ok, n) ->
                    if (!ok) a.toast(refused)
                    it.node = n; drawSettings()
                }, { e -> a.toast(e) })
            }
        }
        val have = labels[it.w.key]
        if (have != null) pick(have)
        else a.link.job(title, { j -> (0 until it.node.n).map { i -> j.progress(title, i, it.node.n); j.dock.optionLabel(p, i).trim() } },
            { l -> labels[it.w.key] = l; pick(l) }, { e -> a.toast(e) })
    }

    /* the Nearby page changes these settings too: read them again when the page comes back (the paths are known, so it is quick) */
    private fun freshen() { if (a.link.online && saved() != null && System.currentTimeMillis() - setT > 5000) { setT = System.currentTimeMillis(); loadSettings(false) } }

    override fun onShow() { a.link.pollWanted = true; loadNames(); freshen() }
    override fun onOnline() { setLoaded = false; items = emptyList(); labels.clear(); setT = 0; drawSettings(); if (view.isAttachedToWindow) freshen() }
    override fun onHide() { a.link.pollWanted = false }
}
