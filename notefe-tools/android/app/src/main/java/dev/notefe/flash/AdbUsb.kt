package dev.notefe.flash

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Minimal ADB-over-USB host (no auth: works with TWRP, which accepts unauthenticated adb). */
class AdbUsb(private val mgr: UsbManager, private val dev: UsbDevice) {
    companion object {
        const val A_CNXN = 0x4e584e43
        const val A_AUTH = 0x48545541
        const val A_OPEN = 0x4e45504f
        const val A_OKAY = 0x59414b4f
        const val A_CLSE = 0x45534c43
        const val A_WRTE = 0x45545257

        fun findInterface(d: UsbDevice): UsbInterface? {
            for (i in 0 until d.interfaceCount) {
                val f = d.getInterface(i)
                if (f.interfaceClass == 255 && f.interfaceSubclass == 66 && f.interfaceProtocol == 1) return f
            }
            return null
        }
    }

    private var conn: UsbDeviceConnection? = null
    private lateinit var iface: UsbInterface
    private lateinit var epIn: UsbEndpoint
    private lateinit var epOut: UsbEndpoint
    private var maxData = 4096
    private var nextId = 1
    var banner = ""

    class Msg(val cmd: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

    fun connect() {
        iface = findInterface(dev) ?: throw Exception("no ADB interface on device")
        for (i in 0 until iface.endpointCount) {
            val e = iface.getEndpoint(i)
            if (e.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (e.direction == UsbConstants.USB_DIR_IN) epIn = e else epOut = e
            }
        }
        val c = mgr.openDevice(dev) ?: throw Exception("cannot open USB device")
        if (!c.claimInterface(iface, true)) throw Exception("cannot claim interface")
        conn = c
        send(A_CNXN, 0x01000001, 256 * 1024, "host::\u0000".toByteArray())
        while (true) {
            val m = read()
            if (m.cmd == A_CNXN) {
                maxData = minOf(m.arg1, 65536).coerceAtLeast(4096)
                banner = String(m.data).trim('\u0000')
                return
            }
            if (m.cmd == A_AUTH) throw Exception("device asks for adb authorization (TWRP normally does not)")
        }
    }

    fun close() { try { conn?.releaseInterface(iface); conn?.close() } catch (_: Exception) {} }

    private fun send(cmd: Int, a0: Int, a1: Int, data: ByteArray) {
        val h = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        var sum = 0
        for (b in data) sum += (b.toInt() and 0xFF)
        h.putInt(cmd).putInt(a0).putInt(a1).putInt(data.size).putInt(sum).putInt(cmd.inv())
        val c = conn!!
        if (c.bulkTransfer(epOut, h.array(), 24, 10000) != 24) throw Exception("usb write failed")
        var off = 0
        while (off < data.size) {
            val n = minOf(data.size - off, 16384)
            val r = c.bulkTransfer(epOut, data, off, n, 20000)
            if (r <= 0) throw Exception("usb write failed")
            off += r
        }
    }

    private fun readFully(buf: ByteArray, len: Int) {
        var off = 0
        val c = conn!!
        while (off < len) {
            val r = c.bulkTransfer(epIn, buf, off, len - off, 30000)
            if (r < 0) throw Exception("usb read timeout")
            off += r
        }
    }

    private fun read(): Msg {
        val hb = ByteArray(24)
        readFully(hb, 24)
        val h = ByteBuffer.wrap(hb).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = h.int; val a0 = h.int; val a1 = h.int; val len = h.int
        val data = ByteArray(len)
        if (len > 0) readFully(data, len)
        return Msg(cmd, a0, a1, data)
    }

    inner class Stream(val local: Int, val remote: Int) {
        private var pending = ByteArray(0)
        private var closed = false

        fun write(b: ByteArray) {
            var off = 0
            while (off < b.size) {
                val n = minOf(maxData, b.size - off)
                send(A_WRTE, local, remote, b.copyOfRange(off, off + n))
                while (true) {
                    val m = read()
                    if (m.cmd == A_OKAY && m.arg1 == local) break
                    if (m.cmd == A_CLSE) throw Exception("stream closed by device")
                }
                off += n
            }
        }

        /** next data packet from device, or null when closed */
        fun readPacket(): ByteArray? {
            if (closed) return null
            while (true) {
                val m = read()
                if (m.cmd == A_WRTE && m.arg1 == local) {
                    send(A_OKAY, local, remote, ByteArray(0))
                    return m.data
                }
                if (m.cmd == A_CLSE) { closed = true; return null }
            }
        }

        fun need(n: Int) {
            while (pending.size < n) {
                val p = readPacket() ?: throw Exception("device closed early")
                pending += p
            }
        }

        fun take(n: Int): ByteArray {
            need(n)
            val r = pending.copyOfRange(0, n)
            pending = pending.copyOfRange(n, pending.size)
            return r
        }

        fun close() { if (!closed) { try { send(A_CLSE, local, remote, ByteArray(0)) } catch (_: Exception) {}; closed = true } }
    }

    fun open(service: String): Stream {
        val id = nextId++
        send(A_OPEN, id, 0, (service + "\u0000").toByteArray())
        while (true) {
            val m = read()
            if (m.cmd == A_OKAY && m.arg1 == id) return Stream(id, m.arg0)
            if (m.cmd == A_CLSE) throw Exception("device refused: $service")
        }
    }

    fun shell(cmd: String): String {
        val s = open("shell:$cmd")
        val out = ByteArrayOutputStream()
        while (true) { out.write(s.readPacket() ?: break) }
        return out.toString("UTF-8").replace("\r", "")
    }

    private fun le(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    fun push(input: InputStream, remotePath: String, progress: (Long) -> Unit) {
        val s = open("sync:")
        val spec = "$remotePath,33206".toByteArray()
        s.write("SEND".toByteArray() + le(spec.size) + spec)
        val chunk = minOf(maxData - 8, 65536)
        val buf = ByteArray(chunk)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            s.write("DATA".toByteArray() + le(n) + buf.copyOf(n))
            total += n
            progress(total)
        }
        s.write("DONE".toByteArray() + le((System.currentTimeMillis() / 1000).toInt()))
        val id = String(s.take(4)); val len = ByteBuffer.wrap(s.take(4)).order(ByteOrder.LITTLE_ENDIAN).int
        if (id != "OKAY") { val msg = String(s.take(len)); s.close(); throw Exception("push failed: $msg") }
        s.write("QUIT".toByteArray() + le(0))
        s.close()
    }

    fun pull(remotePath: String, out: OutputStream, progress: (Long) -> Unit) {
        val s = open("sync:")
        val p = remotePath.toByteArray()
        s.write("RECV".toByteArray() + le(p.size) + p)
        var total = 0L
        while (true) {
            val id = String(s.take(4))
            val len = ByteBuffer.wrap(s.take(4)).order(ByteOrder.LITTLE_ENDIAN).int
            when (id) {
                "DATA" -> { out.write(s.take(len)); total += len; progress(total) }
                "DONE" -> break
                else -> { val msg = String(s.take(len)); s.close(); throw Exception("pull failed: $msg") }
            }
        }
        s.write("QUIT".toByteArray() + le(0))
        s.close()
    }
}
