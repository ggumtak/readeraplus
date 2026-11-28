package com.ggumtak.readeraplus.sync

import org.json.JSONObject
import java.io.Closeable
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

internal data class ShelfReply(val status: Int, val data: ByteArray) {
    constructor(json: JSONObject) : this(200, json.toString().toByteArray())
}

internal class ShelfHttpStub(private val replies: List<ShelfReply>) : Closeable {
    private val server = ServerSocket(0, 12, InetAddress.getByName("127.0.0.1"))
    val requests = CopyOnWriteArrayList<String>()
    val bodies = CopyOnWriteArrayList<ByteArray>()
    val origin = "http://127.0.0.1:${server.localPort}"
    private val handler = thread(isDaemon = true) {
        for (reply in replies) {
            val socket = try { server.accept() } catch (_: java.net.SocketException) { return@thread }
            socket.use {
                val input = DataInputStream(socket.getInputStream().buffered())
                @Suppress("DEPRECATION") fun line() = input.readLine().orEmpty()
                val request = StringBuilder(URLDecoder.decode(line(), "UTF-8"))
                var size = 0
                while (true) {
                    val h = line()
                    if (h.isEmpty()) break
                    request.append('\n').append(h)
                    if (h.startsWith("Content-Length:", true)) size = h.substringAfter(':').trim().toInt()
                }
                val bytes = ByteArray(size)
                input.readFully(bytes)
                bodies.add(bytes)
                requests.add(request.toString())
                val out = socket.getOutputStream()
                out.write("HTTP/1.1 ${reply.status} Result\r\nContent-Length: ${reply.data.size}\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(reply.data)
            }
        }
    }
    override fun close() { server.close(); handler.join(3000) }
}
