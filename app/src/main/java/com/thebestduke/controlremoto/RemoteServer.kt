package com.thebestduke.controlremoto

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Servidor HTTP + WebSocket en la red local.
 *  - GET /      entrega la página del controlador (se abre en el navegador del otro celular).
 *  - WS  /ws    transmite la pantalla (JPEG) y recibe las órdenes en JSON.
 * Ninguna orden se acepta antes de validar el PIN.
 */
class RemoteServer(
    port: Int,
    private val html: String,
    private val pin: String,
    private val listener: Listener,
) : NanoWSD(port) {

    interface Listener {
        /** Ejecuta una orden; devuelve un mensaje de error para mostrar, o null si salió bien. */
        fun onCommand(msg: JSONObject): String?
        fun onViewersChanged(count: Int)
    }

    private class Frame(val seq: Long, val bytes: ByteArray)

    private val clients = CopyOnWriteArraySet<Client>()

    @Volatile
    private var lastFrame: Frame? = null
    private var nextSeq = 0L

    private val authLock = Any()
    private var failedAttempts = 0
    private var lockedUntil = 0L

    fun viewerCount(): Int = clients.count { it.authed }

    fun hasViewers(): Boolean = clients.any { it.authed }

    /** Publica un fotograma nuevo; cada cliente lo recibe cuando confirmó el anterior. */
    fun publishFrame(bytes: ByteArray) {
        lastFrame = Frame(nextSeq++, bytes)
        clients.forEach { it.offerFrame() }
    }

    fun broadcastJson(json: JSONObject) {
        clients.filter { it.authed }.forEach { it.sendJson(json) }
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

        private val sender: ExecutorService = Executors.newSingleThreadExecutor()
        private val awaitingAck = AtomicBoolean(false)

        @Volatile
        private var sentSeq = -1L

        fun offerFrame() {
            if (!authed) return
            val frame = lastFrame ?: return
            if (frame.seq == sentSeq) return
            if (!awaitingAck.compareAndSet(false, true)) return
            sentSeq = frame.seq
            submit { send(frame.bytes) }
        }

        fun sendJson(json: JSONObject) = submit { send(json.toString()) }

        private fun submit(task: () -> Unit) {
            if (sender.isShutdown) return
            try {
                sender.execute {
                    try {
                        task()
                    } catch (e: IOException) {
                        closeQuietly()
                    }
                }
            } catch (e: Exception) {
                // Ejecutor cerrado: el cliente ya se desconectó.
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
                        authed = true
                        listener.onViewersChanged(viewerCount())
                        offerFrame()
                    }
                }

                "ack" -> {
                    awaitingAck.set(false)
                    offerFrame()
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
