package net.cbafederal.fotos

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.integration.android.IntentIntegrator
import java.text.DateFormat
import java.util.Date
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val azul = Color.rgb(11, 31, 58)
    private val verde = Color.rgb(22, 163, 74)
    private lateinit var tvGrande: TextView
    private lateinit var tvDetalle: TextView
    private lateinit var btnPasar: Button
    private lateinit var btnLiberar: Button
    private lateinit var btnEscanear: Button
    private lateinit var btnCambiar: Button
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var conteo = ""
    private var ticks = 0
    private val refresco = object : Runnable {
        override fun run() { mostrar(); handler.postDelayed(this, 2000) }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        armarPantalla()
        leerEnlace(intent)
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); leerEnlace(i) }
    override fun onResume() { super.onResume(); contar(); handler.post(refresco) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(refresco) }

    private fun texto(t: String, tam: Float, color: Int, negrita: Boolean = false) = TextView(this).apply {
        text = t; textSize = tam; setTextColor(color); gravity = Gravity.CENTER
        if (negrita) typeface = Typeface.DEFAULT_BOLD
        setPadding(0, 18, 0, 18)
    }

    private fun boton(t: String, fondo: Int, accion: () -> Unit) = Button(this).apply {
        text = t; textSize = 22f; setTextColor(Color.WHITE); setBackgroundColor(fondo); isAllCaps = false
        setPadding(20, 40, 20, 40)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 36 }
        setOnClickListener { accion() }
    }

    private fun armarPantalla() {
        val raiz = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE); setPadding(48, 80, 48, 48)
        }
        raiz.addView(texto("CbaFederal Fotos", 28f, azul, true))
        tvGrande = texto("", 30f, verde, true)
        tvDetalle = texto("", 20f, Color.DKGRAY)
        btnPasar = boton("Pasar fotos ahora", verde) { Copiador.programar(this, true); tvDetalle.text = "Empezando..." }
        btnLiberar = boton("Liberar espacio en el celular", azul) { liberar() }
        btnEscanear = boton("Escanear el código de la PC", verde) { escanear() }
        btnCambiar = Button(this).apply { text = "Conectar a otra PC"; textSize = 15f; isAllCaps = false; setBackgroundColor(Color.TRANSPARENT); setTextColor(Color.GRAY); setOnClickListener { escanear() } }
        raiz.addView(tvGrande); raiz.addView(tvDetalle); raiz.addView(btnEscanear); raiz.addView(btnPasar); raiz.addView(btnLiberar); raiz.addView(btnCambiar)
        setContentView(raiz)
    }

    private fun escanear() {
        IntentIntegrator(this).setPrompt("Apuntá al código que muestra la PC").setBeepEnabled(false).setOrientationLocked(false).initiateScan()
    }

    private fun leerTexto(t: String): Boolean {
        val u = Uri.parse(t.trim())
        val d = if (u.scheme == "cbafotos") u else Uri.parse("cbafotos://conectar?" + (u.fragment ?: return false))
        return aplicar(d)
    }

    private fun leerEnlace(i: Intent?) {
        val d: Uri = i?.data ?: return
        if (d.scheme == "cbafotos") aplicar(d) else leerTexto(d.toString())
    }

    private fun aplicar(d: Uri): Boolean {
        val ip = d.getQueryParameter("ip"); val token = d.getQueryParameter("token"); val pc = d.getQueryParameter("pc")
        val puerto = d.getQueryParameter("port")?.toIntOrNull() ?: 8765
        if (ip == null || token == null || pc == null) return false
        Config.guardar(this, ip, puerto, token, pc)
        pedirPermiso()
        return true
    }

    private fun permisos(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)

    private fun tienePermiso() = permisos().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun pedirPermiso() {
        if (tienePermiso()) { arrancar(); return }
        AlertDialog.Builder(this)
            .setTitle("Un solo permiso")
            .setMessage("Para guardar tus fotos en la PC, tocá PERMITIR (o \"Permitir todo\") en el próximo mensaje.")
            .setPositiveButton("Seguir") { _, _ -> requestPermissions(permisos(), 1) }
            .setCancelable(false).show()
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(code, p, r)
        if (tienePermiso()) arrancar() else tvDetalle.text = "Sin el permiso no se pueden pasar las fotos. Tocá \"Pasar fotos ahora\" para volver a intentar."
    }

    private fun arrancar() { Copiador.programar(this, true); contar() }

    private fun contar() {
        if (!Config.configurado(this) || !tienePermiso()) return
        thread {
            try {
                val lista = Copiador.listar(this); val hechas = Copiador.subidas(this)
                val ok = lista.count { hechas.containsKey(it.clave) }
                conteo = "$ok|${lista.size}"
            } catch (_: Exception) {}
        }
    }

    private fun mostrar() {
        if (!Config.configurado(this)) {
            tvGrande.setTextColor(azul)
            tvGrande.text = "Falta conectar con tu PC"
            tvDetalle.text = "En la PC abrí CBA Federal Fotos y tocá \"Conectar celular\". Después tocá el botón verde y apuntá al código."
            btnEscanear.visibility = View.VISIBLE; btnCambiar.visibility = View.GONE
            btnPasar.visibility = View.GONE; btnLiberar.visibility = View.GONE
            return
        }
        if (!tienePermiso()) {
            tvGrande.text = "Falta un permiso"; tvDetalle.text = "Tocá el botón verde."
            btnPasar.visibility = View.VISIBLE; btnPasar.text = "Dar permiso"; btnPasar.setOnClickListener { pedirPermiso() }
            btnLiberar.visibility = View.GONE; btnEscanear.visibility = View.GONE; btnCambiar.visibility = View.GONE
            return
        }
        btnPasar.text = "Pasar fotos ahora"
        btnPasar.setOnClickListener { Copiador.programar(this, true); tvDetalle.text = "Empezando..." }
        btnPasar.visibility = View.VISIBLE; btnLiberar.visibility = View.VISIBLE
        btnEscanear.visibility = View.GONE; btnCambiar.visibility = View.VISIBLE
        if (ticks++ % 5 == 0) contar()
        val partes = conteo.split("|")
        if (partes.size == 2) {
            val ok = partes[0].toInt(); val total = partes[1].toInt()
            tvGrande.setTextColor(if (ok == total) verde else azul)
            tvGrande.text = if (ok == total) "✓ Las $total fotos y videos están guardados en tu PC" else "$ok de $total fotos guardadas en tu PC"
        }
        val u = Config.ultima(this)
        val cuando = if (u > 0) "\nÚltima copia: " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(u)) else ""
        tvDetalle.text = Config.estado(this) + cuando + "\nPC: " + (Config.pc(this) ?: "")
    }

    private fun liberar() {
        if (Build.VERSION.SDK_INT < 30) {
            AlertDialog.Builder(this).setMessage("En este celular borralas desde la Galería. Las que la app marca como guardadas ya están en la PC.").setPositiveButton("Entendido", null).show()
            return
        }
        tvDetalle.text = "Revisando con la PC qué fotos ya tiene..."
        thread {
            try {
                val ok = Copiador.confirmadas(this)
                runOnUiThread {
                    if (ok.isEmpty()) {
                        AlertDialog.Builder(this).setMessage("Todavía no hay fotos confirmadas en la PC para borrar.").setPositiveButton("OK", null).show()
                    } else {
                        AlertDialog.Builder(this)
                            .setTitle("Seguro para borrar")
                            .setMessage("La PC confirmó que tiene ${ok.size} fotos y videos de este celular.\n\nSe borran solo esas. En el próximo mensaje tocá PERMITIR.")
                            .setPositiveButton("Liberar espacio") { _, _ ->
                                val req = MediaStore.createDeleteRequest(contentResolver, ok.map { it.uri })
                                startIntentSenderForResult(req.intentSender, 2, null, 0, 0, 0)
                            }
                            .setNegativeButton("Ahora no", null).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { AlertDialog.Builder(this).setMessage(e.message).setPositiveButton("OK", null).show() }
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val r = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (r != null) {
            val c = r.contents
            if (c != null && !leerTexto(c)) AlertDialog.Builder(this).setMessage("Ese no es el código de CbaFederal Fotos. En la PC tocá \"Conectar celular\" y escaneá el código que aparece.").setPositiveButton("OK", null).show()
            return
        }
        if (requestCode == 2 && resultCode == RESULT_OK) { tvDetalle.text = "Listo, espacio liberado."; contar() }
    }
}
