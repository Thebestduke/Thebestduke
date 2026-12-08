package com.thebestduke.controlremoto

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Prueba de extremo a extremo del protocolo: HTTP, PIN, fotogramas con "ack" y órdenes. */
class RemoteServerTest {

    private val commands = LinkedBlockingQueue<JSONObject>()
    private val viewerCounts = LinkedBlockingQueue<Int>()
    private val keyRequests = java.util.concurrent.atomic.AtomicInteger()
    private lateinit var server: RemoteServer
    private var port = 0

    @Before
    fun setUp() {
        port = ServerSocket(0).use { it.localPort }
        server = RemoteServer(port, "<html>controlador</html>", "123456", object : RemoteServer.Listener {
            override fun onCommand(msg: JSONObject): String? {
                commands.put(msg)
                return if (msg.optString("t") == "text") "Toca primero un campo de texto" else null
            }

            override fun onViewersChanged(count: Int) {
                viewerCounts.put(count)
            }

            override fun onKeyFrameNeeded() {
                keyRequests.incrementAndGet()
            }
        })
        server.start(0, true)
    }

    @After
    fun tearDown() {
        server.closeAll()
        server.stop()
    }

    private inner class Client : WebSocketClient(URI("ws://127.0.0.1:$port/ws")) {
        val texts = LinkedBlockingQueue<JSONObject>()
        val binaries = LinkedBlockingQueue<ByteArray>()

        override fun onOpen(handshakedata: ServerHandshake?) = Unit
        override fun onMessage(message: String) {
            texts.put(JSONObject(message))
        }

        override fun onMessage(bytes: ByteBuffer) {
            val arr = ByteArray(bytes.remaining())
            bytes.get(arr)
            binaries.put(arr)
        }

        override fun onClose(code: Int, reason: String?, remote: Boolean) = Unit
        override fun onError(ex: Exception?) = Unit

        fun json(obj: JSONObject) = send(obj.toString())
    }

    private fun connect(): Client = Client().also { assertTrue(it.connectBlocking(5, TimeUnit.SECONDS)) }

    @Test
    fun servesControllerPage() {
        val conn = URL("http://127.0.0.1:$port/").openConnection() as HttpURLConnection
        assertEquals(200, conn.responseCode)
        assertTrue(conn.contentType.startsWith("text/html"))
        assertTrue(conn.inputStream.bufferedReader().readText().contains("controlador"))
    }

    @Test
    fun rejectsWrongPinAndIgnoresCommands() {
        val client = connect()
        client.json(JSONObject().put("t", "tap").put("x", 0.5).put("y", 0.5))
        client.json(JSONObject().put("t", "auth").put("pin", "000000"))
        val reply = client.texts.poll(5, TimeUnit.SECONDS)!!
        assertFalse(reply.getBoolean("ok"))
        assertEquals("PIN incorrecto", reply.getString("msg"))
        server.publishJpeg(byteArrayOf(1, 2, 3))
        assertEquals(null, client.binaries.poll(500, TimeUnit.MILLISECONDS))
        assertTrue(commands.isEmpty())
    }

    @Test
    fun locksAfterFiveWrongAttempts() {
        val client = connect()
        repeat(5) { client.json(JSONObject().put("t", "auth").put("pin", "999999")) }
        repeat(5) { client.texts.poll(5, TimeUnit.SECONDS)!! }
        client.json(JSONObject().put("t", "auth").put("pin", "123456"))
        val reply = client.texts.poll(5, TimeUnit.SECONDS)!!
        assertFalse("el PIN correcto debe esperar al fin del bloqueo", reply.getBoolean("ok"))
        assertTrue(reply.getString("msg").startsWith("Demasiados intentos"))
    }

    private fun jpeg(vararg b: Byte) = byteArrayOf(RemoteServer.PKT_JPEG, *b)

    @Test
    fun streamsJpegWithFlowControlAndRunsCommands() {
        val client = connect()
        client.json(JSONObject().put("t", "auth").put("pin", "123456").put("h264", false))
        assertTrue(client.texts.poll(5, TimeUnit.SECONDS)!!.getBoolean("ok"))
        assertEquals(1, viewerCounts.poll(5, TimeUnit.SECONDS))

        // Hasta 2 imágenes sin confirmar; la tercera espera un "ack" y entonces llega la más reciente.
        server.publishJpeg(byteArrayOf(1))
        assertArrayEquals(jpeg(1), client.binaries.poll(5, TimeUnit.SECONDS))
        server.publishJpeg(byteArrayOf(2))
        assertArrayEquals(jpeg(2), client.binaries.poll(5, TimeUnit.SECONDS))
        server.publishJpeg(byteArrayOf(3))
        server.publishJpeg(byteArrayOf(4))
        assertEquals(null, client.binaries.poll(400, TimeUnit.MILLISECONDS))
        client.json(JSONObject().put("t", "ack"))
        assertArrayEquals(jpeg(4), client.binaries.poll(5, TimeUnit.SECONDS))

        // Imagen grande (> 64 KB) para validar el envío fragmentado.
        client.json(JSONObject().put("t", "ack"))
        client.json(JSONObject().put("t", "ack"))
        val big = ByteArray(300_000) { (it % 251).toByte() }
        server.publishJpeg(big)
        assertArrayEquals(byteArrayOf(RemoteServer.PKT_JPEG) + big, client.binaries.poll(5, TimeUnit.SECONDS))

        client.json(JSONObject().put("t", "swipe").put("p", org.json.JSONArray("[[0.5,0.8],[0.5,0.5],[0.5,0.2]]")).put("d", 300))
        val swipe = commands.poll(5, TimeUnit.SECONDS)!!
        assertEquals(3, swipe.getJSONArray("p").length())

        client.json(JSONObject().put("t", "text").put("s", "hola"))
        assertEquals("text", commands.poll(5, TimeUnit.SECONDS)!!.getString("t"))
        assertEquals("err", client.texts.poll(5, TimeUnit.SECONDS)!!.getString("t"))

        client.closeBlocking()
        assertEquals(0, viewerCounts.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun streamsVideoStartingAtKeyFrame() {
        server.setMode(JSONObject().put("t", "mode").put("m", "h264").put("w", 720).put("h", 1560))
        server.publishVideo(RemoteServer.PKT_CONFIG, byteArrayOf(9, 9))

        val client = connect()
        client.json(JSONObject().put("t", "auth").put("pin", "123456").put("h264", true))
        assertTrue(client.texts.poll(5, TimeUnit.SECONDS)!!.getBoolean("ok"))
        // Al entrar recibe el modo vigente y la configuración del códec, y se pide un fotograma clave.
        assertEquals("h264", client.texts.poll(5, TimeUnit.SECONDS)!!.getString("m"))
        assertArrayEquals(byteArrayOf(RemoteServer.PKT_CONFIG, 9, 9), client.binaries.poll(5, TimeUnit.SECONDS))
        assertTrue(keyRequests.get() >= 1)

        // Los fotogramas intermedios se descartan hasta que llega uno clave.
        server.publishVideo(RemoteServer.PKT_DELTA, byteArrayOf(1))
        assertEquals(null, client.binaries.poll(300, TimeUnit.MILLISECONDS))
        server.publishVideo(RemoteServer.PKT_KEY, byteArrayOf(2))
        server.publishVideo(RemoteServer.PKT_DELTA, byteArrayOf(3))
        assertArrayEquals(byteArrayOf(RemoteServer.PKT_KEY, 2), client.binaries.poll(5, TimeUnit.SECONDS))
        assertArrayEquals(byteArrayOf(RemoteServer.PKT_DELTA, 3), client.binaries.poll(5, TimeUnit.SECONDS))

        // Si el navegador no puede reproducir video, lo informa y el servidor recalcula el modo.
        client.json(JSONObject().put("t", "caps").put("h264", false))
        assertEquals(1, viewerCounts.poll(5, TimeUnit.SECONDS)) // al autenticarse
        assertEquals(1, viewerCounts.poll(5, TimeUnit.SECONDS)) // tras "caps"
        assertFalse(server.allSupportVideo())
    }
}
