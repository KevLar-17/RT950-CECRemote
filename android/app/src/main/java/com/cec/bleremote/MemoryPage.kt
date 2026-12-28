package com.cec.bleremote

/* MemoryPage.kt - the radio's 990 memory channels (10 zones x 99, SPI 0x000000, 32 bytes each: Cec.Core/Memory/Channel.cs),
   read a zone at a time through the CAT SPI window (~3 KB, a few seconds over Bluetooth) and kept on the phone.
   Tapping a channel puts it in the VFO: frequency and mode by CAT, offset and tones through the radio's settings menu.
   Writing channels needs the programming session (the radio restarts) - that stays with the Manager on the cable. */

import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import java.io.File

class MemoryPage(private val a: MainActivity) : Page {
    private val u = a.u
    override val view: View
    private val list = u.col()
    private val info = u.text("", 12.5f, C.SUB)
    private val zoneChips = ArrayList<android.widget.TextView>()
    private var zone = a.prefs.getInt("zone", 0)
    private val zones = HashMap<Int, List<Channel>>()

    init {
        val root = u.col(14)
        root.addView(u.title("Memory channels"))
        val zr = u.row()
        for (z in 0 until 10) {
            val c = u.chip("Zone ${z + 1}", z == zone) { select(z) }
            zoneChips.add(c); zr.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = u.dp(6) })
        }
        root.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(zr) }, u.lp(bottom = 10))
        val br = u.row()
        br.addView(u.button("Read from radio", Ui.B.PRIMARY) { read() }, u.wlp(1.4f, 0))
        br.addView(u.button("Export CSV", Ui.B.GHOST) { export() }, u.wlp(1f).apply { leftMargin = u.dp(8) })
        root.addView(br, u.lp(bottom = 8))
        root.addView(info, u.lp(bottom = 8))
        root.addView(list)
        view = u.scroll(root)
        load(zone); render()
    }

    private fun file(z: Int) = File(a.filesDir, "zone$z.bin")
    private fun load(z: Int) {
        val f = file(z)
        if (!f.exists()) return
        val b = f.readBytes(); if (b.size < 99 * 32) return
        zones[z] = (0 until 99).map { Channel(z * 99 + it + 1, b, it * 32) }
    }
    private fun select(z: Int) {
        zone = z; a.prefs.edit().putInt("zone", z).apply()
        zoneChips.forEachIndexed { i, t -> u.setChip(t, i == z) }
        if (zones[z] == null) load(z)
        render()
    }
    private fun read() {
        val z = zone
        a.link.job("Reading zone ${z + 1}", { j -> j.dock.zone(z) { j.progress("Reading zone ${z + 1}", it, 99 * 32) } }, { ch ->
            zones[z] = ch
            file(z).writeBytes(ch.flatMap { it.r.toList() }.toByteArray())
            a.prefs.edit().putLong("zoneT$z", System.currentTimeMillis()).apply()
            render()
        }, { a.toast(it) })
    }
    private fun render() {
        list.removeAllViews()
        val ch = zones[zone]
        if (ch == null) { info.text = "Not read yet: tap Read from radio."; return }
        val used = ch.filter { !it.empty }
        val t = a.prefs.getLong("zoneT$zone", 0)
        info.text = "${used.size} channels" + if (t > 0) "  ·  " + "read " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(t)) else ""
        if (used.isEmpty()) { list.addView(u.text("This zone is empty.", 14f, C.SUB)); return }
        for (c in used) {
            val sub = listOfNotNull(c.mod + if (c.narrow) "-N" else "", c.offsetText.takeIf { it.isNotEmpty() }?.let { "TX $it" },
                c.rxTone.takeIf { it.isNotEmpty() }?.let { "RX $it" }, c.txTone.takeIf { it.isNotEmpty() }?.let { "TX $it" }, "${c.power}").joinToString("  ·  ")
            list.addView(u.item("${c.inZone}.  ${c.name.ifEmpty { "-" }}", sub, Channel.mhz(c.rxF10)) { tuneTo(c) })
        }
    }
    /* Tones and shift have no CAT command: they are set through the radio's settings menu (PROTOCOL.md 10), as the Nearby page does. */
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
    /** a channel's tone ("", "100.0", "D023N") against a label of the radio's tone menu */
    private fun toneFits(want: String, label: String): Boolean {
        if (want.isEmpty()) return label.equals("OFF", true)
        val hz = want.toDoubleOrNull()
        if (hz != null) return label.filter { it.isDigit() || it == '.' }.toDoubleOrNull()?.let { Math.abs(it - hz) < 0.05 } == true
        return label.replace(" ", "").equals(want, true)
    }

    private fun tuneTo(c: Channel) {
        val fm = c.mod == "FM"
        val off = if (c.txF10 > 0) (c.txF10 - c.rxF10) / 100000.0 else 0.0
        val extra = if (fm) "Its offset and TX tone are set too, through the radio's menu (a few seconds). The RX tone is turned off." else "The mode is set too."
        u.confirm("Tune", "Set the radio's VFO to ${Channel.mhz(c.rxF10)} MHz (${c.name})?\n$extra", "Tune") {
            if (!a.link.online) { a.toast("Not connected"); return@confirm }
            a.link.job("Setting up ${c.name.ifEmpty { Channel.mhz(c.rxF10) }}", { j ->
                val d = j.dock
                val failed = ArrayList<String>()
                val mode = when (c.mod) { "FM" -> if (c.narrow) 0x88 else 0x08; "AM" -> 0x04; "CW" -> 0x02; else -> -1 }
                if (!d.setFreq(c.rxF10) || (mode >= 0 && !d.setMode(mode))) failed.add("frequency")
                if (fm) {
                    Thread.sleep(400)
                    val sign = if (off > 0) "+" else "-"
                    if (!pick(d, "Direction") { l -> if (off == 0.0) l.equals("OFF", true) else l.startsWith(sign) || l.equals(if (off > 0) "plus" else "minus", true) }) failed.add("shift direction")
                    if (off != 0.0) {
                        val n = find(d, "Offset")
                        if (n == null || !d.storeText(n.path, String.format(java.util.Locale.US, "%.4f", Math.abs(off)))) failed.add("offset")
                    }
                    if (!pick(d, "TX CTCSS") { toneFits(c.txTone, it) }) failed.add("TX tone" + if (c.txTone.startsWith("D")) " (DCS ${c.txTone})" else "")
                    if (!pick(d, "RX CTCSS") { it.equals("OFF", true) }) failed.add("RX tone off")   /* always off: nothing is missed when a station sends no tone */
                }
                failed
            }, { failed ->
                if (failed.isEmpty()) a.toast("${c.name} set. Check the radio before transmitting.")
                else a.toast("Not set: ${failed.joinToString()}. Use VFO mode, main screen.")
                a.show(a.radio)
            }, { a.toast(it) })
        }
    }
    private fun export() {
        for (z in 0 until 10) if (zones[z] == null) load(z)
        val all = (0 until 10).mapNotNull { zones[it] }.flatten()
        if (all.isEmpty()) { a.toast("Read a zone first"); return }
        a.saveFile("rt950_channels.csv", "text/csv", (Channel.CSV_HEADER + "\n" + all.joinToString("\n") { it.csv() } + "\n").toByteArray())
    }
}
