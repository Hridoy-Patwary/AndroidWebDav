package com.example.webdav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.Socket

class WebDavServerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `webdav server supports options propfind put get mkcol move lock unlock delete`() {
        val root = tempFolder.newFolder("shared")
        File(root, "hello world.txt").writeText("Hello DAVShare!")

        val storage = FileDavStorage(root, "TestShare")
        val server = WebDavServer(
            port = 0,
            storage = storage,
            readOnly = false,
            onActivity = {},
            onRequestCountChanged = {},
        )
        server.start()
        val port = server.actualPort

        try {
            // 1. OPTIONS
            val optionsResp = sendRawHttp(port, "OPTIONS / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(optionsResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(optionsResp.contains("DAV: 1, 2"))

            // 2. PROPFIND depth 1
            val propfindResp = sendRawHttp(
                port,
                "PROPFIND / HTTP/1.1\r\nHost: localhost\r\nDepth: 1\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
            )
            assertTrue(propfindResp.startsWith("HTTP/1.1 207 Multi-Status"))
            assertTrue(propfindResp.contains("hello%20world.txt"))
            assertTrue(propfindResp.contains("<D:displayname>hello world.txt</D:displayname>"))

            // 3. GET with space in filename
            val getResp = sendRawHttp(port, "GET /hello%20world.txt HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(getResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(getResp.endsWith("Hello DAVShare!"))

            // 4. GET Range 206
            val rangeResp = sendRawHttp(
                port,
                "GET /hello%20world.txt HTTP/1.1\r\nHost: localhost\r\nRange: bytes=6-13\r\nConnection: close\r\n\r\n",
            )
            assertTrue(rangeResp.startsWith("HTTP/1.1 206 Partial Content"))
            assertTrue(rangeResp.endsWith("DAVShare"))

            // 5. MKCOL
            val mkcolResp = sendRawHttp(port, "MKCOL /docs HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(mkcolResp.startsWith("HTTP/1.1 201 Created"))
            assertTrue(File(root, "docs").isDirectory)

            // 6. PUT
            val payload = "Uploaded content"
            val putResp = sendRawHttp(
                port,
                "PUT /docs/note.txt HTTP/1.1\r\nHost: localhost\r\nContent-Length: ${payload.length}\r\nConnection: close\r\n\r\n$payload",
            )
            assertTrue(putResp.startsWith("HTTP/1.1 201 Created"))
            assertEquals("Uploaded content", File(root, "docs/note.txt").readText())

            // 7. MOVE
            val moveResp = sendRawHttp(
                port,
                "MOVE /docs/note.txt HTTP/1.1\r\nHost: localhost\r\nDestination: http://localhost:$port/docs/renamed.txt\r\nConnection: close\r\n\r\n",
            )
            assertTrue(moveResp.startsWith("HTTP/1.1 201 Created"))
            assertFalse(File(root, "docs/note.txt").exists())
            assertTrue(File(root, "docs/renamed.txt").exists())

            // 8. LOCK & UNLOCK
            val lockResp = sendRawHttp(port, "LOCK /docs/renamed.txt HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            assertTrue(lockResp.startsWith("HTTP/1.1 200 OK"))
            val tokenLine = lockResp.lines().first { it.startsWith("Lock-Token:") }
            val lockToken = tokenLine.substringAfter("Lock-Token:").trim()
            val unlockResp = sendRawHttp(
                port,
                "UNLOCK /docs/renamed.txt HTTP/1.1\r\nHost: localhost\r\nLock-Token: $lockToken\r\nConnection: close\r\n\r\n",
            )
            assertTrue(unlockResp.startsWith("HTTP/1.1 204 No Content"))

            // 9. DELETE
            val deleteResp = sendRawHttp(port, "DELETE /docs HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(deleteResp.startsWith("HTTP/1.1 204 No Content"))
            assertFalse(File(root, "docs").exists())
        } finally {
            server.stop()
        }
    }

    @Test
    fun `read only mode blocks writes`() {
        val root = tempFolder.newFolder("ro_share")
        val server = WebDavServer(
            port = 0,
            storage = FileDavStorage(root, "ReadOnly"),
            readOnly = true,
            onActivity = {},
            onRequestCountChanged = {},
        )
        server.start()
        try {
            val resp = sendRawHttp(
                server.actualPort,
                "MKCOL /forbidden HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n",
            )
            assertTrue(resp.startsWith("HTTP/1.1 403 Forbidden"))
            assertFalse(File(root, "forbidden").exists())
        } finally {
            server.stop()
        }
    }

    private fun sendRawHttp(port: Int, rawRequest: String): String {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5000
            socket.getOutputStream().write(rawRequest.toByteArray(Charsets.UTF_8))
            socket.getOutputStream().flush()
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            return reader.readText()
        }
    }
}
