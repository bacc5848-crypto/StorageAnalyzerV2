package com.example.storageanalyzer

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.*
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.*
import java.io.File
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class Node(
    val name: String, val path: String, val isDir: Boolean,
    var size: Long = 0, val modified: Long = 0, val parent: Node? = null
) {
    val children = ArrayList<Node>()
}

class AppInfo(val label: String, val pkg: String, val size: Long, val time: Long)

class MainActivity : Activity() {
    enum class Tab(val title: String) {
        OVERVIEW("Overview"), CATEGORIES("Categories"), APPS("Apps"),
        FOLDERS("Folders"), FILES("Files"), SHIZUKU("Shizuku"), ABOUT("About")
    }
    enum class SortKey(val label: String) { SIZE("Size"), NAME("Name"), DATE("Date") }

    private lateinit var scroll: ScrollView
    private lateinit var box: LinearLayout
    private lateinit var tabsRow: LinearLayout
    private lateinit var bar: LinearLayout
    private lateinit var barText: TextView
    private lateinit var locBtn: TextView
    private lateinit var shz: ShizukuManager
    private val handler = Handler(Looper.getMainLooper())

    private var tree: Node? = null
    private val stack = ArrayDeque<Node>()
    private val selected = LinkedHashSet<Node>()
    private var cats: Map<String, Long> = emptyMap()
    private var catCount: Map<String, Int> = emptyMap()
    private var catFiles: Map<String, List<Node>> = emptyMap()
    private var bigFiles: List<Node> = emptyList()
    private var apps: List<AppInfo> = emptyList()
    private var cacheTotal = 0L
    private var scanning = false
    private var appsDirty = false
    private var total = 0L
    private var free = 0L

    private var tab = Tab.OVERVIEW
    private var sortKey = SortKey.SIZE
    private var sortAsc = false
    private var selectedCat: String? = null
    private var filterCat = "All"

    private val df = SimpleDateFormat("dd MMM yyyy", Locale.US)
    private val catNames = listOf("Images", "Videos", "Audio", "Documents", "APK / Archives", "Other files")
    private val catEmoji = mapOf(
        "Images" to "🖼️", "Videos" to "🎬", "Audio" to "🎵",
        "Documents" to "📄", "APK / Archives" to "📦", "Other files" to "🗂️"
    )
    private val catExt = mapOf(
        "Images" to setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "bmp", "raw", "dng"),
        "Videos" to setOf("mp4", "mkv", "avi", "mov", "3gp", "webm", "flv"),
        "Audio" to setOf("mp3", "m4a", "wav", "aac", "flac", "ogg", "opus", "amr"),
        "Documents" to setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "epub"),
        "APK / Archives" to setOf("apk", "xapk", "zip", "rar", "7z", "tar", "gz", "obb")
    )

    // ---------------- lifecycle ----------------
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = Pal.bg
        window.navigationBarColor = Pal.bg
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Pal.bg)
            setPadding(0, dp(28), 0, 0)
        }
        root.addView(tv("Storage Analyzer", 22f, Pal.text, true).apply { setPadding(dp(16), dp(4), dp(16), dp(8)) })
        tabsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(10), 0, dp(10), dp(8)) }
        root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(tabsRow) })
        scroll = ScrollView(this)
        box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), dp(14), dp(24)) }
        scroll.addView(box)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Pal.card2)
            setPadding(dp(16), dp(10), dp(12), dp(10))
            visibility = View.GONE
        }
        barText = tv("", 14f, Pal.text, true)
        bar.addView(barText, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(pill("Cancel", Pal.card) { selected.clear(); render() })
        locBtn = pill("📂 Location", Pal.card2) { selected.firstOrNull()?.let { openLocation(it) } }
        bar.addView(locBtn)
        bar.addView(pill("🗑 Delete", Pal.bad) { confirmDelete() })
        root.addView(bar)
        setContentView(root)
        shz = ShizukuManager(this) { handler.post { render() } }
        shz.start()
    }

    override fun onDestroy() { shz.stop(); super.onDestroy() }

    override fun onResume() {
        super.onResume()
        if (!hasStorageAccess()) { render(); return }
        if (tree == null && !scanning) startScan()
        else if (appsDirty || (apps.isEmpty() && hasUsageAccess())) { appsDirty = false; reloadApps() }
        else render()
    }

    override fun onBackPressed() {
        when {
            selected.isNotEmpty() -> { selected.clear(); render() }
            tab == Tab.CATEGORIES && selectedCat != null -> { selectedCat = null; render(true) }
            tab == Tab.FOLDERS && stack.size > 1 -> { stack.removeLast(); render(true) }
            else -> super.onBackPressed()
        }
    }

    // ---------------- permissions ----------------
    private fun hasStorageAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun askStorageAccess() {
        if (Build.VERSION.SDK_INT >= 30)
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        else requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 1)
    }

    override fun onRequestPermissionsResult(r: Int, p: Array<out String>, g: IntArray) { onResume() }

    private fun hasUsageAccess(): Boolean {
        val ops = getSystemService(APP_OPS_SERVICE) as AppOpsManager
        return ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName) == AppOpsManager.MODE_ALLOWED
    }

    // ---------------- scanning ----------------
    private fun startScan() {
        scanning = true; render(true)
        Thread {
            val base = Environment.getExternalStorageDirectory()
            val t = walk(base, null, "Internal storage")
            recompute(t)
            val a = loadApps()
            handler.post {
                total = base.totalSpace; free = base.freeSpace
                tree = t; stack.clear(); stack.addLast(t)
                apps = a; scanning = false; render(true)
            }
        }.start()
    }

    private fun walk(f: File, parent: Node?, label: String? = null): Node {
        val n = Node(label ?: f.name, f.absolutePath, true, 0, f.lastModified(), parent)
        val list = f.listFiles() ?: return n
        for (c in list) {
            try {
                if (Files.isSymbolicLink(c.toPath())) continue
                if (c.isDirectory) {
                    val ch = walk(c, n)
                    n.size += ch.size
                    n.children.add(ch)
                } else {
                    val s = c.length()
                    n.size += s
                    n.children.add(Node(c.name, c.absolutePath, false, s, c.lastModified(), n))
                }
            } catch (e: Exception) { }
        }
        return n
    }

    private fun category(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return catExt.entries.firstOrNull { ext in it.value }?.key ?: "Other files"
    }

    private fun recompute(root: Node) {
        val c = LinkedHashMap<String, Long>()
        val cc = HashMap<String, Int>()
        val cf = HashMap<String, MutableList<Node>>()
        val big = ArrayList<Node>()
        val st = ArrayDeque<Node>()
        st.addLast(root)
        while (st.isNotEmpty()) {
            val n = st.removeLast()
            for (ch in n.children) {
                if (ch.isDir) st.addLast(ch)
                else {
                    val k = category(ch.name)
                    c[k] = (c[k] ?: 0L) + ch.size
                    cc[k] = (cc[k] ?: 0) + 1
                    cf.getOrPut(k) { ArrayList() }.add(ch)
                    if (ch.size >= 1048576L) big.add(ch)
                }
            }
        }
        big.sortByDescending { it.size }
        cats = c; catCount = cc; catFiles = cf; bigFiles = big
    }

    private fun loadApps(): List<AppInfo> {
        cacheTotal = 0
        if (!hasUsageAccess()) return emptyList()
        val ssm = getSystemService(StorageStatsManager::class.java)
        val out = ArrayList<AppInfo>()
        for (ai in packageManager.getInstalledApplications(0)) {
            try {
                val s = ssm.queryStatsForPackage(StorageManager.UUID_DEFAULT, ai.packageName, Process.myUserHandle())
                val time = try { packageManager.getPackageInfo(ai.packageName, 0).lastUpdateTime } catch (e: Exception) { 0L }
                out.add(AppInfo(packageManager.getApplicationLabel(ai).toString(), ai.packageName, s.appBytes + s.dataBytes, time))
                cacheTotal += s.cacheBytes
            } catch (e: Exception) { }
        }
        return out
    }

    private fun reloadApps() {
        Thread {
            val a = loadApps()
            handler.post { apps = a; render() }
        }.start()
    }

    // ---------------- delete ----------------
    private fun confirmDelete() {
        val items = selected.toList()
        val sz = items.sumOf { it.size }
        val dirs = items.count { it.isDir }
        var msg = "Frees ${fmtSize(sz)}."
        if (dirs > 0) msg += "\n\n$dirs folder(s) and everything inside will be erased."
        msg += "\n\nThis cannot be undone."
        AlertDialog.Builder(this).setTitle("Delete ${items.size} item(s)?").setMessage(msg)
            .setPositiveButton("Delete") { _, _ -> doDelete(items) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun q(path: String) = "'" + path.replace("'", "'\\''") + "'"

    private fun shellDelete(path: String): Boolean {
        if (shz.state != ShizukuManager.State.READY) return false
        val latch = CountDownLatch(1)
        shz.exec("rm -rf " + q(path)) { latch.countDown() }
        latch.await(60, TimeUnit.SECONDS)
        return !File(path).exists()
    }

    private fun doDelete(items: List<Node>) {
        toast("Deleting…")
        Thread {
            var freed = 0L
            var fail = 0
            for (n in items) {
                val ok = try { File(n.path).deleteRecursively() || shellDelete(n.path) } catch (e: Exception) { shellDelete(n.path) }
                if (ok && !File(n.path).exists()) {
                    val par = n.parent
                    if (par != null && par.children.remove(n)) {
                        var p: Node? = par
                        while (p != null) { p.size -= n.size; p = p.parent }
                        freed += n.size
                    }
                } else fail++
            }
            tree?.let { recompute(it) }
            val f = Environment.getExternalStorageDirectory().freeSpace
            handler.post {
                free = f
                selected.clear()
                toast("Freed " + fmtSize(freed) + (if (fail > 0) ", $fail failed" else ""))
                render()
            }
        }.start()
    }

    // ---------------- render ----------------
    private fun render(top: Boolean = false) {
        val y = scroll.scrollY
        box.removeAllViews()
        tabsRow.removeAllViews()
        Tab.values().forEach { t ->
            tabsRow.addView(chip(t.title, t == tab) {
                tab = t; selected.clear()
                if (t != Tab.CATEGORIES) selectedCat = null
                render(true)
            })
        }
        if (tab == Tab.ABOUT) { aboutTab(); updateBar(); return }
        if (!hasStorageAccess()) {
            card {
                addView(tv("Allow access to all files so the app can measure every folder.", 14f, Pal.text, false))
                button("Grant file access", this) { askStorageAccess() }
            }
            updateBar(); return
        }
        if (scanning) {
            card {
                addView(ProgressBar(context))
                addView(tv("Scanning storage… this can take a minute.", 14f, Pal.sub, false))
            }
            updateBar(); return
        }
        val t = tree ?: return
        when (tab) {
            Tab.OVERVIEW -> overview(t)
            Tab.CATEGORIES -> categories(t)
            Tab.APPS -> appsTab()
            Tab.FOLDERS -> folders()
            Tab.FILES -> filesTab()
            Tab.SHIZUKU -> shizukuSection()
            Tab.ABOUT -> aboutTab()
        }
        updateBar()
        if (!top) scroll.post { scroll.scrollTo(0, y) }
    }

    private fun updateBar() {
        if (selected.isEmpty()) { bar.visibility = View.GONE; return }
        bar.visibility = View.VISIBLE
        locBtn.visibility = if (selected.size == 1) View.VISIBLE else View.GONE
        barText.text = "${selected.size} selected • ${fmtSize(selected.sumOf { it.size })}"
    }

    // ---------------- overview ----------------
    private fun overview(t: Node) {
        val used = total - free
        val hidden = (used - t.size).coerceAtLeast(0)
        val frac = if (total > 0) used.toFloat() / total else 0f

        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(18), dp(16), dp(18))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF24407A.toInt(), 0xFF4A2A7A.toInt()))
                .apply { cornerRadius = dpf(24f) }
        }
        val g = GaugeView(this)
        g.frac = frac; g.label = "${(frac * 100).toInt()}%"; g.sub = "used"; g.play()
        hero.addView(g, LinearLayout.LayoutParams(dp(190), dp(190)))
        val stats = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        stats.addView(stat("Total", fmtSize(total), Pal.text), LinearLayout.LayoutParams(0, -2, 1f))
        stats.addView(stat("Used", fmtSize(used), Pal.warn), LinearLayout.LayoutParams(0, -2, 1f))
        stats.addView(stat("Free", fmtSize(free), Pal.good), LinearLayout.LayoutParams(0, -2, 1f))
        hero.addView(stats, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        box.addView(hero, lpCard())

        val catSlices = catNames.filter { (cats[it] ?: 0L) > 0L }.sortedByDescending { cats[it] ?: 0L }
            .map { Triple(it, cats[it] ?: 0L, Pal.catColor[it] ?: Pal.accent) }
        val slices: List<Triple<String, Long, Int>> =
            catSlices + listOf(Triple("Apps & system", hidden, Pal.appsColor), Triple("Free", free, Pal.freeColor))
        card {
            addView(tv("Storage map", 16f, Pal.text, true))
            val sb = StackedBarView(context)
            sb.data = slices.map { Pair(it.second, it.third) }
            sb.play()
            addView(sb, LinearLayout.LayoutParams(-1, dp(18)).apply { topMargin = dp(10); bottomMargin = dp(10) })
            slices.forEach { addView(legendRow(it.third, it.first, fmtSize(it.second) + "  •  " + pct(it.second, total))) }
        }

        section("Why is my storage low?")
        insights(t, used, hidden).forEach { ins ->
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(Pal.card, 16f)
                setPadding(0, 0, dp(12), 0)
            }
            r.addView(View(this).apply { background = rounded(ins.second, 4f) }, LinearLayout.LayoutParams(dp(5), dp(52)))
            r.addView(tv(ins.first, 22f, Pal.text, false).apply { setPadding(dp(12), 0, dp(10), 0) })
            r.addView(tv(ins.third, 13f, Pal.text, false).apply { setPadding(0, dp(10), 0, dp(10)) }, LinearLayout.LayoutParams(0, -2, 1f))
            box.addView(r, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }

        section("Biggest files")
        val top = bigFiles.take(5)
        val max = top.firstOrNull()?.size ?: 1L
        top.forEach { box.addView(nodeRow(it, max, true), rowLp()) }
        button("See all large files") { tab = Tab.FILES; sortKey = SortKey.SIZE; sortAsc = false; render(true) }
        button("Rescan") { tree = null; selected.clear(); startScan() }
    }

    private fun insights(t: Node, used: Long, hidden: Long): List<Triple<String, Int, String>> {
        val out = ArrayList<Triple<String, Int, String>>()
        val freePct = if (total > 0) free * 100 / total else 0
        if (freePct < 10) out.add(Triple("🚨", Pal.bad, "Only $freePct% free. Phones slow down and can't update apps below about 10%."))
        else if (freePct < 20) out.add(Triple("⚠️", Pal.warn, "$freePct% free. Space is getting tight."))
        else out.add(Triple("✅", Pal.good, "$freePct% of your storage is free."))
        val topCat = cats.entries.maxByOrNull { it.value }
        if (topCat != null) out.add(Triple(catEmoji[topCat.key] ?: "🗂️", Pal.accent, "Biggest file type: ${topCat.key}, ${fmtSize(topCat.value)} (${pct(topCat.value, used)} of used space)."))
        if (hidden > used / 4) out.add(Triple("📱", Pal.warn, "Apps, app data and system take ${fmtSize(hidden)} (${pct(hidden, used)} of used). Check the Apps tab."))
        if (cacheTotal > 500L * 1024 * 1024) out.add(Triple("🧹", Pal.warn, "Apps hold ${fmtSize(cacheTotal)} of cache. Clearing it is safe."))
        val big = bigFiles.take(5).sumOf { it.size }
        if (big > 0) out.add(Triple("📦", Pal.accent, "Your 5 largest files use ${fmtSize(big)}. Delete or move them first."))
        val dl = t.children.firstOrNull { it.name == "Download" }
        if (dl != null && dl.size > 500L * 1024 * 1024) out.add(Triple("⬇️", Pal.warn, "Download folder is ${fmtSize(dl.size)}. Old APKs and zips pile up here."))
        val wa = t.children.firstOrNull { it.name.contains("WhatsApp", true) }
        if (wa != null && wa.size > (1L shl 30)) out.add(Triple("💬", Pal.warn, "WhatsApp media is ${fmtSize(wa.size)}. Clean it from WhatsApp > Storage."))
        val installed = packageManager.getInstalledApplications(0).map { it.packageName }.toSet()
        val orphan = deep.filter { it.first.substringAfterLast('/') !in installed }.sumOf { it.second }
        if (orphan > 100L * 1024 * 1024) out.add(Triple("👻", Pal.bad, "Leftover data from uninstalled apps: ${fmtSize(orphan)}. Delete it in the Shizuku tab."))
        return out
    }

    // ---------------- categories ----------------
    private fun categories(t: Node) {
        val sel = selectedCat
        if (sel != null) { categoryDetail(sel); return }
        val data = catNames.filter { (cats[it] ?: 0L) > 0L }.map { Triple(it, cats[it] ?: 0L, Pal.catColor[it] ?: Pal.accent) }
        card {
            addView(tv("What's using your files", 16f, Pal.text, true))
            val d = DonutView(context)
            d.data = data; d.center1 = fmtSize(t.size); d.center2 = "in files"; d.play()
            addView(d, LinearLayout.LayoutParams(-1, dp(230)).apply { topMargin = dp(8) })
        }
        val max = (cats.values.maxOrNull() ?: 1L).coerceAtLeast(1L)
        catNames.sortedByDescending { cats[it] ?: 0L }.forEach { name ->
            val size = cats[name] ?: 0L
            val color = Pal.catColor[name] ?: Pal.accent
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(Pal.card, 18f)
                setPadding(dp(12), dp(12), dp(14), dp(12))
                setOnClickListener { selectedCat = name; sortKey = SortKey.SIZE; sortAsc = false; render(true) }
            }
            r.addView(tv(catEmoji[name] ?: "🗂️", 24f, Pal.text, false).apply {
                gravity = Gravity.CENTER; background = rounded(Pal.alpha(color, 0x33), 14f)
            }, LinearLayout.LayoutParams(dp(52), dp(52)))
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, dp(8), 0) }
            col.addView(tv(name, 15f, Pal.text, true))
            col.addView(tv("${catCount[name] ?: 0} files  •  ${fmtSize(size)}  •  ${pct(size, t.size)}", 12f, Pal.sub, false))
            col.addView(progress(size.toFloat() / max, color), LinearLayout.LayoutParams(-1, dp(6)).apply { topMargin = dp(8) })
            r.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            r.addView(tv("›", 22f, Pal.sub, false))
            box.addView(r, rowLp())
        }
    }

    private fun categoryDetail(cat: String) {
        val files = catFiles[cat] ?: emptyList()
        val size = cats[cat] ?: 0L
        val color = Pal.catColor[cat] ?: Pal.accent
        box.addView(chip("← Categories", false) { selectedCat = null; render(true) }, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(10) })
        val ext = files.groupBy { it.name.substringAfterLast('.', "?").lowercase() }
            .map { Pair(it.key, it.value.sumOf { n -> n.size }) }
            .sortedByDescending { it.second }.take(6)
        card {
            val head = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            head.addView(tv(catEmoji[cat] ?: "🗂️", 30f, Pal.text, false).apply {
                gravity = Gravity.CENTER; background = rounded(Pal.alpha(color, 0x33), 16f)
            }, LinearLayout.LayoutParams(dp(60), dp(60)))
            val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, 0, 0) }
            col.addView(tv(cat, 18f, Pal.text, true))
            col.addView(tv("${files.size} files  •  ${fmtSize(size)}", 13f, Pal.sub, false))
            head.addView(col)
            addView(head)
            val sb = StackedBarView(context)
            sb.data = ext.mapIndexed { i, e -> Pair(e.second, Pal.at(i)) }
            sb.play()
            addView(sb, LinearLayout.LayoutParams(-1, dp(14)).apply { topMargin = dp(14); bottomMargin = dp(8) })
            ext.forEachIndexed { i, e -> addView(legendRow(Pal.at(i), "." + e.first, fmtSize(e.second))) }
        }
        sortBar(listOf(SortKey.SIZE, SortKey.NAME, SortKey.DATE))
        val sorted = files.sortedWith(cmp<Node>({ it.size }, { it.name }, { it.modified })).take(100)
        sorted.forEach { box.addView(nodeRow(it, size.coerceAtLeast(1L), true), rowLp()) }
        if (files.size > 100) box.addView(tv("Showing 100 of ${files.size}", 12f, Pal.sub, false))
    }

    // ---------------- apps ----------------
    private fun appsTab() {
        if (!hasUsageAccess()) {
            card {
                addView(tv("Grant usage access to see per-app sizes and cache.", 14f, Pal.text, false))
                button("Grant usage access", this) { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
            }
            return
        }
        if (apps.isEmpty()) { card { addView(tv("Loading apps…", 14f, Pal.sub, false)) }; return }
        val totalApps = apps.sumOf { it.size }
        val topApps = apps.sortedByDescending { it.size }.take(6)
        card {
            addView(tv("Apps use ${fmtSize(totalApps)}", 16f, Pal.text, true))
            addView(tv("${apps.size} apps  •  cache ${fmtSize(cacheTotal)}", 12f, Pal.sub, false))
            val sb = StackedBarView(context)
            sb.data = topApps.mapIndexed { i, a -> Pair(a.size, Pal.at(i)) }
            sb.play()
            addView(sb, LinearLayout.LayoutParams(-1, dp(16)).apply { topMargin = dp(10); bottomMargin = dp(8) })
            topApps.forEachIndexed { i, a -> addView(legendRow(Pal.at(i), a.label, fmtSize(a.size))) }
        }
        sortBar(listOf(SortKey.SIZE, SortKey.NAME, SortKey.DATE))
        val max = apps.maxOf { it.size }.coerceAtLeast(1L)
        apps.sortedWith(cmp<AppInfo>({ it.size }, { it.label }, { it.time })).take(80).forEach { a ->
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(Pal.card, 16f)
                setPadding(dp(10), dp(8), dp(12), dp(8))
                setOnClickListener { appActions(a) }
            }
            val icon = ImageView(this)
            try { icon.setImageDrawable(packageManager.getApplicationIcon(a.pkg)) } catch (e: Exception) { }
            r.addView(icon, LinearLayout.LayoutParams(dp(46), dp(46)))
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0) }
            col.addView(tv(a.label, 14f, Pal.text, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            col.addView(tv(fmtSize(a.size) + (if (a.time > 0) "  •  updated " + df.format(Date(a.time)) else ""), 12f, Pal.sub, false))
            col.addView(progress(a.size.toFloat() / max, Pal.accent), LinearLayout.LayoutParams(-1, dp(5)).apply { topMargin = dp(6) })
            r.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            box.addView(r, rowLp())
        }
    }

    private fun appActions(a: AppInfo) {
        val items = ArrayList<String>()
        items.add("App info")
        items.add("Uninstall")
        if (shz.state == ShizukuManager.State.READY) { items.add("Clear cache"); items.add("Clear data") }
        AlertDialog.Builder(this).setTitle(a.label).setItems(items.toTypedArray()) { _, w ->
            when (items[w]) {
                "App info" -> startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${a.pkg}")))
                "Uninstall" -> { appsDirty = true; startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${a.pkg}"))) }
                "Clear cache" -> runShell("pm clear --cache-only ${a.pkg}")
                "Clear data" -> confirm("Erase ALL data of ${a.label}? This can't be undone.") { runShell("pm clear ${a.pkg}") }
            }
        }.show()
    }

    // ---------------- folders ----------------
    private fun folders() {
        val cur = stack.last()
        card {
            addView(tv(cur.path, 12f, Pal.sub, false))
            addView(tv("${cur.children.size} items  •  ${fmtSize(cur.size)}", 16f, Pal.text, true))
            val actions = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            if (stack.size > 1) actions.addView(chip("⬆ Up", false) { stack.removeLast(); render(true) })
            actions.addView(chip("📂 Open in file manager", false) { openLocation(cur) })
            addView(actions, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
        }
        val items = cur.children.filter { it.size > 0 }.sortedByDescending { it.size }.take(24)
            .mapIndexed { i, n -> TreemapView.Item((if (n.isDir) "📁 " else "") + n.name, fmtSize(n.size), n.size, Pal.at(i), n) }
        if (items.isNotEmpty()) {
            card {
                addView(tv("Folder map (tap to open)", 14f, Pal.text, true))
                val tm = TreemapView(context)
                tm.items = items
                tm.onTap = { item ->
                    val n = item.tag as Node
                    if (n.isDir) { stack.addLast(n); render(true) } else toast(n.name + " • " + fmtSize(n.size))
                }
                addView(tm, LinearLayout.LayoutParams(-1, dp(260)).apply { topMargin = dp(8) })
            }
        }
        sortBar(listOf(SortKey.SIZE, SortKey.NAME, SortKey.DATE))
        cur.children.sortedWith(cmp<Node>({ it.size }, { it.name }, { it.modified })).take(100)
            .forEach { box.addView(nodeRow(it, cur.size.coerceAtLeast(1L), false), rowLp()) }
    }

    // ---------------- files ----------------
    private fun filesTab() {
        val labels = listOf("All") + catNames
        chipBar("Type", labels, { labels[it] == filterCat }) { filterCat = labels[it]; render(true) }
        sortBar(listOf(SortKey.SIZE, SortKey.NAME, SortKey.DATE))
        val list = if (filterCat == "All") bigFiles else bigFiles.filter { category(it.name) == filterCat }
        card {
            addView(tv("${list.size} files over 1 MB", 16f, Pal.text, true))
            addView(tv("Total ${fmtSize(list.sumOf { it.size })}. Tap to select, then delete.", 12f, Pal.sub, false))
        }
        val max = list.maxOfOrNull { it.size }?.coerceAtLeast(1L) ?: 1L
        list.sortedWith(cmp<Node>({ it.size }, { it.name }, { it.modified })).take(150)
            .forEach { box.addView(nodeRow(it, max, true), rowLp()) }
    }

    // ---------------- shared rows ----------------
    private fun nodeRow(n: Node, max: Long, showPath: Boolean): View {
        val isSel = n in selected
        val cat = if (n.isDir) "Folder" else category(n.name)
        val color = if (n.isDir) Pal.accent else (Pal.catColor[cat] ?: Pal.accent)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(12), dp(8))
            background = rounded(if (isSel) 0xFF264A7A.toInt() else Pal.card, 16f)
        }
        row.addView(thumb(n, cat, color), LinearLayout.LayoutParams(dp(48), dp(48)))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, dp(8), 0) }
        col.addView(tv(n.name, 14f, Pal.text, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE })
        col.addView(tv(fmtSize(n.size) + (if (n.modified > 0) "  •  " + df.format(Date(n.modified)) else ""), 12f, Pal.sub, false))
        if (showPath) col.addView(tv(n.path.removePrefix("/storage/emulated/0/"), 11f, Pal.sub, false).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.START })
        col.addView(progress((n.size.toFloat() / max).coerceIn(0.02f, 1f), color), LinearLayout.LayoutParams(-1, dp(5)).apply { topMargin = dp(6) })
        row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        if (selected.isNotEmpty()) {
            row.addView(tv(if (isSel) "✓" else "", 14f, Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                background = if (isSel) rounded(Pal.accent, 12f)
                else GradientDrawable().apply { setStroke(dp(2), Pal.sub); cornerRadius = dpf(12f) }
            }, LinearLayout.LayoutParams(dp(24), dp(24)))
        }
        row.setOnClickListener {
            if (selected.isEmpty() && n.isDir && tab == Tab.FOLDERS) { stack.addLast(n); render(true) } else toggle(n)
        }
        row.setOnLongClickListener { toggle(n); true }
        return row
    }

    private fun toggle(n: Node) {
        if (!selected.add(n)) selected.remove(n)
        render()
    }

    private fun thumb(n: Node, cat: String, color: Int): View {
        if (cat == "Images" || cat == "Videos") {
            val iv = ImageView(this)
            iv.scaleType = ImageView.ScaleType.CENTER_CROP
            iv.background = rounded(Pal.card2, 12f)
            iv.outlineProvider = ViewOutlineProvider.BACKGROUND
            iv.clipToOutline = true
            Thumbs.load(n.path, iv, cat == "Videos")
            return iv
        }
        val emoji = if (n.isDir) "📁" else (catEmoji[cat] ?: "🗂️")
        return tv(emoji, 22f, Pal.text, false).apply {
            gravity = Gravity.CENTER
            background = rounded(Pal.alpha(color, 0x33), 12f)
        }
    }

    private fun <T> cmp(size: (T) -> Long, name: (T) -> String, date: (T) -> Long): Comparator<T> {
        val c: Comparator<T> = when (sortKey) {
            SortKey.SIZE -> compareBy<T> { size(it) }
            SortKey.NAME -> compareBy<T> { name(it).lowercase() }
            SortKey.DATE -> compareBy<T> { date(it) }
        }
        return if (sortAsc) c else c.reversed()
    }

    private fun sortBar(keys: List<SortKey>) {
        val labels = keys.map { it.label + (if (it == sortKey) (if (sortAsc) " ↑" else " ↓") else "") }
        chipBar("Sort", labels, { keys[it] == sortKey }) {
            val k = keys[it]
            if (k == sortKey) sortAsc = !sortAsc else { sortKey = k; sortAsc = (k == SortKey.NAME) }
            render()
        }
    }

    // ---------------- open location + about ----------------
    private fun openLocation(n: Node) {
        val base = Environment.getExternalStorageDirectory().absolutePath
        val dir = if (n.isDir) n.path else (File(n.path).parent ?: n.path)
        if (dir.startsWith(base)) {
            val docId = "primary:" + dir.removePrefix(base).trimStart('/')
            val uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", docId)
            val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
            try { startActivity(i); return } catch (e: Exception) { }
        }
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("path", dir))
        toast("Couldn't open a file manager. Path copied:\n$dir")
    }

    private fun aboutTab() {
        val ver = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "" }
        card {
            gravity = Gravity.CENTER_HORIZONTAL
            val d = DonutView(context)
            d.data = listOf(Triple("a", 140L, Pal.series[0]), Triple("b", 90L, Pal.series[1]), Triple("c", 70L, Pal.series[2]), Triple("d", 60L, Pal.series[3]))
            d.play(1200)
            addView(d, LinearLayout.LayoutParams(dp(130), dp(130)))
            addView(tv("Storage Analyzer", 22f, Pal.text, true).apply { gravity = Gravity.CENTER; setPadding(0, dp(10), 0, 0) })
            addView(tv("Version $ver", 12f, Pal.sub, false).apply { gravity = Gravity.CENTER })
            addView(tv("Built by Saqib Pmt\nwith help of Claude", 16f, Pal.accent, true).apply { gravity = Gravity.CENTER; setPadding(0, dp(14), 0, dp(6)) })
            addView(tv("Find what is using your storage, then clean it up.", 13f, Pal.sub, false).apply { gravity = Gravity.CENTER })
        }
        card {
            addView(tv("What it can do", 15f, Pal.text, true))
            listOf(
                "Scan all folders and file types",
                "Sort by size, name or date",
                "Select and delete files",
                "Open a file's folder in your file manager",
                "Per-app sizes, cache and uninstall",
                "Hidden Android/data folders via Shizuku"
            ).forEach { addView(tv("•  $it", 13f, Pal.sub, false).apply { setPadding(0, dp(4), 0, 0) }) }
        }
        card {
            addView(tv("Privacy", 15f, Pal.text, true))
            addView(tv("This app has no internet permission. Nothing leaves your phone.", 13f, Pal.sub, false).apply { setPadding(0, dp(4), 0, 0) })
        }
    }

    // ---------------- ui helpers ----------------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun dpf(v: Float) = v * resources.displayMetrics.density
    private fun rounded(color: Int, r: Float) = GradientDrawable().apply { setColor(color); cornerRadius = dpf(r) }
    private fun pct(v: Long, of: Long) = if (of > 0) String.format(Locale.US, "%.1f%%", v * 100.0 / of) else "0%"
    private fun fmt(b: Long) = fmtSize(b)
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun lpCard() = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
    private fun rowLp() = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }

    private fun tv(s: String, size: Float, color: Int, bold: Boolean) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun card(build: LinearLayout.() -> Unit) {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Pal.card, 18f)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        c.build()
        box.addView(c, lpCard())
    }

    private fun section(s: String) = box.addView(tv(s, 18f, Pal.text, true).apply { setPadding(0, dp(14), 0, dp(8)) })
    private fun note(s: String, bold: Boolean = false, color: Int = Pal.sub) =
        box.addView(tv(s, 13f, color, bold).apply { setPadding(0, dp(3), 0, dp(6)) })

    private fun button(label: String, parent: ViewGroup = box, onClick: () -> Unit) {
        val b = TextView(this).apply {
            text = label; gravity = Gravity.CENTER; textSize = 14f
            setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            background = rounded(Pal.accent, 14f)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnClickListener { onClick() }
        }
        parent.addView(b, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6); bottomMargin = dp(6) })
    }

    private fun pill(label: String, color: Int, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = 13f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
        background = rounded(color, 18f)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) }
        setOnClickListener { onClick() }
    }

    private fun chip(label: String, active: Boolean, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = 13f
        setTextColor(if (active) Color.WHITE else Pal.sub)
        typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        background = rounded(if (active) Pal.accent else Pal.card, 20f)
        setPadding(dp(14), dp(7), dp(14), dp(7))
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) }
        setOnClickListener { onClick() }
    }

    private fun chipBar(prefix: String?, labels: List<String>, active: (Int) -> Boolean, onClick: (Int) -> Unit) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        if (prefix != null) row.addView(tv(prefix, 13f, Pal.sub, false).apply { setPadding(0, 0, dp(10), 0) })
        labels.forEachIndexed { i, l -> row.addView(chip(l, active(i)) { onClick(i) }) }
        val hs = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) }
        box.addView(hs, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    }

    private fun legendRow(color: Int, name: String, value: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(4), 0, dp(4))
        addView(View(context).apply { background = rounded(color, 10f) }, LinearLayout.LayoutParams(dp(10), dp(10)).apply { rightMargin = dp(10) })
        addView(tv(name, 13f, Pal.text, false).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(tv(value, 12f, Pal.sub, false))
    }

    private fun stat(label: String, value: String, color: Int): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        addView(tv(value, 16f, color, true))
        addView(tv(label, 12f, 0xFFB8C4DC.toInt(), false))
    }

    private fun progress(frac: Float, color: Int): View {
        val track = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; background = rounded(Pal.card2, 4f) }
        track.addView(View(this).apply { background = rounded(color, 4f) }, LinearLayout.LayoutParams(0, -1, frac.coerceIn(0.01f, 1f)))
        track.addView(View(this), LinearLayout.LayoutParams(0, -1, (1f - frac).coerceIn(0f, 0.99f)))
        return track
    }

    private fun row(name: String, sub: String, frac: Float, onClick: (() -> Unit)? = null) {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = rounded(Pal.card, 14f)
        }
        r.addView(tv(name, 14f, Pal.text, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE })
        r.addView(tv(sub, 12f, Pal.sub, false).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.START })
        r.addView(progress(frac, Pal.accent), LinearLayout.LayoutParams(-1, dp(5)).apply { topMargin = dp(6) })
        if (onClick != null) r.setOnClickListener { onClick() }
        box.addView(r, rowLp())
    }

    // ---------------- Shizuku ----------------
    private var deep: List<Pair<String, Long>> = emptyList()
    private var deepRoot: List<Pair<String, Long>> = emptyList()
    private var diskText = ""
    private var deepBusy = false
    private val termView by lazy {
        TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 11f; setTextIsSelectable(true); setTextColor(Pal.text) }
    }
    private val termInput by lazy {
        EditText(this).apply {
            hint = "shell command, e.g. df -h"; setSingleLine(); textSize = 13f
            typeface = Typeface.MONOSPACE; setTextColor(Pal.text); setHintTextColor(Pal.sub)
            background = rounded(Pal.card, 12f); setPadding(dp(12), dp(10), dp(12), dp(10))
        }
    }

    private fun confirm(msg: String, go: () -> Unit) {
        AlertDialog.Builder(this).setMessage(msg).setPositiveButton("Yes") { _, _ -> go() }.setNegativeButton("Cancel", null).show()
    }

    private fun appLabel(pkg: String): String = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) { "$pkg (uninstalled)" }

    private fun shizukuSection() {
        when (shz.state) {
            ShizukuManager.State.NOT_RUNNING -> card {
                addView(tv("Shizuku isn't running. Start it (Wireless debugging or root), then return here.", 14f, Pal.text, false))
                button("Open Shizuku", this) {
                    val i = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                    if (i != null) startActivity(i) else toast("Shizuku app not installed")
                }
                button("Retry", this) { shz.refresh() }
            }
            ShizukuManager.State.NO_PERMISSION -> card {
                addView(tv("Shizuku is running. Allow this app to use it.", 14f, Pal.text, false))
                button("Grant Shizuku permission", this) { shz.requestPermission() }
            }
            ShizukuManager.State.CONNECTING -> card { addView(tv("Connecting to Shizuku…", 14f, Pal.sub, false)) }
            ShizukuManager.State.READY -> {
                card {
                    addView(tv("Connected as ${if (shz.uid == 0) "root" else "shell (adb)"}", 15f, Pal.good, true))
                    button(if (deepBusy) "Scanning…" else "Deep scan hidden folders", this) { if (!deepBusy) deepScan() }
                    button("Trim all app caches", this) { confirm("Clear cache of every app?") { runShell("pm trim-caches 999999999999") } }
                }
                if (diskText.isNotEmpty()) card {
                    addView(tv("System breakdown", 15f, Pal.text, true))
                    addView(tv(diskText, 12f, Pal.sub, false))
                }
                if (deep.isNotEmpty()) {
                    section("Android/data, obb & media")
                    note("Tap an entry to clear its cache, erase data or delete the folder.")
                    deepRows(deep, true)
                }
                if (deepRoot.isNotEmpty()) {
                    section("System & app internals (root)")
                    deepRows(deepRoot, false)
                }
                section("Terminal")
                (termInput.parent as? ViewGroup)?.removeView(termInput)
                (termView.parent as? ViewGroup)?.removeView(termView)
                box.addView(termInput, rowLp())
                button("Run") {
                    val c = termInput.text.toString().trim()
                    if (c.isNotEmpty()) {
                        termView.text = "\$ $c\n…"
                        shz.exec(c) { termView.text = "\$ $c\n$it" }
                    }
                }
                box.addView(termView)
            }
        }
    }

    private fun deepRows(list: List<Pair<String, Long>>, isApp: Boolean) {
        val max = list.firstOrNull()?.second?.coerceAtLeast(1L) ?: 1L
        list.take(30).forEach { (path, size) ->
            val pkg = path.substringAfterLast('/')
            val label = if (isApp) appLabel(pkg) else path
            row(label, fmt(size) + "  " + path.removePrefix("/sdcard/"), size.toFloat() / max) {
                if (isApp) entryActions(path, pkg, label) else toast(path)
            }
        }
    }

    private fun entryActions(path: String, pkg: String, label: String) {
        AlertDialog.Builder(this).setTitle(label).setItems(
            arrayOf("Clear cache only", "Erase all app data (pm clear)", "Delete this folder")
        ) { _, w ->
            when (w) {
                0 -> runShell("pm clear --cache-only $pkg")
                1 -> confirm("Erase ALL data of $label? This can't be undone.") { runShell("pm clear $pkg") }
                2 -> confirm("Permanently delete $path?") { runShell("rm -rf " + q(path)) }
            }
        }.show()
    }

    private fun runShell(cmd: String) {
        shz.exec(cmd) { out ->
            toast(out.trim().ifEmpty { "Done" }.take(200))
            if (tab == Tab.SHIZUKU) deepScan()
            reloadApps()
        }
    }

    private fun deepScan() {
        deepBusy = true; render()
        val cmd = "du -sk /sdcard/Android/data/* /sdcard/Android/obb/* /sdcard/Android/media/* 2>/dev/null | sort -rn | head -60"
        shz.exec(cmd) { out ->
            deep = parseDu(out)
            shz.exec("dumpsys diskstats | grep -E 'Free|Size'") { d ->
                diskText = parseDisk(d)
                if (shz.uid == 0) {
                    shz.exec("du -sk /data/data/* /data/app/*/* /data/dalvik-cache /data/system /data/misc 2>/dev/null | sort -rn | head -40") { r ->
                        deepRoot = parseDu(r); deepBusy = false; render()
                    }
                } else { deepBusy = false; render() }
            }
        }
    }

    private fun parseDu(out: String): List<Pair<String, Long>> = out.lines().mapNotNull { l ->
        val i = l.indexOfFirst { it == ' ' || it == '\t' }
        if (i <= 0) null else l.substring(0, i).toLongOrNull()?.let { kb -> l.substring(i).trim() to kb * 1024 }
    }

    private fun parseDisk(out: String): String {
        val re = Regex("^\\s*([A-Za-z -]*Size): (\\d+)\\s*$")
        return out.lines().mapNotNull { l ->
            val m = re.find(l)
            if (m != null) "${m.groupValues[1]}: ${fmt(m.groupValues[2].toLong())}"
            else if (l.contains("Free") && l.length < 120) l.trim() else null
        }.take(16).joinToString("\n")
    }
}
