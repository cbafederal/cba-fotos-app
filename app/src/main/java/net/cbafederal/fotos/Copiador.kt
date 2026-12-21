package net.cbafederal.fotos

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class Media(val uri: Uri, val id: Long, val nombre: String, val tam: Long, val fecha: Long) {
    val clave get() = "$id|$tam"
}

object Config {
    private fun p(c: Context) = c.getSharedPreferences("cba", Context.MODE_PRIVATE)
    fun ip(c: Context) = p(c).getString("ip", null)
    fun puerto(c: Context) = p(c).getInt("puerto", 8765)
    fun token(c: Context) = p(c).getString("token", null)
    fun pc(c: Context) = p(c).getString("pc", null)
    fun configurado(c: Context) = token(c) != null
    fun guardar(c: Context, ip: String, puerto: Int, token: String, pc: String) =
        p(c).edit().putString("ip", ip).putInt("puerto", puerto).putString("token", token).putString("pc", pc).apply()
    fun setIp(c: Context, ip: String) = p(c).edit().putString("ip", ip).apply()
    fun estado(c: Context) = p(c).getString("estado", "") ?: ""
    fun setEstado(c: Context, t: String) = p(c).edit().putString("estado", t).apply()
    fun ultima(c: Context) = p(c).getLong("ultima", 0)
    fun setUltima(c: Context) = p(c).edit().putLong("ultima", System.currentTimeMillis()).apply()
}

class CopiaWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result = try {
        Copiador.correr(applicationContext); Result.success()
    } catch (e: Exception) {
        Config.setEstado(applicationContext, "Se cortó la copia, se reintenta sola")
        Result.retry()
    }
}

object Copiador {
    private val lock = Any()
    @Volatile var trabajando = false

    fun programar(c: Context, ahora: Boolean) {
        val wifi = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()
        val wm = WorkManager.getInstance(c)
        wm.enqueueUniquePeriodicWork("copia", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<CopiaWorker>(15, TimeUnit.MINUTES).setConstraints(wifi).build())
        if (ahora) wm.enqueueUniqueWork("ahora", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<CopiaWorker>().setConstraints(wifi).build())
    }

    fun listar(c: Context): List<Media> {
        val res = ArrayList<Media>()
        val fuentes = listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
        val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
            "datetaken", MediaStore.MediaColumns.DATE_MODIFIED)
        for (f in fuentes) {
            c.contentResolver.query(f, cols, null, null, null)?.use { cur ->
                while (cur.moveToNext()) {
                    val id = cur.getLong(0)
                    val tam = cur.getLong(2)
                    if (tam <= 0) continue
                    val tomada = cur.getLong(3)
                    val fecha = if (tomada > 0) tomada else cur.getLong(4) * 1000
                    res.add(Media(ContentUris.withAppendedId(f, id), id, cur.getString(1) ?: "foto_$id.jpg", tam, fecha))
                }
            }
        }
        return res
    }

    private fun archivoSubidas(c: Context) = File(c.filesDir, "subidas.txt")

    fun subidas(c: Context): MutableMap<String, String> {
        val m = HashMap<String, String>()
        val f = archivoSubidas(c)
        if (f.exists()) f.forEachLine { l -> val i = l.lastIndexOf('|'); if (i > 0) m[l.substring(0, i)] = l.substring(i + 1) }
        return m
    }

    private fun marcar(c: Context, clave: String, hash: String) = archivoSubidas(c).appendText("$clave|$hash\n")

    private fun hash(c: Context, uri: Uri): String {
        val md = MessageDigest.getInstance("SHA-256")
        c.contentResolver.openInputStream(uri)?.use { ins ->
            val buf = ByteArray(256 * 1024)
            while (true) { val n = ins.read(buf); if (n <= 0) break; md.update(buf, 0, n) }
        } ?: throw Exception("no se puede leer")
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun pedir(url: String, token: String?, metodo: String = "GET", cuerpo: ByteArray? = null, timeout: Int = 8000): Pair<Int, String> {
        val con = URL(url).openConnection() as HttpURLConnection
        con.connectTimeout = timeout; con.readTimeout = timeout * 4
        con.requestMethod = metodo
        if (token != null) con.setRequestProperty("X-Token", token)
        if (cuerpo != null) { con.doOutput = true; con.setFixedLengthStreamingMode(cuerpo.size); con.outputStream.use { it.write(cuerpo) } }
        val code = con.responseCode
        val txt = (if (code < 400) con.inputStream else con.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        con.disconnect()
        return code to txt
    }

    private fun esMiPc(c: Context, ip: String, timeout: Int): Boolean = try {
        val (code, txt) = pedir("http://$ip:${Config.puerto(c)}/cba/info", null, timeout = timeout)
        code == 200 && txt.contains("\"pc\":\"${Config.pc(c)}\"", ignoreCase = true)
    } catch (e: Exception) { false }

    fun base(c: Context): String? {
        val ip = Config.ip(c)
        if (ip != null && esMiPc(c, ip, 2500)) return "http://$ip:${Config.puerto(c)}"
        val propia = NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && it.isSiteLocalAddress }?.hostAddress ?: return null
        val prefijo = propia.substringBeforeLast('.')
        val encontrada = AtomicReference<String?>(null)
        val pool = Executors.newFixedThreadPool(48)
        for (i in 1..254) pool.execute { if (encontrada.get() == null && esMiPc(c, "$prefijo.$i", 700)) encontrada.compareAndSet(null, "$prefijo.$i") }
        pool.shutdown(); pool.awaitTermination(25, TimeUnit.SECONDS)
        val nueva = encontrada.get() ?: return null
        Config.setIp(c, nueva)
        return "http://$nueva:${Config.puerto(c)}"
    }

    private fun subir(c: Context, b: String, token: String, m: Media, h: String): String {
        val url = "$b/cba/subir?nombre=${URLEncoder.encode(m.nombre, "UTF-8")}&fecha=${m.fecha}&h=$h&s=${m.tam}"
        val con = URL(url).openConnection() as HttpURLConnection
        con.connectTimeout = 8000; con.readTimeout = 120000
        con.requestMethod = "POST"; con.doOutput = true
        con.setRequestProperty("X-Token", token)
        con.setFixedLengthStreamingMode(m.tam)
        con.outputStream.use { out -> c.contentResolver.openInputStream(m.uri)?.use { it.copyTo(out, 256 * 1024) } }
        val code = con.responseCode
        val txt = (if (code < 400) con.inputStream else con.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        con.disconnect()
        if (code != 200) throw Exception("error $code $txt")
        return txt
    }

    fun correr(c: Context) {
        synchronized(lock) {
            if (!Config.configurado(c)) return
            trabajando = true
            try {
                Config.setEstado(c, "Buscando tu PC...")
                val b = base(c)
                if (b == null) { Config.setEstado(c, "No encuentro tu PC. ¿Está prendida y en el mismo wifi?"); return }
                val token = Config.token(c)!!
                val lista = listar(c)
                val hechas = subidas(c)
                val faltan = lista.filter { !hechas.containsKey(it.clave) }
                var n = 0
                for (m in faltan) {
                    n++
                    Config.setEstado(c, "Pasando fotos a la PC: $n de ${faltan.size}")
                    val h = hash(c, m.uri)
                    val (code, txt) = pedir("$b/cba/tiene?h=$h&s=${m.tam}", token)
                    if (code == 401) { Config.setEstado(c, "La PC no reconoce este celular. Escaneá de nuevo el código."); return }
                    if (!(code == 200 && txt.trim() == "1")) subir(c, b, token, m, h)
                    marcar(c, m.clave, h)
                }
                Config.setUltima(c)
                Config.setEstado(c, "Todo al día")
            } finally { trabajando = false }
        }
    }

    /** Devuelve las fotos del celular que la PC confirma que tiene. */
    fun confirmadas(c: Context): List<Media> {
        val b = base(c) ?: throw Exception("No encuentro tu PC. Tiene que estar prendida y en el mismo wifi.")
        val hechas = subidas(c)
        val lista = listar(c).filter { hechas.containsKey(it.clave) }
        if (lista.isEmpty()) return emptyList()
        val cuerpo = lista.joinToString("\n") { "${it.tam}|${hechas[it.clave]}" }.toByteArray()
        val (code, txt) = pedir("$b/cba/verificar", Config.token(c), "POST", cuerpo, 15000)
        if (code != 200) throw Exception("La PC no respondió bien ($code).")
        val ok = txt.split("\n").map { it.trim() }.toHashSet()
        return lista.filter { ok.contains("${it.tam}|${hechas[it.clave]}") }
    }
}
