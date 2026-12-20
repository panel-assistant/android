package io.panelassistant.android.gecko

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import java.net.InetSocketAddress
import kotlin.concurrent.thread

/**
 * GeckoView opens its WebRTC sockets with the system's default receive buffer (212,992 bytes on every
 * panel measured, Android 8.1 to 14), and a 720p camera's keyframe arrives as one burst larger
 * than that: the kernel drops the overflow and the stream never decodes. With a 1 MiB buffer the
 * same stream played on every run, as it does in the system WebView. GeckoView has no preference for
 * the buffer, but its sockets live in this process, so raise the buffer here, as far as the system
 * maximum allows, on each new network socket without a peer. Android's public API cannot read a
 * socket's type, and that test finds the UDP sockets WebRTC receives on; the few TCP sockets it also
 * finds, listening or still connecting, lose nothing by a larger buffer.
 */
internal object GeckoUdpReceiveBuffers {
    private const val RECEIVE_BUFFER = 1 shl 20
    private const val SCAN_INTERVAL_MS = 1_000L
    private val handled = HashSet<String>()

    fun start() {
        thread(isDaemon = true, name = "gecko-udp-receive-buffers") {
            while (true) {
                runCatching { raise() }
                Thread.sleep(SCAN_INTERVAL_MS)
            }
        }
    }

    private fun raise() {
        val seen = HashSet<String>()
        File("/proc/self/fd").list()?.forEach { name ->
            val socket = runCatching { Os.readlink("/proc/self/fd/$name") }.getOrNull()
            if (socket == null || !socket.startsWith("socket:")) return@forEach
            seen += socket
            if (!handled.add(socket)) return@forEach
            runCatching {
                ParcelFileDescriptor.fromFd(name.toInt()).use { copy ->
                    val fd = copy.fileDescriptor
                    if (Os.getsockname(fd) is InetSocketAddress && !hasPeer(fd)) {
                        Os.setsockoptInt(fd, OsConstants.SOL_SOCKET, OsConstants.SO_RCVBUF, RECEIVE_BUFFER)
                    }
                }
            }
        }
        handled.retainAll(seen)
    }

    private fun hasPeer(fd: FileDescriptor): Boolean = try {
        Os.getpeername(fd)
        true
    } catch (e: ErrnoException) {
        e.errno != OsConstants.ENOTCONN
    }
}
