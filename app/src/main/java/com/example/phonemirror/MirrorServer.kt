package com.example.phonemirror

import android.content.res.AssetManager
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoHTTPD.Response.Status
import fi.iki.elonen.NanoWSD
import fi.iki.elonen.NanoWSD.WebSocket
import fi.iki.elonen.NanoWSD.WebSocketFrame
import fi.iki.elonen.NanoWSD.WebSocketFrame.CloseCode
import fi.iki.elonen.NanoWSD.WebSocketFrame.OpCode
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * HTTP page + WebSocket (/ws?pin=XXXXXX&codec=h264|jpeg).
 *
 * Binary frames to the browser: [1 byte type][payload]
 *   1 = JPEG, 2 = H.264 keyframe (SPS/PPS + IDR, Annex B), 3 = H.264 delta frame.
 * Text frames from the browser: JSON. "ping" is echoed, "keyframe" asks for a new IDR, the rest is input.
 */
class MirrorServer(
    port: Int,
    private val pin: String,
    private val assets: AssetManager,
    private val onInput: (JSONObject) -> Unit,
    private val onClientsChanged: () -> Unit,
    private val onNeedKeyframe: () -> Unit,
) : NanoWSD(port) {

    companion object {
        const val TYPE_JPEG = 1
        const val TYPE_KEY = 2
        const val TYPE_DELTA = 3
        const val TYPE_AUDIO = 4   // raw PCM, 48 kHz, 16-bit, stereo, little-endian
        private const val MAX_FAILURES = 5
        private const val LOCKOUT_MS = 60_000L
    }

    private val clients = CopyOnWriteArraySet<Client>()
    private val pool = Executors.newCachedThreadPool()
    private var failures = 0
    private var lockedUntil = 0L

    fun hasH264() = clients.any { it.h264 }
    fun hasJpeg() = clients.any { !it.h264 }

    fun broadcastJpeg(frame: ByteArray) { for (c in clients) c.pushJpeg(frame) }
    fun broadcastVideo(frame: ByteArray, key: Boolean) { for (c in clients) c.pushVideo(frame, key) }
    fun hasClients() = clients.isNotEmpty()
    fun broadcastAudio(frame: ByteArray) { for (c in clients) c.pushAudio(frame) }
    fun broadcastText(s: String) { for (c in clients) c.pushText(s) }

    private fun removeClient(c: Client) {
        if (clients.remove(c)) onClientsChanged()
    }

    override fun serveHttp(session: IHTTPSession): Response {
        val uri = session.uri
        if (uri == "/" || uri == "/index.html") {
            val r = NanoHTTPD.newChunkedResponse(Status.OK, "text/html; charset=utf-8", assets.open("index.html"))
            r.addHeader("Cache-Control", "no-store")
            return r
        }
        return NanoHTTPD.newFixedLengthResponse(Status.NOT_FOUND, "text/plain", "Not found")
    }

    override fun openWebSocket(handshake: IHTTPSession): WebSocket {
        val given = handshake.parameters["pin"]?.firstOrNull() ?: ""
        val h264 = handshake.parameters["codec"]?.firstOrNull() == "h264"
        var ok = false
        synchronized(this) {
            val now = System.currentTimeMillis()
            if (now >= lockedUntil) {
                ok = MessageDigest.isEqual(pin.toByteArray(), given.toByteArray())
                if (ok) {
                    failures = 0
                } else if (++failures >= MAX_FAILURES) {
                    failures = 0
                    lockedUntil = now + LOCKOUT_MS
                }
            }
        }
        return Client(handshake, ok, h264)
    }

    override fun stop() {
        super.stop()
        for (c in clients) try { c.close(CloseCode.GoingAway, "", false) } catch (_: IOException) {}
        clients.clear()
        pool.shutdownNow()
    }

    private inner class Client(h: IHTTPSession, private val authed: Boolean, val h264: Boolean) : WebSocket(h) {
        private val busy = AtomicBoolean(false)
        private val audioBusy = AtomicBoolean(false)
        // H.264 can't skip delta frames, so after any drop we wait for the next keyframe.
        @Volatile private var needKey = true

        private fun sendAsync(frame: ByteArray) {
            pool.execute {
                try {
                    send(frame)
                } catch (e: IOException) {
                    removeClient(this)
                } finally {
                    busy.set(false)
                }
            }
        }

        fun pushJpeg(frame: ByteArray) {
            if (h264 || !busy.compareAndSet(false, true)) return // slow client: skip, latest frame wins
            sendAsync(frame)
        }

        fun pushVideo(frame: ByteArray, key: Boolean) {
            if (!h264) return
            if (needKey && !key) return
            if (!busy.compareAndSet(false, true)) {
                needKey = true
                onNeedKeyframe()
                return
            }
            if (key) needKey = false
            sendAsync(frame)
        }

        // Audio can't be queued without adding delay, so a slow client simply loses a 20 ms chunk.
        fun pushAudio(frame: ByteArray) {
            if (!audioBusy.compareAndSet(false, true)) return
            pool.execute {
                try { send(frame) } catch (e: IOException) { removeClient(this) } finally { audioBusy.set(false) }
            }
        }

        fun pushText(s: String) {
            pool.execute { try { send(s) } catch (_: IOException) {} }
        }

        override fun onOpen() {
            if (!authed) {
                try { close(CloseCode.PolicyViolation, "bad pin", false) } catch (_: IOException) {}
                return
            }
            clients.add(this)
            onClientsChanged()
        }

        override fun onClose(code: CloseCode?, reason: String?, initiatedByRemote: Boolean) {
            removeClient(this)
        }

        override fun onMessage(message: WebSocketFrame) {
            if (!authed || message.opCode != OpCode.Text) return
            try {
                val text = message.textPayload
                val j = JSONObject(text)
                when (j.optString("t")) {
                    "ping" -> pushText(text)
                    "keyframe" -> { needKey = true; onNeedKeyframe() }
                    else -> onInput(j)
                }
            } catch (_: Exception) {}
        }

        override fun onPong(pong: WebSocketFrame?) {}

        override fun onException(exception: IOException?) {
            removeClient(this)
        }
    }
}

//package com.example.phonemirror
//
//import android.content.res.AssetManager
//import fi.iki.elonen.NanoHTTPD
//import fi.iki.elonen.NanoHTTPD.IHTTPSession
//import fi.iki.elonen.NanoHTTPD.Response
//import fi.iki.elonen.NanoHTTPD.Response.Status
//import fi.iki.elonen.NanoWSD
//import fi.iki.elonen.NanoWSD.WebSocket
//import fi.iki.elonen.NanoWSD.WebSocketFrame
//import fi.iki.elonen.NanoWSD.WebSocketFrame.CloseCode
//import fi.iki.elonen.NanoWSD.WebSocketFrame.OpCode
//import org.json.JSONObject
//import java.io.IOException
//import java.security.MessageDigest
//import java.util.concurrent.CopyOnWriteArraySet
//import java.util.concurrent.Executors
//import java.util.concurrent.atomic.AtomicBoolean
//
///**
// * Serves the browser page over HTTP and the stream/input channel over WebSocket (/ws).
// *
// * Binary frames to the browser: [1 byte type][payload]. Type 1 = JPEG.
// * Text frames from the browser: JSON input events (see InputService.handle).
// * A client must present the session PIN as ?pin=XXXXXX when opening the WebSocket.
// */
//class MirrorServer(
//    port: Int,
//    private val pin: String,
//    private val assets: AssetManager,
//    private val onInput: (JSONObject) -> Unit,
//    private val onClientConnected: () -> Unit,
//) : NanoWSD(port) {
//
//    companion object {
//        const val TYPE_JPEG = 1
//        private const val MAX_FAILURES = 5
//        private const val LOCKOUT_MS = 60_000L
//    }
//
//    private val clients = CopyOnWriteArraySet<Client>()
//    private val pool = Executors.newCachedThreadPool()
//    private var failures = 0
//    private var lockedUntil = 0L
//
//    fun hasClients() = clients.isNotEmpty()
//
//    fun broadcast(frame: ByteArray) {
//        for (c in clients) c.pushFrame(frame)
//    }
//
//    override fun serveHttp(session: IHTTPSession): Response {
//        val uri = session.uri
//        if (uri == "/" || uri == "/index.html") {
//            val r = NanoHTTPD.newChunkedResponse(Status.OK, "text/html; charset=utf-8", assets.open("index.html"))
//            r.addHeader("Cache-Control", "no-store")
//            return r
//        }
//        return NanoHTTPD.newFixedLengthResponse(Status.NOT_FOUND, "text/plain", "Not found")
//    }
//
//    override fun openWebSocket(handshake: IHTTPSession): WebSocket {
//        val given = handshake.parameters["pin"]?.firstOrNull() ?: ""
//        var ok = false
//        synchronized(this) {
//            val now = System.currentTimeMillis()
//            if (now >= lockedUntil) {
//                ok = MessageDigest.isEqual(pin.toByteArray(), given.toByteArray())
//                if (ok) {
//                    failures = 0
//                } else if (++failures >= MAX_FAILURES) {
//                    failures = 0
//                    lockedUntil = now + LOCKOUT_MS
//                }
//            }
//        }
//        return Client(handshake, ok)
//    }
//
//    override fun stop() {
//        super.stop()
//        for (c in clients) try { c.close(CloseCode.GoingAway, "", false) } catch (_: IOException) {}
//        clients.clear()
//        pool.shutdownNow()
//    }
//
//    private inner class Client(h: IHTTPSession, private val authed: Boolean) : WebSocket(h) {
//        // If a client is still sending the previous frame, skip this one (latest-frame-wins).
//        private val busy = AtomicBoolean(false)
//
//        fun pushFrame(frame: ByteArray) {
//            if (!busy.compareAndSet(false, true)) return
//            pool.execute {
//                try {
//                    send(frame)
//                } catch (e: IOException) {
//                    clients.remove(this)
//                } finally {
//                    busy.set(false)
//                }
//            }
//        }
//
//        override fun onOpen() {
//            if (!authed) {
//                try { close(CloseCode.PolicyViolation, "bad pin", false) } catch (_: IOException) {}
//                return
//            }
//            clients.add(this)
//            onClientConnected()
//        }
//
//        override fun onClose(code: CloseCode?, reason: String?, initiatedByRemote: Boolean) {
//            clients.remove(this)
//        }
//
//        override fun onMessage(message: WebSocketFrame) {
//            if (!authed || message.opCode != OpCode.Text) return
//            try { onInput(JSONObject(message.textPayload)) } catch (_: Exception) {}
//        }
//
//        override fun onPong(pong: WebSocketFrame?) {}
//
//        override fun onException(exception: IOException?) {
//            clients.remove(this)
//        }
//    }
//}
//
//
//
//
//
//
//
////package com.example.phonemirror
////
////import android.content.res.AssetManager
////import org.json.JSONObject
////import org.nanohttpd.protocols.http.IHTTPSession
////import org.nanohttpd.protocols.http.response.Response
////import org.nanohttpd.protocols.http.response.Status
////import org.nanohttpd.protocols.websockets.CloseCode
////import org.nanohttpd.protocols.websockets.NanoWSD
////import org.nanohttpd.protocols.websockets.OpCode
////import org.nanohttpd.protocols.websockets.WebSocket
////import org.nanohttpd.protocols.websockets.WebSocketFrame
////import java.io.IOException
////import java.security.MessageDigest
////import java.util.concurrent.CopyOnWriteArraySet
////import java.util.concurrent.Executors
////import java.util.concurrent.atomic.AtomicBoolean
////
/////**
//// * Serves the browser page over HTTP and the stream/input channel over WebSocket (/ws).
//// *
//// * Binary frames to the browser: [1 byte type][payload]. Type 1 = JPEG.
//// * Text frames from the browser: JSON input events (see InputService.handle).
//// * A client must present the session PIN as ?pin=XXXXXX when opening the WebSocket.
//// */
////class MirrorServer(
////    port: Int,
////    private val pin: String,
////    private val assets: AssetManager,
////    private val onInput: (JSONObject) -> Unit,
////    private val onClientConnected: () -> Unit,
////) : NanoWSD(port) {
////
////    companion object {
////        const val TYPE_JPEG = 1
////        private const val MAX_FAILURES = 5
////        private const val LOCKOUT_MS = 60_000L
////    }
////
////    private val clients = CopyOnWriteArraySet<Client>()
////    private val pool = Executors.newCachedThreadPool()
////    private var failures = 0
////    private var lockedUntil = 0L
////
////    fun hasClients() = clients.isNotEmpty()
////
////    fun broadcast(frame: ByteArray) {
////        for (c in clients) c.pushFrame(frame)
////    }
////
////    override fun serve(session: IHTTPSession): Response {
////        val uri = session.uri
////        if (uri == "/" || uri == "/index.html") {
////            val r = Response.newChunkedResponse(Status.OK, "text/html; charset=utf-8", assets.open("index.html"))
////            r.addHeader("Cache-Control", "no-store")
////            return r
////        }
////        return Response.newFixedLengthResponse(Status.NOT_FOUND, "text/plain", "Not found")
////    }
////
////    override fun openWebSocket(handshake: IHTTPSession): WebSocket {
////        val given = handshake.parameters["pin"]?.firstOrNull() ?: ""
////        var ok = false
////        synchronized(this) {
////            val now = System.currentTimeMillis()
////            if (now >= lockedUntil) {
////                ok = MessageDigest.isEqual(pin.toByteArray(), given.toByteArray())
////                if (ok) {
////                    failures = 0
////                } else if (++failures >= MAX_FAILURES) {
////                    failures = 0
////                    lockedUntil = now + LOCKOUT_MS
////                }
////            }
////        }
////        return Client(handshake, ok)
////    }
////
////    override fun stop() {
////        super.stop()
////        for (c in clients) try { c.close(CloseCode.GoingAway, "", false) } catch (_: IOException) {}
////        clients.clear()
////        pool.shutdownNow()
////    }
////
////    private inner class Client(h: IHTTPSession, private val authed: Boolean) : WebSocket(h) {
////        // If a client is still sending the previous frame, skip this one (latest-frame-wins).
////        private val busy = AtomicBoolean(false)
////
////        fun pushFrame(frame: ByteArray) {
////            if (!busy.compareAndSet(false, true)) return
////            pool.execute {
////                try {
////                    send(frame)
////                } catch (e: IOException) {
////                    clients.remove(this)
////                } finally {
////                    busy.set(false)
////                }
////            }
////        }
////
////        override fun onOpen() {
////            if (!authed) {
////                try { close(CloseCode.PolicyViolation, "bad pin", false) } catch (_: IOException) {}
////                return
////            }
////            clients.add(this)
////            onClientConnected()
////        }
////
////        override fun onClose(code: CloseCode?, reason: String?, initiatedByRemote: Boolean) {
////            clients.remove(this)
////        }
////
////        override fun onMessage(message: WebSocketFrame) {
////            if (!authed || message.opCode != OpCode.Text) return
////            try { onInput(JSONObject(message.textPayload)) } catch (_: Exception) {}
////        }
////
////        override fun onPong(pong: WebSocketFrame?) {}
////
////        override fun onException(exception: IOException?) {
////            clients.remove(this)
////        }
////    }
////}
