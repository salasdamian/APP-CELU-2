package com.espaciolibre

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.app.usage.UsageStatsManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Process
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.Settings
import android.text.TextUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    data class Item(
        val title: String,
        val subtitle: String,
        val size: Long,
        val file: File? = null,
        val pkg: String? = null
    )

    companion object {
        const val DAY = 24L * 3600 * 1000
        const val LARGE_BYTES = 50L * 1024 * 1024
        const val MIN_DUP_BYTES = 1L * 1024 * 1024
        const val MSG_OLD_DAYS = 90
        const val UNUSED_DAYS = 60
    }

    private val rootDir: File = Environment.getExternalStorageDirectory()

    private var largeFiles: List<Item> = emptyList()
    private var dupFiles: List<Item> = emptyList()
    private var apkFiles: List<Item> = emptyList()
    private var msgFiles: List<Item> = emptyList()
    private var msgOldCount = 0
    private var msgOldTotal = 0L
    private var dupWasted = 0L
    private var apkTotal = 0L
    private var largeTotal = 0L

    private var scanned = false
    @Volatile private var scanning = false
    private var onHome = true
    private var statusView: TextView? = null

    // ---------- Ciclo de vida ----------

    override fun onResume() {
        super.onResume()
        if (onHome && !scanning) showHome()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!onHome) showHome() else super.onBackPressed()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            if (!onHome) showHome()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    // ---------- Helpers de UI ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun fmt(bytes: Long): String = Formatter.formatFileSize(this, bytes)

    private fun txt(s: String, sp: Float = 15f, bold: Boolean = false): TextView =
        TextView(this).apply {
            text = s
            textSize = sp
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(4), 0, dp(4))
        }

    private fun btn(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setOnClickListener { onClick() }
        }

    private fun date(ms: Long): String =
        SimpleDateFormat("dd/MM/yyyy", Locale.getDefault()).format(Date(ms))

    private fun shortPath(p: String): String = p.removePrefix(rootDir.path + "/")

    // ---------- Pantalla principal ----------

    private fun showHome() {
        onHome = true
        title = "Espacio Libre"
        actionBar?.setDisplayHomeAsUpEnabled(false)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }

        val total = rootDir.totalSpace
        val free = rootDir.usableSpace
        val used = total - free
        col.addView(txt("Almacenamiento interno", 18f, true))
        col.addView(txt("${fmt(used)} usados de ${fmt(total)} · ${fmt(free)} libres"))
        val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = if (total > 0) (used * 100 / total).toInt() else 0
        }
        col.addView(pb)

        col.addView(txt("", 8f))

        if (!Environment.isExternalStorageManager()) {
            col.addView(txt("Para analizar tus archivos necesito el permiso de \"Acceso a todos los archivos\". " +
                    "La app solo lee y lista: nunca borra nada.", 14f))
            col.addView(btn("🔓 Dar permiso de acceso a archivos") {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")))
                } catch (e: Exception) {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            })
        } else {
            val status = txt(
                when {
                    scanning -> "Analizando…"
                    scanned -> "Análisis completo. Tocá una categoría para ver la lista."
                    else -> "Tocá el botón para analizar (puede tardar uno o dos minutos)."
                }, 14f
            )
            statusView = status
            col.addView(status)
            col.addView(btn(if (scanned) "🔄 Volver a escanear" else "🔍 Escanear almacenamiento") {
                startScan()
            })

            if (scanned) {
                col.addView(btn("📦 Archivos grandes (+50 MB)\n${largeFiles.size} mostrados · ${fmt(largeTotal)}") {
                    showList("Archivos grandes",
                        "Los más pesados primero. Tocá uno para ver su ubicación y abrirlo; " +
                                "desde ahí podés borrarlo vos.", largeFiles)
                })
                col.addView(btn("👯 Duplicados probables\n${dupFiles.size} copias · ${fmt(dupWasted)} de más") {
                    showList("Duplicados probables",
                        "Se muestra la copia más nueva de cada grupo (la original más antigua no aparece). " +
                                "Se comparan tamaño y contenido parcial: confirmá antes de borrar.", dupFiles)
                })
                col.addView(btn("💬 WhatsApp / Telegram (+$MSG_OLD_DAYS días)\n$msgOldCount archivos · ${fmt(msgOldTotal)}") {
                    showList("WhatsApp / Telegram viejos",
                        "Archivos multimedia con más de $MSG_OLD_DAYS días (se muestran los 300 más pesados). " +
                                "Los backups de chats no se incluyen.", msgFiles)
                })
                col.addView(btn("🤖 APKs sueltos\n${apkFiles.size} archivos · ${fmt(apkTotal)}") {
                    showList("APKs sueltos",
                        "Instaladores que probablemente ya no necesitás.", apkFiles)
                })
            }
        }

        col.addView(txt("", 8f))
        col.addView(btn("📱 Apps: tamaño y último uso") { showApps() })
        col.addView(btn("⚡ Consejos de rendimiento") { showTips() })

        setContentView(ScrollView(this).apply { addView(col) })
    }

    // ---------- Escaneo ----------

    private fun startScan() {
        if (scanning) return
        scanning = true
        statusView?.text = "Analizando…"
        Thread {
            try {
                scan { msg -> runOnUiThread { statusView?.text = msg } }
                scanned = true
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Error al escanear: ${e.message}", Toast.LENGTH_LONG).show() }
            }
            scanning = false
            runOnUiThread { if (onHome) showHome() }
        }.start()
    }

    private fun msgApp(path: String): String = when {
        path.contains("org.telegram") || path.contains("/Telegram/") -> "Telegram"
        path.contains("w4b") -> "WhatsApp Business"
        else -> "WhatsApp"
    }

    private fun isMessaging(p: String): Boolean {
        if (p.contains("/Databases/") || p.contains("/Backups/")) return false
        return p.contains("/Android/media/com.whatsapp") ||
                p.contains("/WhatsApp/Media") ||
                p.contains("/Android/media/org.telegram.messenger") ||
                p.contains("/Telegram/")
    }

    private fun quickHash(f: File): String? = try {
        val md = MessageDigest.getInstance("MD5")
        RandomAccessFile(f, "r").use { raf ->
            val len = raf.length()
            val buf = ByteArray(256 * 1024)
            if (len <= 3L * buf.size) {
                while (true) {
                    val r = raf.read(buf)
                    if (r <= 0) break
                    md.update(buf, 0, r)
                }
            } else {
                for (off in longArrayOf(0L, len / 2 - buf.size / 2, len - buf.size)) {
                    raf.seek(off)
                    raf.readFully(buf)
                    md.update(buf)
                }
            }
            md.update(len.toString().toByteArray())
        }
        md.digest().joinToString("") { "%02x".format(it) }
    } catch (e: Exception) {
        null
    }

    private fun scan(progress: (String) -> Unit) {
        val now = System.currentTimeMillis()
        val large = ArrayList<Item>()
        val apks = ArrayList<Item>()
        val msg = ArrayList<Item>()
        val bySize = HashMap<Long, MutableList<File>>()
        var count = 0
        var msgTotal = 0L
        val skip = File(rootDir, "Android/data").path

        rootDir.walkTopDown().onEnter { it.path != skip }.forEach { f ->
            if (!f.isFile) return@forEach
            count++
            if (count % 400 == 0) progress("Analizando… $count archivos revisados")
            val size = f.length()
            if (size <= 0) return@forEach
            val path = f.path
            val sub = shortPath(path) + " · " + date(f.lastModified())

            if (size >= LARGE_BYTES) large.add(Item(f.name, sub, size, f))
            if (f.name.endsWith(".apk", true)) apks.add(Item(f.name, sub, size, f))
            if (size >= MIN_DUP_BYTES) bySize.getOrPut(size) { ArrayList() }.add(f)
            if (isMessaging(path) && now - f.lastModified() > MSG_OLD_DAYS * DAY) {
                msg.add(Item(f.name, msgApp(path) + " · " + sub, size, f))
                msgTotal += size
            }
        }

        val dups = ArrayList<Item>()
        var wasted = 0L
        var done = 0
        val candidates = bySize.filter { it.value.size >= 2 }
        for ((size, files) in candidates) {
            done++
            progress("Buscando duplicados… $done de ${candidates.size}")
            val groups = HashMap<String, MutableList<File>>()
            for (f in files) {
                val h = quickHash(f) ?: continue
                groups.getOrPut(h) { ArrayList() }.add(f)
            }
            for (g in groups.values) {
                if (g.size < 2) continue
                val sorted = g.sortedBy { it.lastModified() }
                val original = sorted.first()
                for (c in sorted.drop(1)) {
                    dups.add(Item(c.name, "Copia de: ${original.name}\n${shortPath(c.path)}", size, c))
                    wasted += size
                }
            }
        }

        largeFiles = large.sortedByDescending { it.size }.take(150)
        largeTotal = largeFiles.sumOf { it.size }
        apkFiles = apks.sortedByDescending { it.size }.take(100)
        apkTotal = apks.sumOf { it.size }
        msgFiles = msg.sortedByDescending { it.size }.take(300)
        msgOldCount = msg.size
        msgOldTotal = msgTotal
        dupFiles = dups.sortedByDescending { it.size }.take(300)
        dupWasted = wasted
    }

    // ---------- Pantalla de lista ----------

    private fun showList(t: String, header: String, items: List<Item>) {
        onHome = false
        title = t
        actionBar?.setDisplayHomeAsUpEnabled(true)

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val h = txt(if (items.isEmpty()) "No se encontró nada en esta categoría 🎉" else header, 13f)
            .apply { setPadding(dp(16), dp(12), dp(16), dp(8)) }
        col.addView(h)

        val lv = ListView(this)
        lv.adapter = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(position: Int) = items[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val item = items[position]
                val ctx = this@MainActivity
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(16), dp(10), dp(16), dp(10))
                }
                val left = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                left.addView(TextView(ctx).apply {
                    text = item.title
                    textSize = 15f
                    setTypeface(typeface, Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                })
                left.addView(TextView(ctx).apply {
                    text = item.subtitle
                    textSize = 12f
                    alpha = 0.7f
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                })
                row.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(TextView(ctx).apply {
                    text = fmt(item.size)
                    textSize = 14f
                    setPadding(dp(12), 0, 0, 0)
                })
                return row
            }
        }
        lv.setOnItemClickListener { _, _, pos, _ -> onItemTap(items[pos]) }
        col.addView(lv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(col)
    }

    private fun onItemTap(item: Item) {
        if (item.pkg != null) {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${item.pkg}")))
            } catch (e: Exception) {
                Toast.makeText(this, "No se pudo abrir los ajustes de la app", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val f = item.file ?: return
        val b = AlertDialog.Builder(this)
            .setTitle(f.name)
            .setMessage("Ubicación:\n${shortPath(f.path)}\n\nTamaño: ${fmt(item.size)}\n" +
                    "Modificado: ${date(f.lastModified())}\n\n" +
                    "Para borrarlo, abrilo y usá la opción de eliminar, o buscalo en la app Archivos.")
            .setNegativeButton("Cerrar", null)
        if (!f.name.endsWith(".apk", true)) {
            b.setPositiveButton("Abrir") { _, _ -> openFile(f) }
        }
        b.show()
    }

    private fun openFile(f: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            val mime = MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(f.extension.lowercase()) ?: "*/*"
            startActivity(Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) {
            Toast.makeText(this, "No hay una app para abrir este archivo", Toast.LENGTH_LONG).show()
        }
    }

    // ---------- Apps ----------

    private fun hasUsageAccess(): Boolean {
        val ops = getSystemService(AppOpsManager::class.java)
        val mode = ops.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun showApps() {
        if (!hasUsageAccess()) {
            AlertDialog.Builder(this)
                .setTitle("Permiso necesario")
                .setMessage("Para ver cuánto ocupa cada app y cuándo la usaste por última vez, " +
                        "activá \"Espacio Libre\" en la lista de Acceso a datos de uso.")
                .setPositiveButton("Ir a ajustes") { _, _ ->
                    startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }
        Toast.makeText(this, "Analizando apps…", Toast.LENGTH_SHORT).show()
        Thread {
            val pm = packageManager
            val sm = getSystemService(StorageStatsManager::class.java)
            val usm = getSystemService(UsageStatsManager::class.java)
            val now = System.currentTimeMillis()
            val lastUsed = HashMap<String, Long>()
            for (s in usm.queryUsageStats(UsageStatsManager.INTERVAL_YEARLY, now - 365 * DAY, now)) {
                val prev = lastUsed[s.packageName] ?: 0L
                if (s.lastTimeUsed > prev) lastUsed[s.packageName] = s.lastTimeUsed
            }
            val items = ArrayList<Item>()
            var unusedCount = 0
            var unusedBytes = 0L
            for (ai in pm.getInstalledApplications(0)) {
                if (ai.packageName == packageName) continue
                if (pm.getLaunchIntentForPackage(ai.packageName) == null) continue
                val system = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                var size = 0L
                var cache = 0L
                try {
                    val st = sm.queryStatsForPackage(StorageManager.UUID_DEFAULT, ai.packageName, Process.myUserHandle())
                    size = st.appBytes + st.dataBytes
                    cache = st.cacheBytes
                } catch (e: Exception) {
                }
                val last = lastUsed[ai.packageName] ?: 0L
                val days = if (last > 0) (now - last) / DAY else -1L
                val usedTxt = when {
                    days < 0 -> "sin uso registrado"
                    days == 0L -> "usada hoy"
                    else -> "último uso hace $days días"
                }
                val unused = !system && (days < 0 || days > UNUSED_DAYS)
                if (unused) { unusedCount++; unusedBytes += size }
                val label = pm.getApplicationLabel(ai).toString()
                items.add(Item(
                    (if (unused) "⚠ " else "") + label + (if (system) " (sistema)" else ""),
                    "$usedTxt · caché ${fmt(cache)}",
                    size, pkg = ai.packageName))
            }
            items.sortByDescending { it.size }
            val header = "Ordenadas por tamaño. ⚠ = sin usar hace más de $UNUSED_DAYS días " +
                    "($unusedCount apps, ${fmt(unusedBytes)} en total). " +
                    "Tocá una app para abrir sus ajustes y desinstalarla o borrar su caché."
            runOnUiThread { showList("Apps", header, items) }
        }.start()
    }

    // ---------- Consejos ----------

    private fun showTips() {
        onHome = false
        title = "Consejos de rendimiento"
        actionBar?.setDisplayHomeAsUpEnabled(true)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }
        fun tip(icon: String, head: String, body: String) {
            col.addView(txt("$icon  $head", 16f, true).apply { setPadding(0, dp(14), 0, 0) })
            col.addView(txt(body, 14f))
        }

        val total = rootDir.totalSpace
        val freePct = if (total > 0) rootDir.usableSpace * 100 / total else 100
        tip(
            if (freePct < 10) "🔴" else if (freePct < 20) "🟡" else "🟢",
            "Espacio libre: $freePct%",
            if (freePct < 20) "Por debajo de ~15-20% libre el celular se vuelve más lento y las apps pueden fallar. " +
                    "Priorizá liberar espacio con las listas de esta app."
            else "Estás bien. Mantené al menos 15-20% libre."
        )

        val days = SystemClock.elapsedRealtime() / DAY
        tip(
            if (days >= 7) "🟡" else "🟢",
            "Último reinicio: hace $days días",
            if (days >= 7) "Reiniciá el celular. Una vez por semana libera memoria y cierra procesos trabados."
            else "Bien. Reiniciar una vez por semana ayuda a mantener la fluidez."
        )

        val mi = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java).getMemoryInfo(mi)
        tip("💡", "Memoria RAM",
            "Tenés ${fmt(mi.totalMem)} de RAM y ahora hay ${fmt(mi.availMem)} disponibles. " +
                    "Android usa la RAM libre a propósito. Los \"limpiadores de RAM\" y cerrar apps a mano " +
                    "no mejoran el rendimiento y gastan más batería.")

        val anim = try {
            Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        } catch (e: Exception) { 1f }
        tip(if (anim > 1f) "🟡" else "💡", "Animaciones (${anim}x)",
            "En Ajustes > Opciones para desarrolladores podés poner la escala de animaciones en 0.5x " +
                    "para que todo se sienta más ágil. (Se activa tocando 7 veces el número de compilación en " +
                    "Ajustes > Acerca del teléfono.)")

        tip("🔒", "Actualizaciones del sistema",
            "Tu parche de seguridad es de: ${Build.VERSION.SECURITY_PATCH}. " +
                    "Buscá actualizaciones en Ajustes > Sistema > Actualización de software.")

        tip("🖼", "Fotos y videos",
            "Son lo que más espacio ocupa. Si usás Google Fotos, activá la copia de seguridad y luego " +
                    "\"Liberar espacio\" para borrar del celular lo ya respaldado.")

        tip("💬", "WhatsApp y Telegram",
            "WhatsApp: Ajustes > Almacenamiento y datos > Administrar almacenamiento. " +
                    "Telegram: Ajustes > Datos y almacenamiento > Uso de almacenamiento > Borrar caché. " +
                    "Desactivá la descarga automática de videos y archivos.")

        tip("🛒", "Play Store",
            "En Play Store > Perfil > Configuración > Preferencias de red, poné las actualizaciones " +
                    "automáticas solo por Wi-Fi. Revisá \"Administrar apps\" y desinstalá lo que no uses.")

        tip("📺", "Pantalla de 144 Hz",
            "Tu Edge 40 tiene pantalla de alta frecuencia. En Ajustes > Pantalla > Velocidad de actualización, " +
                    "el modo automático es un buen equilibrio. Bajarla a 60 Hz ahorra batería, no mejora la velocidad.")

        tip("🔋", "Batería",
            "Ajustes > Batería muestra qué apps consumen más. Una app que gasta mucho y casi no usás " +
                    "es candidata a desinstalar.")

        tip("🎨", "Fondos y widgets",
            "Los fondos animados y los widgets que se actualizan seguido consumen recursos. " +
                    "Usá un fondo estático y pocos widgets.")

        tip("🚫", "Evitá apps \"limpiadoras\"",
            "Los antivirus/boosters suelen traer publicidad y consumen recursos. Google Play Protect " +
                    "(en Play Store > Perfil) ya cubre lo necesario.")

        setContentView(ScrollView(this).apply { addView(col) })
    }
}
