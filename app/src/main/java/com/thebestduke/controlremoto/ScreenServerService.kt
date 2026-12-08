package com.thebestduke.controlremoto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.SecureRandom
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Servicio en primer plano: captura la pantalla con MediaProjection y la sirve
 * al controlador a través de [RemoteServer].
 */
class ScreenServerService : Service(), RemoteServer.Listener {

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "com.thebestduke.controlremoto.STOP"
        const val PORT = 8080

        private const val CHANNEL_ID = "servidor"
        private const val NOTIFICATION_ID = 1
        private const val MAX_DIMENSION = 1080    // lado largo de la imagen transmitida
        private const val FRAME_INTERVAL_MS = 66L // ~15 fotogramas por segundo como máximo
        private const val JPEG_QUALITY = 60

        @Volatile
        var running = false
            private set

        @Volatile
        var pin: String = ""
            private set

        @Volatile
        var viewers = 0
            private set

        @Volatile
        var lastError: String? = null
    }

    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var server: RemoteServer? = null
    private var screenOnLock: PowerManager.WakeLock? = null

    private var capW = 0
    private var capH = 0
    private var buffer: Bitmap? = null
    private var dirty = false
    private val jpegOut = ByteArrayOutputStream(256 * 1024)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("captura").apply { start() }
        handler = Handler(thread.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY

        // Android 14+: el servicio debe estar en primer plano antes de obtener la proyección.
        pin = newPin()
        startInForeground()

        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)
        if (data == null) {
            fail("No se recibió el permiso de captura de pantalla")
            return START_NOT_STICKY
        }

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = try {
            mpm.getMediaProjection(code, data)
        } catch (e: Exception) {
            null
        }
        if (mp == null) {
            fail("El sistema no autorizó la captura de pantalla")
            return START_NOT_STICKY
        }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                handler.post { stopSelf() }
            }
        }, handler)

        val html = try {
            assets.open("control.html").bufferedReader().use { it.readText() }
        } catch (e: IOException) {
            fail("No se encontró la página del controlador")
            return START_NOT_STICKY
        }

        val srv = RemoteServer(PORT, html, pin, this)
        try {
            srv.start(0, true)
        } catch (e: IOException) {
            fail("No se pudo abrir el puerto $PORT: ${e.message}")
            return START_NOT_STICKY
        }
        server = srv

        handler.post {
            setupCapture()
            handler.postDelayed(encodeTick, FRAME_INTERVAL_MS)
        }
        lastError = null
        running = true
        updateNotification()
        return START_NOT_STICKY
    }

    private fun fail(message: String) {
        lastError = message
        stopSelf()
    }

    private fun newPin(): String {
        val n = SecureRandom().nextInt(1_000_000)
        return n.toString().padStart(6, '0')
    }

    // ---------- Captura ----------

    private fun targetSize(): Triple<Int, Int, Int> {
        val (rw, rh) = DisplayUtil.realSize(this)
        val scale = minOf(1f, MAX_DIMENSION / max(rw, rh).toFloat())
        val w = ((rw * scale).roundToInt() / 2) * 2
        val h = ((rh * scale).roundToInt() / 2) * 2
        val dpi = (DisplayUtil.densityDpi(this) * scale).roundToInt().coerceAtLeast(1)
        return Triple(w, h, dpi)
    }

    private fun newReader(w: Int, h: Int): ImageReader =
        ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ onImage(it) }, handler)
        }

    private fun setupCapture() {
        val mp = projection ?: return
        val (w, h, dpi) = targetSize()
        capW = w
        capH = h
        val reader = newReader(w, h)
        imageReader = reader
        virtualDisplay = try {
            mp.createVirtualDisplay(
                "ControlRemoto", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface, null, handler,
            )
        } catch (e: Exception) {
            fail("No se pudo iniciar la captura: ${e.message}")
            null
        }
    }

    /** Ajusta la captura cuando el celular rota (sin pedir de nuevo el permiso). */
    private fun resizeIfNeeded() {
        val vd = virtualDisplay ?: return
        val (w, h, dpi) = targetSize()
        if (w == capW && h == capH) return
        val old = imageReader
        val reader = newReader(w, h)
        vd.resize(w, h, dpi)
        vd.surface = reader.surface
        imageReader = reader
        old?.close()
        capW = w
        capH = h
        buffer = null
        server?.broadcastJson(JSONObject().put("t", "size").put("w", w).put("h", h))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        handler.postDelayed({ resizeIfNeeded() }, 300)
    }

    private fun onImage(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (e: Exception) {
            null
        } ?: return
        try {
            if (reader !== imageReader) return
            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val bufWidth = plane.rowStride / pixelStride
            var bmp = buffer
            if (bmp == null || bmp.width != bufWidth || bmp.height != image.height) {
                bmp = Bitmap.createBitmap(bufWidth, image.height, Bitmap.Config.ARGB_8888)
                buffer = bmp
            }
            plane.buffer.rewind()
            bmp.copyPixelsFromBuffer(plane.buffer)
            dirty = true
        } catch (e: Exception) {
            // Fotograma descartado.
        } finally {
            image.close()
        }
    }

    private val encodeTick = object : Runnable {
        override fun run() {
            try {
                encodeIfNeeded()
            } finally {
                if (running) handler.postDelayed(this, FRAME_INTERVAL_MS)
            }
        }
    }

    private fun encodeIfNeeded() {
        val srv = server ?: return
        val bmp = buffer ?: return
        if (!dirty || !srv.hasViewers()) return
        dirty = false
        val w = minOf(capW, bmp.width)
        val h = minOf(capH, bmp.height)
        val frame = if (bmp.width == w && bmp.height == h) bmp else Bitmap.createBitmap(bmp, 0, 0, w, h)
        jpegOut.reset()
        frame.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, jpegOut)
        if (frame !== bmp) frame.recycle()
        srv.publishFrame(jpegOut.toByteArray())
    }

    // ---------- Órdenes del controlador ----------

    override fun onCommand(msg: JSONObject): String? {
        val type = msg.optString("t")
        val key = msg.optString("k")

        // Órdenes que no requieren el servicio de accesibilidad.
        if (type == "key") {
            when (key) {
                "volup" -> return adjustVolume(AudioManager.ADJUST_RAISE)
                "voldown" -> return adjustVolume(AudioManager.ADJUST_LOWER)
                "wake" -> return wakeScreen()
            }
        }

        val acc = ControlAccessibilityService.instance
            ?: return "En el celular controlado, activa el servicio de accesibilidad de Control Remoto"

        return when (type) {
            "tap" -> if (acc.tap(msg.getDouble("x"), msg.getDouble("y"))) null else "Toque rechazado"
            "long" -> if (acc.longPress(msg.getDouble("x"), msg.getDouble("y"))) null else "Toque largo rechazado"
            "swipe" -> if (acc.swipe(
                    msg.getDouble("x1"), msg.getDouble("y1"),
                    msg.getDouble("x2"), msg.getDouble("y2"),
                    msg.optLong("d", 300),
                )
            ) null else "Deslizamiento rechazado"

            "key" -> acc.systemKey(key)
            "text" -> acc.typeText(msg.optString("s"))
            "backspace" -> acc.backspace()
            "enter" -> acc.enter()
            else -> "Orden desconocida"
        }
    }

    private fun adjustVolume(direction: Int): String? {
        val am = getSystemService(AudioManager::class.java)
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
        return null
    }

    @Suppress("DEPRECATION")
    private fun wakeScreen(): String? {
        val pm = getSystemService(PowerManager::class.java)
        pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "ControlRemoto:despertar",
        ).acquire(3_000)
        return null
    }

    /** Mantiene la pantalla encendida mientras haya un controlador conectado. */
    @Suppress("DEPRECATION")
    override fun onViewersChanged(count: Int) {
        viewers = count
        handler.post {
            dirty = true // envía de inmediato la imagen actual al nuevo controlador
            if (count > 0 && screenOnLock == null) {
                val pm = getSystemService(PowerManager::class.java)
                screenOnLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "ControlRemoto:controlador",
                ).apply { acquire(4 * 60 * 60 * 1000L) }
            } else if (count == 0) {
                screenOnLock?.let { if (it.isHeld) it.release() }
                screenOnLock = null
            }
            updateNotification()
        }
    }

    // ---------- Notificación ----------

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Servidor de control remoto", NotificationManager.IMPORTANCE_LOW),
        )
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification() {
        if (!running) return
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ScreenServerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val ip = DisplayUtil.localIpv4Addresses().firstOrNull() ?: "sin Wi-Fi"
        val text = if (viewers > 0) "Controlado desde $viewers dispositivo(s) · PIN $pin"
        else "http://$ip:$PORT · PIN $pin"
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Control remoto activo")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Detener", stop).build())
            .build()
    }

    override fun onDestroy() {
        running = false
        viewers = 0
        handler.removeCallbacksAndMessages(null)
        server?.let {
            it.closeAll()
            it.stop()
        }
        server = null
        screenOnLock?.let { if (it.isHeld) it.release() }
        screenOnLock = null
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        try {
            projection?.stop()
        } catch (e: Exception) {
            // Sin acción.
        }
        projection = null
        thread.quitSafely()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
