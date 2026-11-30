package app.xt20

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN

data class Photo(val handle: Int, val name: String, val size: Long, val date: String) {
    val key: String get() = "$name|$size"
}

/** Minimal PTP/IP client for Fujifilm cameras (command port 55740, event port 55741). */
class PtpIp : Closeable {
    private lateinit var cmd: Socket
    private lateinit var evt: Socket
    private var tx = 0

    private fun sock(host: String, port: Int) =
        Socket().also { it.connect(InetSocketAddress(host, port), 5000); it.soTimeout = 15000 }

    private fun send(s: Socket, type: Int, body: ByteArray) {
        val b = ByteBuffer.allocate(8 + body.size).order(LITTLE_ENDIAN)
        b.putInt(8 + body.size).putInt(type).put(body)
        s.getOutputStream().apply { write(b.array()); flush() }
    }

    private fun readFully(s: Socket, n: Int): ByteArray {
        val buf = ByteArray(n); var off = 0
        val i = s.getInputStream()
        while (off < n) { val r = i.read(buf, off, n - off); if (r < 0) error("Camera closed connection"); off += r }
        return buf
    }

    private fun recv(s: Socket): Pair<Int, ByteArray> {
        val h = ByteBuffer.wrap(readFully(s, 8)).order(LITTLE_ENDIAN)
        val len = h.int; val type = h.int
        return type to readFully(s, len - 8)
    }

    fun connect(host: String = "192.168.0.1") {
        val errs = StringBuilder()
        for (withVer in listOf(true, false)) {
            try { handshake(host, withVer); return }
            catch (e: Exception) { errs.append("[version=$withVer] ${e.message}  "); close(); Thread.sleep(1000) }
        }
        error(errs.toString())
    }

    private fun handshake(host: String, withVer: Boolean) {
        cmd = sock(host, 55740)
        val guid = ByteArray(16) { (it * 7 + 3).toByte() }  // fixed so the camera sees the same "device" each time
        val name = "XT20 Import".toByteArray(Charsets.UTF_16LE) + byteArrayOf(0, 0)
        var payload = guid + name
        if (withVer) payload += ByteBuffer.allocate(4).order(LITTLE_ENDIAN).putInt(0x00010000).array()
        send(cmd, 1, payload)                                 // Init Command Request
        val (t, body) = recv(cmd)
        if (t == 5) {
            val r = if (body.size >= 4) ByteBuffer.wrap(body).order(LITTLE_ENDIAN).int else -1
            error("camera sent Init Fail, reason code $r")
        }
        check(t == 2) { "unexpected packet type $t" }
        evt = sock(host, 55741)
        send(evt, 3, body.copyOfRange(0, 4))                  // Init Event Request (connection number)
        val et = recv(evt).first
        check(et == 4) { "event channel refused (packet type $et)" }
        tx = 0
        op(0x1002, 1)                                         // OpenSession
    }

    @Synchronized
    fun op(code: Int, vararg p: Int): ByteArray {
        val b = ByteBuffer.allocate(10 + 4 * p.size).order(LITTLE_ENDIAN)
        b.putInt(1).putShort(code.toShort()).putInt(tx++)
        p.forEach { b.putInt(it) }
        send(cmd, 6, b.array())                               // Operation Request
        val data = ByteArrayOutputStream()
        while (true) {
            val (t, body) = recv(cmd)
            when (t) {
                10, 12 -> data.write(body, 4, body.size - 4)  // Data / End Data
                7 -> {                                        // Operation Response
                    val rc = ByteBuffer.wrap(body).order(LITTLE_ENDIAN).short.toInt() and 0xFFFF
                    check(rc == 0x2001) { "PTP error 0x%04X on op 0x%04X".format(rc, code) }
                    return data.toByteArray()
                }
            }
        }
    }

    private fun ByteBuffer.str(): String {
        val n = get().toInt() and 0xFF
        val sb = StringBuilder()
        repeat(n) { val c = short.toInt().toChar(); if (c != '\u0000') sb.append(c) }
        return sb.toString()
    }

    fun list(): List<Photo> {
        val b = ByteBuffer.wrap(op(0x1007, -1, 0, 0)).order(LITTLE_ENDIAN)  // GetObjectHandles, all storages
        val handles = List(b.int) { b.int }
        return handles.map { info(it) }.filter { it.name.isNotEmpty() }
    }

    fun info(h: Int): Photo {
        val b = ByteBuffer.wrap(op(0x1008, h)).order(LITTLE_ENDIAN)         // GetObjectInfo
        b.position(8); val size = b.int.toLong() and 0xFFFFFFFFL
        b.position(52); val name = b.str(); val date = b.str()
        return Photo(h, name, size, date)
    }

    fun thumb(h: Int) = op(0x100A, h)   // GetThumb
    fun full(h: Int) = op(0x1009, h)    // GetObject

    override fun close() { runCatching { cmd.close() }; runCatching { evt.close() } }
}
