package com.thebestduke.controlremoto

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Pantalla del celular que se va a controlar: activa permisos, enciende el
 * servidor y muestra la dirección y el PIN que se escriben en el otro celular.
 */
class MainActivity : Activity() {

    companion object {
        private const val REQ_CAPTURE = 10
        private const val REQ_NOTIFICATIONS = 11
    }

    private val ui = Handler(Looper.getMainLooper())

    private lateinit var accStatus: TextView
    private lateinit var accButton: Button
    private lateinit var serverStatus: TextView
    private lateinit var serverButton: Button
    private lateinit var addressView: TextView
    private lateinit var pinView: TextView
    private lateinit var connectBox: LinearLayout
    private lateinit var errorView: TextView

    private val refresher = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        ui.post(refresher)
    }

    override fun onPause() {
        ui.removeCallbacks(refresher)
        super.onPause()
    }

    // ---------- Acciones ----------

    private fun onServerButton() {
        if (ScreenServerService.running) {
            startService(Intent(this, ScreenServerService::class.java).setAction(ScreenServerService.ACTION_STOP))
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
            return
        }
        requestCapture()
    }

    private fun requestCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            // Fuerza "Pantalla completa" en lugar de compartir una sola app.
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_CAPTURE)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIFICATIONS) requestCapture()
    }

    @Deprecated("API de Activity sin AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            ScreenServerService.lastError = "Debes aceptar compartir la pantalla para iniciar"
            refresh()
            return
        }
        val intent = Intent(this, ScreenServerService::class.java)
            .putExtra(ScreenServerService.EXTRA_CODE, resultCode)
            .putExtra(ScreenServerService.EXTRA_DATA, data)
        startForegroundService(intent)
        ui.postDelayed({ refresh() }, 600)
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun openAppInfo() {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
        )
    }

    // ---------- Estado ----------

    private fun refresh() {
        val accOn = ControlAccessibilityService.isActive
        accStatus.text = if (accOn) "● Accesibilidad activa" else "● Accesibilidad desactivada"
        accStatus.setTextColor(if (accOn) getColor(R.color.accent) else getColor(R.color.danger))
        accButton.visibility = if (accOn) View.GONE else View.VISIBLE

        val running = ScreenServerService.running
        serverStatus.text = when {
            !running -> "● Servidor detenido"
            ScreenServerService.viewers > 0 ->
                "● Controlado ahora desde ${ScreenServerService.viewers} dispositivo(s)" +
                    ScreenServerService.streamDescription.let { if (it.isEmpty()) "" else "\n$it" }
            else -> "● Servidor activo, esperando al controlador"
        }
        serverStatus.setTextColor(if (running) getColor(R.color.accent) else getColor(R.color.muted))
        serverButton.text = if (running) "Detener servidor" else "Iniciar servidor"
        serverButton.background = pill(if (running) getColor(R.color.danger) else getColor(R.color.accent))

        connectBox.visibility = if (running) View.VISIBLE else View.GONE
        if (running) {
            val ips = DisplayUtil.localIpv4Addresses()
            addressView.text = if (ips.isEmpty()) {
                "Conecta este celular a una red Wi-Fi o activa su punto de acceso"
            } else {
                ips.joinToString("\n") { "http://$it:${ScreenServerService.PORT}" }
            }
            pinView.text = ScreenServerService.pin.chunked(3).joinToString(" ")
        }

        val err = ScreenServerService.lastError
        errorView.text = err ?: ""
        errorView.visibility = if (err.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    // ---------- Interfaz ----------

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun pill(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(28).toFloat()
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(16), dp(18), dp(18))
        background = GradientDrawable().apply {
            setColor(getColor(R.color.panel))
            cornerRadius = dp(18).toFloat()
        }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) }
    }

    private fun text(size: Float, color: Int, bold: Boolean = false, value: String = "") = TextView(this).apply {
        text = value
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setLineSpacing(0f, 1.15f)
    }

    private fun button(label: String, color: Int, textColor: Int, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        typeface = Typeface.DEFAULT_BOLD
        background = pill(color)
        stateListAnimator = null
        layoutParams = LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(12) }
        setOnClickListener { onClick() }
    }

    private fun buildUi(): View {
        val textColor = getColor(R.color.text)
        val muted = getColor(R.color.muted)
        val dark = getColor(R.color.bg)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(28))
        }

        root.addView(text(26f, textColor, bold = true, value = "Control Remoto"))
        root.addView(text(15f, muted, value = "Este es el celular que vas a controlar. Desde el otro celular lo manejas con el navegador.").apply {
            setPadding(0, dp(4), 0, dp(20))
        })

        // Paso 1: accesibilidad
        root.addView(card().apply {
            addView(text(13f, muted, bold = true, value = "PASO 1 · PERMITIR TOQUES"))
            accStatus = text(16f, textColor, bold = true).apply { setPadding(0, dp(8), 0, 0) }
            addView(accStatus)
            addView(text(14f, muted, value = "Ajustes › Accesibilidad › Aplicaciones instaladas › Control Remoto › Activar.\n\nSi el interruptor aparece bloqueado (ajuste restringido): abre Info de la app › menú ⋮ › Permitir ajustes restringidos, y vuelve a intentarlo.").apply {
                setPadding(0, dp(8), 0, 0)
            })
            accButton = button("Abrir Accesibilidad", textColor, dark) { openAccessibilitySettings() }
            addView(accButton)
            addView(button("Abrir Info de la app", getColor(R.color.bg), textColor) { openAppInfo() })
        })

        // Paso 2: servidor
        root.addView(card().apply {
            addView(text(13f, muted, bold = true, value = "PASO 2 · COMPARTIR PANTALLA"))
            serverStatus = text(16f, textColor, bold = true).apply { setPadding(0, dp(8), 0, 0) }
            addView(serverStatus)
            addView(text(14f, muted, value = "Al iniciar, Android pide permiso para compartir la pantalla. Elige Pantalla completa / Iniciar ahora.").apply {
                setPadding(0, dp(8), 0, 0)
            })
            serverButton = button("Iniciar servidor", getColor(R.color.accent), dark) { onServerButton() }
            addView(serverButton)
            errorView = text(14f, getColor(R.color.danger)).apply { setPadding(0, dp(10), 0, 0) }
            addView(errorView)
        })

        // Paso 3: conexión
        connectBox = card().apply {
            addView(text(13f, muted, bold = true, value = "PASO 3 · EN EL OTRO CELULAR"))
            addView(text(14f, muted, value = "Conéctalo a la misma red Wi-Fi (o al punto de acceso de este celular) y abre en el navegador:").apply {
                setPadding(0, dp(8), 0, dp(6))
            })
            addressView = text(19f, getColor(R.color.accent), bold = true).apply {
                setTextIsSelectable(true)
                typeface = Typeface.MONOSPACE
            }
            addView(addressView)
            addView(text(14f, muted, value = "PIN de acceso:").apply { setPadding(0, dp(14), 0, 0) })
            pinView = text(36f, textColor, bold = true).apply {
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                letterSpacing = 0.08f
            }
            addView(pinView)
            addView(text(13f, muted, value = "El PIN cambia cada vez que inicias el servidor. No lo compartas.").apply {
                setPadding(0, dp(6), 0, 0)
            })
        }
        root.addView(connectBox)

        root.addView(card().apply {
            addView(text(13f, muted, bold = true, value = "RECOMENDADO EN SAMSUNG"))
            addView(text(14f, muted, value = "Info de la app › Batería › Sin restricciones. Así One UI no cierra el servidor cuando la pantalla se apaga.").apply {
                setPadding(0, dp(8), 0, 0)
            })
        })

        return ScrollView(this).apply {
            setBackgroundColor(dark)
            isFillViewport = true
            addView(root)
            setOnApplyWindowInsetsListener { v, insets ->
                @Suppress("DEPRECATION")
                v.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
                insets
            }
        }.also {
            root.gravity = Gravity.TOP
            it.setBackgroundColor(Color.parseColor("#0D0F12"))
        }
    }
}
