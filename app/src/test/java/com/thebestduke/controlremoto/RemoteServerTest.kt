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
        server.publishFrame(byteArrayOf(1, 2, 3))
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

    @Test
    fun streamsFramesWithFlowControlAndRunsCommands() {
        val client = connect()
        client.json(JSONObject().put("t", "auth").put("pin", "123456"))
        assertTrue(client.texts.poll(5, TimeUnit.SECONDS)!!.getBoolean("ok"))
        assertEquals(1, viewerCounts.poll(5, TimeUnit.SECONDS))

        // Primer fotograma llega; el segundo espera el "ack"; tras el "ack" llega el más reciente.
        server.publishFrame(byteArrayOf(1))
        assertArrayEquals(byteArrayOf(1), client.binaries.poll(5, TimeUnit.SECONDS))
        server.publishFrame(byteArrayOf(2))
        server.publishFrame(byteArrayOf(3))
        assertEquals(null, client.binaries.poll(400, TimeUnit.MILLISECONDS))
        client.json(JSONObject().put("t", "ack"))
        assertArrayEquals(byteArrayOf(3), client.binaries.poll(5, TimeUnit.SECONDS))

        // Fotograma grande (> 64 KB) para validar el envío fragmentado.
        client.json(JSONObject().put("t", "ack"))
        val big = ByteArray(300_000) { (it % 251).toByte() }
        server.publishFrame(big)
        assertArrayEquals(big, client.binaries.poll(5, TimeUnit.SECONDS))

        client.json(JSONObject().put("t", "tap").put("x", 0.25).put("y", 0.75))
        val tap = commands.poll(5, TimeUnit.SECONDS)!!
        assertEquals("tap", tap.getString("t"))
        assertEquals(0.25, tap.getDouble("x"), 1e-9)

        client.json(JSONObject().put("t", "text").put("s", "hola"))
        assertEquals("text", commands.poll(5, TimeUnit.SECONDS)!!.getString("t"))
        val err = client.texts.poll(5, TimeUnit.SECONDS)!!
        assertEquals("err", err.getString("t"))

        client.closeBlocking()
        assertEquals(0, viewerCounts.poll(5, TimeUnit.SECONDS))
    }
}
