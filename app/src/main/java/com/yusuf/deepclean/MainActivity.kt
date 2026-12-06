package com.yusuf.deepclean

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.Settings
import android.text.format.Formatter
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.security.MessageDigest

data class Item(
    val path: String,
    val size: Long,
    val shell: Boolean = false,
    val contentsOnly: Boolean = false
)

class MainActivity : Activity() {

    companion object {
        const val SHIZUKU_REQ = 77

        const val C_CACHE = "Cache & thumbnail"
        const val C_APPCACHE = "Cache aplikasi lain (Android/data)"
        const val C_ORPHAN = "Sisa aplikasi terhapus (Android/data & obb)"
        const val C_TEMP = "File sementara (.tmp, .log, .bak)"
        const val C_APK = "APK sisa"
        const val C_DUP = "File duplikat"
        const val C_EMPTY = "Folder kosong"
        const val C_LARGE = "File besar >100MB (pilih manual)"
        const val C_UNKNOWN = "Folder tidak dikenal (pilih manual)"

        val AUTO = listOf(C_CACHE, C_APPCACHE, C_ORPHAN, C_TEMP, C_APK, C_DUP, C_EMPTY)
        val MANUAL = listOf(C_LARGE, C_UNKNOWN)

        val CACHE_DIRS = setOf("cache", ".cache", ".thumbnails", "thumbnails", "thumbs", ".thumbs")
        val TEMP_EXT = setOf("tmp", "temp", "log", "bak", "old", "chk", "dmp", "crdownload", "part")
        val KNOWN_DIRS = setOf(
            "android", "dcim", "download", "downloads", "pictures", "music", "movies",
            "documents", "alarms", "notifications", "podcasts", "ringtones", "audiobooks",
            "recordings", "lost.dir"
        )
        const val DUP_MIN = 50L * 1024L
        const val LARGE_MIN = 100L * 1024L * 1024L
        val PKG_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    }

    private class Collected {
        val cache = mutableListOf<Item>()
        val temp = mutableListOf<Item>()
        val apk = mutableListOf<Item>()
        val others = mutableListOf<File>()
        val large = mutableListOf<Item>()
        val emptyDirs = mutableListOf<File>()
    }

    private lateinit var tvStorage: TextView
    private lateinit var tvMode: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvTotal: TextView
    private lateinit var listBox: LinearLayout
    private val actionButtons = mutableListOf<Button>()
    private val checks = LinkedHashMap<String, CheckBox>()
    private val manualSel = HashMap<String, BooleanArray>()
    private var cats: LinkedHashMap<String, MutableList<Item>> = LinkedHashMap()

    @Volatile
    private var busy = false

    @Volatile
    private var shellNote = ""

    private val permListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        runOnUiThread { refreshHeader() }
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        try {
            Shizuku.addRequestPermissionResultListener(permListener)
        } catch (_: Throwable) {
        }
        refreshHeader()
    }

    override fun onResume() {
        super.onResume()
        refreshHeader()
    }

    override fun onDestroy() {
        try {
            Shizuku.removeRequestPermissionResultListener(permListener)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    // ---------------------------------------------------------------- UI

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun fmt(bytes: Long): String = Formatter.formatFileSize(this, bytes)

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun buildUi() {
        val pad = dp(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val title = TextView(this).apply {
            text = "Deep Clean"
            textSize = 24f
        }
        root.addView(title)

        tvStorage = TextView(this).apply { textSize = 15f }
        tvMode = TextView(this).apply { textSize = 15f }
        tvStatus = TextView(this).apply {
            textSize = 14f
            text = "Siap. Tekan Scan Mendalam."
        }
        tvTotal = TextView(this).apply {
            textSize = 16f
            text = "Terpilih: 0 B"
        }
        root.addView(tvStorage)
        root.addView(tvMode)
        root.addView(tvStatus)

        addButton(root, "Scan Mendalam") { doScan() }
        addButton(root, "Aktifkan Shizuku (akses Android/data)") { activateShizuku() }

        listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(
            listBox,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        root.addView(tvTotal)
        addButton(root, "Bersihkan Terpilih") { doClean() }
        addButton(root, "Bersihkan Cache Semua Aplikasi (tanpa root)") { doBoost() }

        val sv = ScrollView(this)
        sv.addView(root)
        setContentView(sv)
    }

    private fun addButton(parent: LinearLayout, text: String, onClick: () -> Unit) {
        val b = Button(this)
        b.text = text
        b.isAllCaps = false
        b.setOnClickListener { onClick() }
        parent.addView(
            b,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        actionButtons.add(b)
    }

    private fun setBusy(b: Boolean) {
        busy = b
        actionButtons.forEach { it.isEnabled = !b }
    }

    private fun status(msg: String) {
        runOnUiThread { tvStatus.text = msg }
    }

    private fun refreshHeader() {
        val root = Environment.getExternalStorageDirectory()
        val total = root.totalSpace
        val free = root.usableSpace
        val used = total - free
        tvStorage.text = "Penyimpanan: terpakai ${fmt(used)} dari ${fmt(total)} • bebas ${fmt(free)}"
        tvMode.text = if (shizukuReady()) {
            "Mode: Shizuku AKTIF (akses Android/data)"
        } else {
            "Mode: Shizuku tidak aktif"
        }
    }

    private fun render() {
        listBox.removeAllViews()
        checks.clear()
        if (cats.isNotEmpty()) {
            for (name in AUTO) {
                val items = cats[name] ?: continue
                val cb = CheckBox(this)
                cb.text = "$name\n${items.size} item • ${fmt(items.sumOf { it.size })}"
                cb.isChecked = true
                cb.setOnCheckedChangeListener { _, _ -> updateTotal() }
                checks[name] = cb
                listBox.addView(cb)
            }
            for (name in MANUAL) {
                val items = cats[name] ?: continue
                val sel = manualSel[name]
                val count = sel?.count { it } ?: 0
                val b = Button(this)
                b.isAllCaps = false
                b.text = "$name\n${items.size} item • dipilih $count"
                b.setOnClickListener { showManual(name) }
                listBox.addView(
                    b,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                )
            }
        }
        updateTotal()
    }

    private fun showManual(name: String) {
        val items = cats[name]
        if (items.isNullOrEmpty()) {
            toast("Tidak ada item")
            return
        }
        val labels = items.map { "${File(it.path).name}  (${fmt(it.size)})\n${it.path}" }.toTypedArray<CharSequence>()
        val checked = manualSel[name] ?: BooleanArray(items.size).also { manualSel[name] = it }
        AlertDialog.Builder(this)
            .setTitle(name)
            .setMultiChoiceItems(labels, checked) { _, index, isChecked -> checked[index] = isChecked }
            .setPositiveButton("OK") { _, _ -> render() }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun selectedItems(): List<Item> {
        val out = LinkedHashMap<String, Item>()
        for (n in AUTO) {
            if (checks[n]?.isChecked == true) {
                cats[n]?.forEach { out["${it.shell}|${it.path}"] = it }
            }
        }
        for (n in MANUAL) {
            val sel = manualSel[n] ?: continue
            val items = cats[n] ?: continue
            items.forEachIndexed { i, item ->
                if (i < sel.size && sel[i]) out["${item.shell}|${item.path}"] = item
            }
        }
        return out.values.toList()
    }

    private fun updateTotal() {
        val items = selectedItems()
        tvTotal.text = "Terpilih: ${items.size} item • ${fmt(items.sumOf { it.size })}"
    }

    // ---------------------------------------------------------------- permissions / Shizuku

    private fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager() else true

    private fun requestAllFilesAccess() {
        toast("Izinkan akses semua file untuk Deep Clean, lalu kembali dan scan lagi")
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            }
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (_: Throwable) {
            }
        }
    }

    private fun shizukuReady(): Boolean = try {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    private fun activateShizuku() {
        val alive = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        if (!alive) {
            toast("Shizuku belum terpasang atau belum berjalan")
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")))
            } catch (_: Throwable) {
            }
            return
        }
        val granted = try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
        if (!granted) {
            try {
                Shizuku.requestPermission(SHIZUKU_REQ)
            } catch (t: Throwable) {
                toast("Gagal meminta izin Shizuku: ${t.message}")
            }
        } else {
            toast("Shizuku sudah aktif")
            refreshHeader()
        }
    }

    // ---------------------------------------------------------------- shell

    private fun shQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun newShizukuProcess(cmd: String): Process {
        val m = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        )
        m.isAccessible = true
        return m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as Process
    }

    private fun exec(p: Process): Pair<Int, String> {
        val out = p.inputStream.bufferedReader().readText()
        val code = p.waitFor()
        return Pair(code, out)
    }

    /** Returns (exitCode, stdout) or null when neither Shizuku nor su is available. */
    private fun runShell(cmd: String): Pair<Int, String>? {
        val full = "$cmd 2>/dev/null"
        if (shizukuReady()) {
            try {
                return exec(newShizukuProcess(full))
            } catch (_: Throwable) {
            }
        }
        try {
            return exec(ProcessBuilder("su", "-c", full).start())
        } catch (_: Throwable) {
        }
        return null
    }

    private fun parseDu(out: String): List<Pair<String, Long>> = out.lines().mapNotNull { line ->
        val t = line.trim()
        val i = t.indexOfFirst { it.isWhitespace() }
        if (i <= 0) {
            null
        } else {
            val kb = t.substring(0, i).toLongOrNull()
            val p = t.substring(i).trim()
            if (kb == null || p.isEmpty()) null else Pair(p, kb * 1024L)
        }
    }

    private fun installed(pkg: String): Boolean = try {
        if (Build.VERSION.SDK_INT >= 33) {
            packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(pkg, 0)
        }
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    // ---------------------------------------------------------------- scanning

    private fun doScan() {
        if (busy) return
        if (!hasAllFilesAccess()) {
            requestAllFilesAccess()
            return
        }
        setBusy(true)
        status("Memindai penyimpanan…")
        Thread {
            val result = try {
                scanAll()
            } catch (_: Throwable) {
                null
            }
            runOnUiThread {
                if (result == null) {
                    status("Scan gagal")
                } else {
                    cats = result
                    manualSel.clear()
                    render()
                    val auto = AUTO.sumOf { n -> cats[n]?.sumOf { it.size } ?: 0L }
                    status("Scan selesai. Potensi ruang: ${fmt(auto)}." + shellNote)
                }
                setBusy(false)
                refreshHeader()
            }
        }.start()
    }

    private fun sizeOf(f: File): Long {
        if (Files.isSymbolicLink(f.toPath())) return 0L
        if (f.isFile) return f.length()
        var t = 0L
        f.listFiles()?.forEach { t += sizeOf(it) }
        return t
    }

    private fun walk(dir: File, top: Boolean, c: Collected): Boolean {
        val kids = dir.listFiles() ?: return false
        var empty = true
        for (k in kids) {
            if (Files.isSymbolicLink(k.toPath())) {
                empty = false
                continue
            }
            if (k.isDirectory) {
                if (top && k.name.equals("Android", ignoreCase = true)) {
                    empty = false
                    continue
                }
                if (k.name.lowercase() in CACHE_DIRS) {
                    c.cache.add(Item(k.path, sizeOf(k)))
                    empty = false
                    continue
                }
                if (!walk(k, false, c)) empty = false
            } else if (k.isFile) {
                empty = false
                val len = k.length()
                val ext = k.extension.lowercase()
                when {
                    ext in TEMP_EXT -> c.temp.add(Item(k.path, len))
                    ext == "apk" -> c.apk.add(Item(k.path, len))
                    len >= DUP_MIN -> c.others.add(k)
                }
                if (len >= LARGE_MIN) c.large.add(Item(k.path, len))
            } else {
                empty = false
            }
        }
        if (empty && !top) c.emptyDirs.add(dir)
        return empty
    }

    private fun sha1(f: File): String? = try {
        val md = MessageDigest.getInstance("SHA-1")
        FileInputStream(f).use { ins ->
            val buf = ByteArray(65536)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    } catch (_: Throwable) {
        null
    }

    private fun scanAll(): LinkedHashMap<String, MutableList<Item>> {
        val root = Environment.getExternalStorageDirectory()
        val out = LinkedHashMap<String, MutableList<Item>>()
        for (n in AUTO + MANUAL) out[n] = mutableListOf()

        val c = Collected()
        walk(root, true, c)

        // 1. Cache & thumbnail
        val cacheList = out[C_CACHE]!!
        cacheList.addAll(c.cache)
        cacheDir.listFiles()?.forEach { cacheList.add(Item(it.path, sizeOf(it))) }

        // 2 & 3. Shell based (Android/data, obb)
        status("Memindai Android/data…")
        shellNote = ""
        val cacheOut = runShell(
            "for d in /sdcard/Android/data/*/cache /sdcard/Android/data/*/code_cache; do [ -d \"\$d\" ] && du -sk \"\$d\"; done"
        )
        val orphanOut = runShell(
            "for d in /sdcard/Android/data/* /sdcard/Android/obb/*; do [ -d \"\$d\" ] && du -sk \"\$d\"; done"
        )
        if (cacheOut == null || orphanOut == null) {
            shellNote = " Android/data dilewati (Shizuku/su belum aktif)."
        } else {
            val appCache = out[C_APPCACHE]!!
            parseDu(cacheOut.second).forEach { (p, s) ->
                if (s > 0L) appCache.add(Item(p, s, shell = true, contentsOnly = true))
            }
            val orphans = out[C_ORPHAN]!!
            parseDu(orphanOut.second).forEach { (p, s) ->
                val name = p.substringAfterLast('/')
                if (PKG_REGEX.matches(name) && !installed(name)) {
                    orphans.add(Item(p, s, shell = true, contentsOnly = false))
                }
            }
        }

        // 4 & 5. Temp and APK
        out[C_TEMP]!!.addAll(c.temp)
        out[C_APK]!!.addAll(c.apk)

        // 6. Duplicates
        status("Mencari file duplikat…")
        val dup = out[C_DUP]!!
        val bySize = c.others.groupBy { it.length() }.filter { it.value.size > 1 }
        for ((size, list) in bySize) {
            val byHash = list.groupBy { sha1(it) }
            for ((hash, group) in byHash) {
                if (hash == null || group.size < 2) continue
                group.sortedBy { it.lastModified() }.drop(1).forEach { dup.add(Item(it.path, size)) }
            }
        }

        // 7. Empty folders, deepest first
        out[C_EMPTY]!!.addAll(
            c.emptyDirs.sortedByDescending { it.path.length }.map { Item(it.path, 0L) }
        )

        // 8. Large files (manual)
        out[C_LARGE]!!.addAll(c.large.sortedByDescending { it.size }.take(100))

        // 9. Unknown top-level folders (manual)
        val unknown = root.listFiles()?.filter {
            it.isDirectory &&
                !it.name.startsWith(".") &&
                it.name.lowercase() !in KNOWN_DIRS &&
                !Files.isSymbolicLink(it.toPath())
        }?.map { Item(it.path, sizeOf(it)) }?.sortedByDescending { it.size } ?: emptyList()
        out[C_UNKNOWN]!!.addAll(unknown)

        return out
    }

    // ---------------------------------------------------------------- cleaning

    private fun doClean() {
        if (busy) return
        if (!hasAllFilesAccess()) {
            requestAllFilesAccess()
            return
        }
        val items = selectedItems()
        if (items.isEmpty()) {
            toast("Tidak ada item terpilih. Lakukan Scan Mendalam dulu.")
            return
        }
        val total = items.sumOf { it.size }
        AlertDialog.Builder(this)
            .setTitle("Bersihkan Terpilih")
            .setMessage("Hapus ${items.size} item (${fmt(total)})? Tindakan ini tidak bisa dibatalkan.")
            .setPositiveButton("Hapus") { _, _ -> runClean(items) }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun runClean(items: List<Item>) {
        setBusy(true)
        status("Membersihkan…")
        Thread {
            val freed = try {
                deleteAll(items)
            } catch (_: Throwable) {
                0L
            }
            runOnUiThread {
                cats = LinkedHashMap()
                manualSel.clear()
                render()
                status("Selesai. Ruang dibebaskan: ${fmt(freed)}. Scan ulang untuk memperbarui daftar.")
                setBusy(false)
                refreshHeader()
            }
        }.start()
    }

    private fun deleteAll(items: List<Item>): Long {
        var freed = 0L
        val extRoot = Environment.getExternalStorageDirectory().canonicalPath
        val appCache = cacheDir.canonicalPath

        val local = items.filter { !it.shell }.sortedByDescending { it.path.length }
        for (item in local) {
            try {
                val f = File(item.path)
                if (!f.exists()) continue
                if (Files.isSymbolicLink(f.toPath())) continue
                val canon = f.canonicalPath
                val allowed = canon.startsWith("$extRoot/") || canon.startsWith("$appCache/")
                if (!allowed) continue
                if (f.isDirectory) f.deleteRecursively() else f.delete()
                if (!f.exists()) freed += item.size
            } catch (_: Throwable) {
            }
        }

        for (item in items.filter { it.shell }) {
            val p = item.path
            if (!p.startsWith("/sdcard/Android/") || p.contains("..") || p.length <= 20) continue
            val q = shQuote(p)
            val cmd = if (item.contentsOnly) {
                "find $q -mindepth 1 -maxdepth 1 -exec rm -rf -- {} +"
            } else {
                "rm -rf -- $q"
            }
            val r = runShell(cmd)
            if (r != null && r.first == 0) freed += item.size
        }
        return freed
    }

    // ---------------------------------------------------------------- boost

    private fun doBoost() {
        if (busy) return
        AlertDialog.Builder(this)
            .setTitle("Bersihkan Cache Semua Aplikasi")
            .setMessage(
                "Android akan diminta mengosongkan cache aplikasi agar ruang bebas bertambah. " +
                    "Cache aplikasi akan dibuat ulang saat dibutuhkan. Lanjutkan?"
            )
            .setPositiveButton("Lanjut") { _, _ -> runBoost() }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun runBoost() {
        setBusy(true)
        status("Mengosongkan cache semua aplikasi…")
        Thread {
            val root = Environment.getExternalStorageDirectory()
            val before = root.usableSpace
            val tmp = File(cacheDir, "boost.tmp")
            var note = ""
            try {
                val sm = getSystemService(StorageManager::class.java)
                val uuid = sm.getUuidForPath(cacheDir)
                val want = sm.getAllocatableBytes(uuid)
                FileOutputStream(tmp).use { out -> sm.allocateBytes(out.fd, want) }
            } catch (t: Throwable) {
                note = " (${t.message ?: t.javaClass.simpleName})"
            } finally {
                tmp.delete()
            }
            try {
                Thread.sleep(500)
            } catch (_: InterruptedException) {
            }
            val after = root.usableSpace
            val delta = after - before
            val sign = if (delta >= 0) "+" else "-"
            runOnUiThread {
                status("Boost selesai. Perubahan ruang bebas: $sign${fmt(Math.abs(delta))}.$note")
                setBusy(false)
                refreshHeader()
            }
        }.start()
    }
}
