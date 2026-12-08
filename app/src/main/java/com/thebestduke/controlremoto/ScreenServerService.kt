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
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.SecureRandom
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Servicio en primer plano: captura la pantalla con MediaProjection y la transmite
 * al controlador a través de [RemoteServer].
 *
 * Modo principal: video H.264 codificado por hardware (fluido y nítido).
 * Modo de respaldo: imágenes JPEG, para navegadores que no reproducen el video.
 * Sin controladores conectados no se captura nada (ahorro de batería).
 */
class ScreenServerService : Service(), RemoteServer.Listener {

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "com.thebestduke.controlremoto.STOP"
        const val PORT = 8080

        private const val CHANNEL_ID = "servidor"
        private const val NOTIFICATION_ID = 1
        private const val PREFS = "ajustes"
        private const val PREF_QUALITY = "calidad"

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
        var streamDescription: String = ""
            private set

        @Volatile
        var lastError: String? = null
    }

    private enum class Mode { NONE, VIDEO, JPEG }

    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var server: RemoteServer? = null
    private var screenOnLock: PowerManager.WakeLock? = null

    private var quality = StreamQuality.DEFAULT
    private var mode = Mode.NONE
    private var streamW = 0
    private var streamH = 0
    private var videoUnavailable = false

    // Modo video
    private var encoder: H264Encoder? = null

    // Modo JPEG
    private var imageReader: ImageReader? = null
    private var buffer: Bitmap? = null
    private var dirty = false
    private val jpegOut = ByteArrayOutputStream(256 * 1024)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("captura").apply { start() }
        handler = Handler(thread.looper)
        quality = StreamQuality.fromId(getSharedPreferences(PREFS, MODE_PRIVATE).getString(PREF_QUALITY, null))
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

        handler.post { createDisplay() }
        lastError = null
        running = true
        updateNotification()
        return START_NOT_STICKY
    }

    private fun fail(message: String) {
        lastError = message
        stopSelf()
    }

    private fun newPin(): String = SecureRandom().nextInt(1_000_000).toString().padStart(6, '0')

    // ---------- Pantalla virtual ----------

    /** Crea la pantalla virtual una sola vez (Android 14+ no permite crear otra con el mismo permiso). */
    private fun createDisplay() {
        val mp = projection ?: return
        val (rw, rh) = DisplayUtil.realSize(this)
        virtualDisplay = try {
            mp.createVirtualDisplay(
                "ControlRemoto", rw, rh, DisplayUtil.densityDpi(this),
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                null, null, handler,
            )
        } catch (e: Exception) {
            fail("No se pudo iniciar la captura: ${e.message}")
            null
        }
        reconfigure()
    }

    private fun scaledSize(maxDim: Int): Pair<Int, Int> {
        val (rw, rh) = DisplayUtil.realSize(this)
        val scale = minOf(1f, maxDim / max(rw, rh).toFloat())
        return (rw * scale).roundToInt() to (rh * scale).roundToInt()
    }

    /**
     * Decide el modo y el tamaño según los controladores conectados, la calidad elegida y la
     * orientación actual, y reconfigura la captura si algo cambió.
     */
    private fun reconfigure(force: Boolean = false) {
        val vd = virtualDisplay ?: return
        val srv = server ?: return
        val wanted = when {
            !srv.hasViewers() -> Mode.NONE
            srv.allSupportVideo() && !videoUnavailable -> Mode.VIDEO
            else -> Mode.JPEG
        }
        val (w, h) = when (wanted) {
            Mode.NONE -> 0 to 0
            Mode.VIDEO -> scaledSize(quality.maxDimension).let { H264Encoder.fitSize(it.first, it.second) }
            Mode.JPEG -> scaledSize(quality.jpegMaxDimension).let { (it.first / 2 * 2) to (it.second / 2 * 2) }
        }
        if (!force && wanted == mode && w == streamW && h == streamH) return

        stopSink()
        mode = wanted
        streamW = w
        streamH = h
        if (wanted == Mode.NONE) {
            streamDescription = ""
            return
        }

        val rw = DisplayUtil.realSize(this).first
        val dpi = (DisplayUtil.densityDpi(this) * w / rw.toFloat()).roundToInt().coerceAtLeast(1)

        if (wanted == Mode.VIDEO) {
            val enc = H264Encoder(handler, ::onEncodedPacket) { error ->
                handler.post {
                    lastError = error
                    videoUnavailable = true
                    reconfigure(force = true)
                }
            }
            if (!enc.start(w, h, quality)) {
                lastError = "Este equipo no pudo iniciar el video H.264; se usa el modo de imágenes"
                videoUnavailable = true
                reconfigure(force = true)
                return
            }
            encoder = enc
            vd.resize(w, h, dpi)
            vd.surface = enc.surface
        } else {
            val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2).apply {
                setOnImageAvailableListener({ onImage(it) }, handler)
            }
            imageReader = reader
            vd.resize(w, h, dpi)
            vd.surface = reader.surface
            handler.postDelayed(jpegTick, 1000L / quality.jpegFps)
        }

        val modeName = if (wanted == Mode.VIDEO) "h264" else "jpeg"
        val fps = if (wanted == Mode.VIDEO) quality.fps else quality.jpegFps
        streamDescription = "${if (wanted == Mode.VIDEO) "Video H.264" else "Imágenes JPEG"} · ${w}×${h} · hasta $fps fps"
        srv.setMode(
            JSONObject().put("t", "mode").put("m", modeName).put("w", w).put("h", h)
                .put("q", quality.id).put("fps", fps),
        )
    }

    private fun stopSink() {
        virtualDisplay?.surface = null
        encoder?.release()
        encoder = null
        handler.removeCallbacks(jpegTick)
        imageReader?.close()
        imageReader = null
        buffer = null
        dirty = false
    }

    private fun onEncodedPacket(type: Int, data: ByteArray) {
        val srv = server ?: return
        val pkt = when (type) {
            H264Encoder.TYPE_CONFIG -> RemoteServer.PKT_CONFIG
            H264Encoder.TYPE_KEY -> RemoteServer.PKT_KEY
            else -> RemoteServer.PKT_DELTA
        }
        srv.publishVideo(pkt, data)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        handler.postDelayed({ reconfigure() }, 300) // rotación: ajusta el tamaño
    }

    // ---------- Modo JPEG (respaldo) ----------

    private fun onImage(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (e: Exception) {
            null
        } ?: return
        try {
            if (reader !== imageReader) return
            val plane = image.planes[0]
            val bufWidth = plane.rowStride / plane.pixelStride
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

    private val jpegTick = object : Runnable {
        override fun run() {
            try {
                encodeJpeg()
            } finally {
                if (running && mode == Mode.JPEG) handler.postDelayed(this, 1000L / quality.jpegFps)
            }
        }
    }

    private fun encodeJpeg() {
        val srv = server ?: return
        val bmp = buffer ?: return
        if (!dirty) return
        dirty = false
        val w = minOf(streamW, bmp.width)
        val h = minOf(streamH, bmp.height)
        val frame = if (bmp.width == w && bmp.height == h) bmp else Bitmap.createBitmap(bmp, 0, 0, w, h)
        jpegOut.reset()
        frame.compress(Bitmap.CompressFormat.JPEG, quality.jpegQuality, jpegOut)
        if (frame !== bmp) frame.recycle()
        srv.publishJpeg(jpegOut.toByteArray())
    }

    // ---------- Órdenes del controlador ----------

    override fun onKeyFrameNeeded() {
        handler.post {
            encoder?.requestKeyFrame()
            dirty = true
        }
    }

    override fun onCommand(msg: JSONObject): String? {
        val type = msg.optString("t")
        val key = msg.optString("k")

        // Órdenes que no requieren el servicio de accesibilidad.
        when (type) {
            "quality" -> {
                val q = StreamQuality.fromId(msg.optString("q"))
                handler.post {
                    quality = q
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(PREF_QUALITY, q.id).apply()
                    videoUnavailable = false // reintenta el video con el nuevo tamaño
                    reconfigure(force = true)
                }
                return null
            }

            "key" -> when (key) {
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
            "swipe" -> {
                val points = parsePoints(msg)
                if (points.size >= 2 && acc.swipe(points, msg.optLong("d", 300))) null
                else "Deslizamiento rechazado"
            }

            "key" -> acc.systemKey(key)
            "text" -> acc.typeText(msg.optString("s"))
            "backspace" -> acc.backspace()
            "enter" -> acc.enter()
            else -> "Orden desconocida"
        }
    }

    /** Admite la trayectoria completa ("p": [[x,y],...]) o solo inicio y fin (x1,y1,x2,y2). */
    private fun parsePoints(msg: JSONObject): List<Pair<Double, Double>> {
        val arr: JSONArray? = msg.optJSONArray("p")
        if (arr != null) {
            return (0 until minOf(arr.length(), 64)).mapNotNull { i ->
                arr.optJSONArray(i)?.let { it.optDouble(0) to it.optDouble(1) }
            }.filter { !it.first.isNaN() && !it.second.isNaN() }
        }
        return listOf(msg.getDouble("x1") to msg.getDouble("y1"), msg.getDouble("x2") to msg.getDouble("y2"))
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
            reconfigure()
            dirty = true
            encoder?.requestKeyFrame()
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
        streamDescription = ""
        handler.removeCallbacksAndMessages(null)
        server?.let {
            it.closeAll()
            it.stop()
        }
        server = null
        screenOnLock?.let { if (it.isHeld) it.release() }
        screenOnLock = null
        stopSink()
        virtualDisplay?.release()
        virtualDisplay = null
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
