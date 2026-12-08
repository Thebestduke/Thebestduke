package com.thebestduke.controlremoto

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Servidor HTTP + WebSocket en la red local.
 *  - GET /      entrega la página del controlador (se abre en el navegador del otro celular).
 *  - WS  /ws    transmite la pantalla y recibe las órdenes en JSON.
 *
 * Paquetes binarios: el primer byte indica el tipo.
 *  0 = imagen JPEG (modo de respaldo; el cliente confirma con "ack")
 *  1 = configuración H.264 (SPS/PPS), 2 = fotograma clave H.264, 3 = fotograma H.264
 *
 * Ninguna imagen se envía ni ninguna orden se acepta antes de validar el PIN.
 */
class RemoteServer(
    port: Int,
    private val html: String,
    private val pin: String,
    private val listener: Listener,
) : NanoWSD(port) {

    companion object {
        const val PKT_JPEG: Byte = 0
        const val PKT_CONFIG: Byte = 1
        const val PKT_KEY: Byte = 2
        const val PKT_DELTA: Byte = 3

        /** Máximo de imágenes JPEG sin confirmar por cliente. */
        private const val JPEG_IN_FLIGHT = 2

        /** Si un cliente acumula más que esto sin enviar, se descartan fotogramas hasta el siguiente clave. */
        private const val MAX_QUEUED_BYTES = 1_500_000L
    }

    interface Listener {
        /** Ejecuta una orden; devuelve un mensaje de error para mostrar, o null si salió bien. */
        fun onCommand(msg: JSONObject): String?
        fun onViewersChanged(count: Int)
        fun onKeyFrameNeeded()
    }

    private class Frame(val seq: Long, val packet: ByteArray)

    private val clients = CopyOnWriteArraySet<Client>()

    @Volatile
    private var lastJpeg: Frame? = null
    private var nextSeq = 0L

    @Volatile
    private var modeJson: JSONObject? = null

    @Volatile
    private var videoConfig: ByteArray? = null

    private val authLock = Any()
    private var failedAttempts = 0
    private var lockedUntil = 0L

    private fun viewers() = clients.filter { it.authed }

    fun viewerCount(): Int = viewers().size

    fun hasViewers(): Boolean = clients.any { it.authed }

    /** true si todos los controladores conectados pueden reproducir video H.264. */
    fun allSupportVideo(): Boolean = viewers().all { it.supportsVideo }

    /** Anuncia un cambio de modo o de tamaño; los clientes reinician su reproductor. */
    fun setMode(json: JSONObject) {
        modeJson = json
        videoConfig = null
        lastJpeg = null
        viewers().forEach { it.resetStream(); it.sendJson(json) }
    }

    /** Publica una imagen JPEG; cada cliente la recibe según sus confirmaciones. */
    fun publishJpeg(bytes: ByteArray) {
        lastJpeg = Frame(nextSeq++, packet(PKT_JPEG, bytes))
        clients.forEach { it.offerJpeg() }
    }

    /** Publica un paquete H.264 a todos los controladores. */
    fun publishVideo(type: Byte, data: ByteArray) {
        val pkt = packet(type, data)
        if (type == PKT_CONFIG) {
            videoConfig = pkt
            viewers().forEach { it.sendVideoConfig(pkt) }
            return
        }
        var keyNeeded = false
        viewers().forEach { if (it.offerVideo(pkt, type == PKT_KEY)) keyNeeded = true }
        if (keyNeeded) listener.onKeyFrameNeeded()
    }

    private fun packet(type: Byte, data: ByteArray): ByteArray {
        val out = ByteArray(data.size + 1)
        out[0] = type
        System.arraycopy(data, 0, out, 1, data.size)
        return out
    }

    fun broadcastJson(json: JSONObject) {
        viewers().forEach { it.sendJson(json) }
    }

    fun closeAll() {
        clients.forEach { it.closeQuietly() }
        clients.clear()
    }

    override fun serveHttp(session: IHTTPSession): Response = when (session.uri) {
        "/", "/index.html" -> newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
            .apply { addHeader("Cache-Control", "no-store") }

        else -> newFixedLengthResponse(Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "No encontrado")
    }

    override fun openWebSocket(handshake: IHTTPSession): WebSocket = Client(handshake)

    /** Valida el PIN con bloqueo temporal tras 5 intentos fallidos. Devuelve null si es correcto. */
    private fun checkPin(candidate: String): String? = synchronized(authLock) {
        val now = System.currentTimeMillis()
        if (now < lockedUntil) {
            val secs = (lockedUntil - now + 999) / 1000
            return "Demasiados intentos. Espera $secs s."
        }
        val ok = MessageDigest.isEqual(candidate.toByteArray(), pin.toByteArray())
        if (ok) {
            failedAttempts = 0
            return null
        }
        failedAttempts++
        if (failedAttempts >= 5) {
            failedAttempts = 0
            lockedUntil = now + 60_000
            return "PIN incorrecto. Acceso bloqueado 60 s."
        }
        return "PIN incorrecto"
    }

    inner class Client(handshake: IHTTPSession) : WebSocket(handshake) {
        @Volatile
        var authed = false
            private set

        @Volatile
        var supportsVideo = false
            private set

        private val sender: ExecutorService = Executors.newSingleThreadExecutor()
        private val jpegInFlight = AtomicInteger(0)
        private val queuedBytes = AtomicLong(0)

        @Volatile
        private var sentSeq = -1L

        @Volatile
        private var needKey = true

        fun resetStream() {
            needKey = true
            sentSeq = -1L
            jpegInFlight.set(0)
        }

        fun offerJpeg() {
            if (!authed) return
            val frame = lastJpeg ?: return
            if (frame.seq == sentSeq) return
            if (jpegInFlight.incrementAndGet() > JPEG_IN_FLIGHT) {
                jpegInFlight.decrementAndGet()
                return
            }
            sentSeq = frame.seq
            submit { send(frame.packet) }
        }

        fun sendVideoConfig(pkt: ByteArray) {
            needKey = true
            submit { send(pkt) }
        }

        /** Encola un fotograma H.264. Devuelve true si este cliente necesita un fotograma clave. */
        fun offerVideo(pkt: ByteArray, key: Boolean): Boolean {
            if (!authed || !supportsVideo) return false
            if (queuedBytes.get() > MAX_QUEUED_BYTES) {
                needKey = true // red lenta: se descarta y se espera el próximo fotograma clave
                return true
            }
            if (needKey && !key) return true
            needKey = false
            val size = pkt.size.toLong()
            queuedBytes.addAndGet(size)
            submit(onDone = { queuedBytes.addAndGet(-size) }) { send(pkt) }
            return false
        }

        fun sendJson(json: JSONObject) = submit { send(json.toString()) }

        private fun submit(onDone: () -> Unit = {}, task: () -> Unit) {
            if (sender.isShutdown) {
                onDone()
                return
            }
            try {
                sender.execute {
                    try {
                        task()
                    } catch (e: IOException) {
                        closeQuietly()
                    } finally {
                        onDone()
                    }
                }
            } catch (e: Exception) {
                onDone() // Ejecutor cerrado: el cliente ya se desconectó.
            }
        }

        fun closeQuietly() {
            try {
                close(WebSocketFrame.CloseCode.GoingAway, "Cierre", false)
            } catch (e: Exception) {
                // Sin acción: el socket ya estaba cerrado.
            }
        }

        override fun onOpen() {
            clients.add(this)
        }

        override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
            clients.remove(this)
            sender.shutdownNow()
            if (authed) {
                authed = false
                listener.onViewersChanged(viewerCount())
            }
        }

        override fun onMessage(message: WebSocketFrame) {
            val msg = try {
                JSONObject(message.textPayload ?: return)
            } catch (e: Exception) {
                return
            }
            when (msg.optString("t")) {
                "auth" -> {
                    val error = checkPin(msg.optString("pin"))
                    sendJson(JSONObject().put("t", "auth").put("ok", error == null).put("msg", error ?: ""))
                    if (error == null && !authed) {
                        supportsVideo = msg.optBoolean("h264", false)
                        resetStream()
                        modeJson?.let { sendJson(it) }
                        videoConfig?.let { if (supportsVideo) sendVideoConfig(it) }
                        authed = true
                        listener.onViewersChanged(viewerCount())
                        listener.onKeyFrameNeeded()
                        offerJpeg()
                    }
                }

                "caps" -> if (authed) {
                    // El navegador no pudo reproducir el video: se pasa al modo de imágenes.
                    supportsVideo = msg.optBoolean("h264", false)
                    listener.onViewersChanged(viewerCount())
                }

                "keyreq" -> if (authed) {
                    needKey = true
                    listener.onKeyFrameNeeded()
                }

                "ack" -> {
                    if (jpegInFlight.decrementAndGet() < 0) jpegInFlight.set(0)
                    offerJpeg()
                }

                else -> if (authed) {
                    val error = try {
                        listener.onCommand(msg)
                    } catch (e: Exception) {
                        "Error: ${e.message}"
                    }
                    if (error != null) sendJson(JSONObject().put("t", "err").put("msg", error))
                }
            }
        }

        override fun onPong(pong: WebSocketFrame?) = Unit

        override fun onException(exception: IOException?) {
            clients.remove(this)
        }
    }
}
