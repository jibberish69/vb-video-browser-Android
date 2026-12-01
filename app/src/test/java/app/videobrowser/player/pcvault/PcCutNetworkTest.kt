package app.videobrowser.player.pcvault

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.videobrowser.player.edits.VideoFiles
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PcCutNetworkTest {
    private fun line(input: InputStream): String {
        val text = StringBuilder()
        while (text.length < 4096) {
            val c = input.read()
            if (c < 0) throw EOFException()
            if (c == 10) return text.toString()
            if (c != 13) text.append(c.toChar())
        }
        error("Unexpected request header length")
    }

    @Test fun signsTheSubmittedRangeAndChecksTheResultBeforeImport() {
        val app: Application = ApplicationProvider.getApplicationContext()
        val key = ByteArray(32) { it.toByte() }
        val network = VaultCrypto.netKey(key)
        val plain = ByteArray(8000) { (it and 255).toByte() }
        val id = VaultCrypto.randomBytes(16)
        val sealed = ByteArrayOutputStream().also {
            VaultCrypto.seal(key, JSONObject().put("name", "Return.mp4").put("size", plain.size).toString().toByteArray(), plain.inputStream(), it, fileId = id)
        }.toByteArray()
        val dir = VideoFiles.fromAppsDir(app).apply { deleteRecursively(); mkdirs() }

        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 12_000
            val request = PcCutRequest("http://127.0.0.1:${server.localPort}", "a".repeat(32), 1250, 4500, "b".repeat(32))
            val executor = Executors.newSingleThreadExecutor()
            val fixture = executor.submit {
                // First transfer gets a valid receipt and the retry gets an unrelated receipt.
                repeat(4) { index ->
                    server.accept().use { socket ->
                        socket.soTimeout = 10_000
                        val input = socket.getInputStream().buffered()
                        val route = line(input)
                        val headers = mutableMapOf<String, String>()
                        while (true) {
                            val h = line(input)
                            if (h.isEmpty()) break
                            headers[h.substringBefore(':').lowercase()] = h.substringAfter(':').trim()
                        }
                        val output = socket.getOutputStream()
                        if (index % 2 == 0) {
                            assertTrue(route.startsWith("GET /vbv/1/hello?nonce="))
                            val nonce = VaultCrypto.unhex(route.substringAfter("nonce=").substringBefore(' '))!!
                            val proof = VaultCrypto.hex(VaultCrypto.hmac(network, "server".toByteArray(), nonce))
                            val data = JSONObject().put("proof", proof).toString().toByteArray()
                            output.write("HTTP/1.1 200 OK\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n".toByteArray(US_ASCII))
                            output.write(data)
                        } else {
                            assertTrue(route.startsWith("POST /vbv/1/cut "))
                            val body = ByteArray(headers.getValue("content-length").toInt())
                            DataInputStream(input).readFully(body)
                            val details = JSONObject(String(body, Charsets.UTF_8))
                            assertEquals(request.jobId, details.getString("jobId"))
                            assertEquals(request.source, details.getString("source"))
                            assertEquals(request.startMs, details.getLong("startMs"))
                            assertEquals(request.endMs, details.getLong("endMs"))
                            val mac = VaultCrypto.hmac(network, "cut".toByteArray(), headers.getValue("x-vbv-time").toByteArray(), body)
                            assertEquals(VaultCrypto.hex(mac), headers["x-vbv-auth"])
                            val job = if (index == 1) VaultCrypto.unhex(request.jobId)!! else ByteArray(16)
                            val proof = VaultCrypto.hex(VaultCrypto.hmac(network, "cut-result".toByteArray(), job, id))
                            output.write("HTTP/1.1 200 OK\r\nX-VBV-Result: $proof\r\nContent-Length: ${sealed.size}\r\nConnection: close\r\n\r\n".toByteArray(US_ASCII))
                            output.write(sealed)
                        }
                        output.flush()
                    }
                }
            }
            try {
                val saved = PcRemoteCut.run(app, key, request)
                assertArrayEquals(plain, java.io.File(android.net.Uri.parse(saved.uri).path!!).readBytes())
                assertTrue(runCatching { PcRemoteCut.run(app, key, request) }.isFailure)
                assertEquals(1, dir.listFiles()!!.size)
                fixture.get(15, TimeUnit.SECONDS)
            } finally {
                executor.shutdownNow()
            }
        }
    }
}
