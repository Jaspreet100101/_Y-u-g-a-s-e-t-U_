package com.example.phonemirror

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Foreground service. MediaProjection -> VirtualDisplay, whose output surface is switched on demand:
 *   - H.264 clients present: surface = MediaCodec hardware encoder (low latency, 60 fps)
 *   - otherwise:             surface = ImageReader -> JPEG (fallback for browsers without WebCodecs)
 */
class MirrorService : Service() {

    companion object {
        const val PORT = 8080
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_PIN = "pin"

        private const val MAX_LONG_SIDE = 1600   // capture long edge in pixels
        private const val H264_FPS = 60
        private const val H264_BITRATE = 6_000_000
        private const val JPEG_FPS = 30
        private const val JPEG_QUALITY = 50
        private const val CHANNEL = "mirror"
        private const val AUDIO_RATE = 48_000
        private const val AUDIO_CHUNK = AUDIO_RATE * 4 / 50   // 20 ms of 16-bit stereo = 3840 bytes
    }

    private val thread = HandlerThread("capture")
    private lateinit var handler: Handler
    private val main = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var server: MirrorServer? = null

    private var dpi = 320
    private var capW = 0
    private var capH = 0

    // JPEG fallback state
    private var bmp: Bitmap? = null
    private var frameW = 0
    private var frameH = 0
    private var lastSent = 0L
    private val jpeg = ByteArrayOutputStream(256 * 1024)
    private val trailing = Runnable { sendCurrent() }

    // H.264 state
    @Volatile private var h264Active = false
    @Volatile private var encoder: MediaCodec? = null
    private var encSurface: Surface? = null
    private var encThread: Thread? = null
    private var lastKeyReq = 0L

    // Audio state
    @Volatile private var audioRunning = false
    private var audioThread: Thread? = null

    override fun onCreate() {
        super.onCreate()
        thread.start()
        handler = Handler(thread.looper)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { stopSelf(); return START_NOT_STICKY }
        if (projection != null) return START_NOT_STICKY

        val code = intent.getIntExtra(EXTRA_CODE, 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)
        }
        val pin = intent.getStringExtra(EXTRA_PIN) ?: ""
        if (data == null || pin.isEmpty()) { stopSelf(); return START_NOT_STICKY }

        startAsForeground()

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = mpm.getMediaProjection(code, data)
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, handler)
        projection = p

        try {
            server = MirrorServer(
                PORT, pin, assets,
                onInput = { json ->
                    main.post {
                        val svc = InputService.instance
                        val r = if (svc == null) "no_service" else svc.handle(json)
                        val t = json.optString("t")
                        // Only text/key results (and a missing service) are reported; taps stay silent.
                        if (r.isNotEmpty() && (svc == null || t == "text" || t == "key")) {
                            server?.broadcastText("{\"t\":\"kbd\",\"r\":\"$r\"}")
                        }
                    }
                },
                onClientsChanged = {
                    server?.broadcastText("{\"t\":\"audio\",\"on\":$audioRunning}")
                    handler.post {
                        applyMode()
                        if (h264Active) requestKeyframe() else sendCurrent()
                    }
                },
                onNeedKeyframe = { requestKeyframe() },
            ).also { it.start(0, false) }
        } catch (e: IOException) {
            stopSelf()
            return START_NOT_STICKY
        }

        startCapture()
        startAudio()
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Screen mirroring", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Screen mirroring is on")
            .setContentText("Your screen is shared on port $PORT")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    // ---- capture setup ----------------------------------------------------------------------

    private fun computeSize() {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
        dpi = dm.densityDpi
        val scale = minOf(1f, MAX_LONG_SIDE.toFloat() / maxOf(dm.widthPixels, dm.heightPixels))
        // Multiples of 16: some hardware encoders reject anything else.
        capW = maxOf(16, (dm.widthPixels * scale).toInt() and 15.inv())
        capH = maxOf(16, (dm.heightPixels * scale).toInt() and 15.inv())
    }

    private fun newReader(): ImageReader =
        ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2).also {
            it.setOnImageAvailableListener({ r -> onImage(r) }, handler)
        }

    private fun startCapture() {
        computeSize()
        val r = newReader()
        reader = r
        display = projection!!.createVirtualDisplay(
            "phone-mirror", capW, capH, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler,
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val d = display ?: return
        handler.post {
            val oldW = capW
            val oldH = capH
            computeSize()
            if (capW == oldW && capH == oldH) return@post
            val wasH264 = h264Active
            if (wasH264) stopEncoder()
            val old = reader
            val r = newReader()
            reader = r
            d.resize(capW, capH, dpi)
            d.surface = r.surface
            old?.close()
            bmp = null
            if (wasH264) { startEncoder(); requestKeyframe() }
        }
    }

    private fun applyMode() {
        val srv = server ?: return
        if (srv.hasH264()) startEncoder() else stopEncoder()
    }

    // ---- H.264 path -------------------------------------------------------------------------

    private fun encoderFormat(withProfile: Boolean): MediaFormat {
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, capW, capH)
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        f.setInteger(MediaFormat.KEY_BIT_RATE, H264_BITRATE)
        f.setInteger(MediaFormat.KEY_FRAME_RATE, H264_FPS)
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        f.setInteger(MediaFormat.KEY_PRIORITY, 0) // real-time
        if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LATENCY, 1)
        // Static screen: keep emitting frames so a newly connected viewer always gets a picture.
        f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        if (withProfile) {
            // Baseline = no B-frames = lowest latency.
            f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
        }
        return f
    }

    private fun startEncoder() {
        if (h264Active) return
        val d = display ?: return
        var codec: MediaCodec? = null
        try {
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                codec.configure(encoderFormat(true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e: Exception) {
                codec.reset()
                codec.configure(encoderFormat(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            val surface = codec.createInputSurface()
            codec.start()
            encoder = codec
            encSurface = surface
            d.surface = surface
            h264Active = true
            val c = codec
            encThread = Thread { drain(c) }.also { it.start() }
        } catch (e: Exception) {
            try { codec?.release() } catch (_: Exception) {}
            encoder = null
            encSurface = null
            server?.broadcastText("{\"t\":\"nocodec\"}") // browser falls back to JPEG
        }
    }

    private fun stopEncoder() {
        if (!h264Active) return
        h264Active = false
        reader?.let { display?.surface = it.surface }
        encThread?.interrupt()
        try { encThread?.join(500) } catch (_: InterruptedException) {}
        encThread = null
        try { encoder?.stop() } catch (_: Exception) {}
        try { encoder?.release() } catch (_: Exception) {}
        try { encSurface?.release() } catch (_: Exception) {}
        encoder = null
        encSurface = null
    }

    private fun requestKeyframe() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastKeyReq < 250) return
        lastKeyReq = now
        try {
            encoder?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (_: Exception) {}
    }

    /** Pulls encoded frames and forwards them. Keyframes get SPS/PPS prepended so a viewer can start on any of them. */
    private fun drain(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var config: ByteArray? = null
        try {
            while (!Thread.currentThread().isInterrupted) {
                val i = codec.dequeueOutputBuffer(info, 10_000)
                if (i < 0) continue
                val buf = codec.getOutputBuffer(i)
                if (buf != null && info.size > 0) {
                    val bytes = ByteArray(info.size)
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    buf.get(bytes)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        config = bytes
                    } else {
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        val cfg = if (key) config else null
                        val cfgLen = cfg?.size ?: 0
                        val out = ByteArray(1 + cfgLen + bytes.size)
                        out[0] = (if (key) MirrorServer.TYPE_KEY else MirrorServer.TYPE_DELTA).toByte()
                        cfg?.copyInto(out, 1)
                        bytes.copyInto(out, 1 + cfgLen)
                        server?.broadcastVideo(out, key)
                    }
                }
                codec.releaseOutputBuffer(i, false)
            }
        } catch (_: Exception) {
            // codec stopped underneath us
        }
    }

    // ---- audio (phone's internal sound, Android 10+) ------------------------------------------

    /** Captures what apps are playing (media, games) via MediaProjection and streams it as raw PCM. */
    private fun startAudio() {
        if (Build.VERSION.SDK_INT < 29) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        val p = projection ?: return
        try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(p)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(AUDIO_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(AUDIO_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(cfg)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(maxOf(minBuf, AUDIO_CHUNK * 4))
                .build()
            rec.startRecording()
            audioRunning = true
            audioThread = Thread {
                val buf = ByteArray(1 + AUDIO_CHUNK)
                buf[0] = MirrorServer.TYPE_AUDIO.toByte()
                while (audioRunning) {
                    val n = rec.read(buf, 1, AUDIO_CHUNK)
                    if (n < 0) break
                    if (n == 0) continue
                    val srv = server
                    if (srv != null && srv.hasClients()) srv.broadcastAudio(buf.copyOf(1 + n))
                }
                try { rec.stop() } catch (_: Exception) {}
                rec.release()
            }.also { it.start() }
        } catch (e: Exception) {
            audioRunning = false
        }
    }

    private fun stopAudio() {
        audioRunning = false
        try { audioThread?.join(500) } catch (_: InterruptedException) {}
        audioThread = null
    }

    // ---- JPEG fallback path -----------------------------------------------------------------

    private fun onImage(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (e: Exception) { null } ?: return
        try {
            val plane = img.planes[0]
            val fullW = plane.rowStride / plane.pixelStride
            var b = bmp
            if (b == null || b.width != fullW || b.height != img.height) {
                b = Bitmap.createBitmap(fullW, img.height, Bitmap.Config.ARGB_8888)
                bmp = b
            }
            b.copyPixelsFromBuffer(plane.buffer)
            frameW = img.width
            frameH = img.height
        } finally {
            img.close()
        }
        val wait = lastSent + 1000L / JPEG_FPS - SystemClock.elapsedRealtime()
        handler.removeCallbacks(trailing)
        if (wait <= 0) sendCurrent() else handler.postDelayed(trailing, wait)
    }

    private fun sendCurrent() {
        val srv = server ?: return
        val b = bmp ?: return
        if (h264Active || !srv.hasJpeg()) return
        lastSent = SystemClock.elapsedRealtime()
        val out = if (b.width != frameW) Bitmap.createBitmap(b, 0, 0, frameW, frameH) else b
        jpeg.reset()
        jpeg.write(MirrorServer.TYPE_JPEG)
        out.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, jpeg)
        if (out !== b) out.recycle()
        srv.broadcastJpeg(jpeg.toByteArray())
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        stopAudio()
        stopEncoder()
        display?.release()
        reader?.close()
        server?.stop()
        projection?.stop()
        thread.quitSafely()
        super.onDestroy()
    }
}









//package com.example.phonemirror
//
//import android.Manifest
//import android.app.Notification
//import android.app.NotificationChannel
//import android.app.NotificationManager
//import android.app.PendingIntent
//import android.app.Service
//import android.content.Intent
//import android.content.pm.PackageManager
//import android.content.pm.ServiceInfo
//import android.content.res.Configuration
//import android.graphics.Bitmap
//import android.graphics.PixelFormat
//import android.hardware.display.DisplayManager
//import android.hardware.display.VirtualDisplay
//import android.media.AudioAttributes
//import android.media.AudioFormat
//import android.media.AudioPlaybackCaptureConfiguration
//import android.media.AudioRecord
//import android.media.ImageReader
//import android.media.MediaCodec
//import android.media.MediaCodecInfo
//import android.media.MediaFormat
//import android.media.projection.MediaProjection
//import android.media.projection.MediaProjectionManager
//import android.os.Build
//import android.os.Bundle
//import android.os.Handler
//import android.os.HandlerThread
//import android.os.IBinder
//import android.os.Looper
//import android.os.SystemClock
//import android.util.DisplayMetrics
//import android.view.Display
//import android.view.Surface
//import java.io.ByteArrayOutputStream
//import java.io.IOException
//
///**
// * Foreground service. MediaProjection -> VirtualDisplay, whose output surface is switched on demand:
// *   - H.264 clients present: surface = MediaCodec hardware encoder (low latency, 60 fps)
// *   - otherwise:             surface = ImageReader -> JPEG (fallback for browsers without WebCodecs)
// */
//class MirrorService : Service() {
//
//    companion object {
//        const val PORT = 8080
//        const val EXTRA_CODE = "code"
//        const val EXTRA_DATA = "data"
//        const val EXTRA_PIN = "pin"
//
//        private const val MAX_LONG_SIDE = 1600   // capture long edge in pixels
//        private const val H264_FPS = 60
//        private const val H264_BITRATE = 6_000_000
//        private const val JPEG_FPS = 30
//        private const val JPEG_QUALITY = 50
//        private const val CHANNEL = "mirror"
//        private const val AUDIO_RATE = 48_000
//        private const val AUDIO_CHUNK = AUDIO_RATE * 4 / 50   // 20 ms of 16-bit stereo = 3840 bytes
//    }
//
//    private val thread = HandlerThread("capture")
//    private lateinit var handler: Handler
//    private val main = Handler(Looper.getMainLooper())
//
//    private var projection: MediaProjection? = null
//    private var display: VirtualDisplay? = null
//    private var reader: ImageReader? = null
//    private var server: MirrorServer? = null
//
//    private var dpi = 320
//    private var capW = 0
//    private var capH = 0
//
//    // JPEG fallback state
//    private var bmp: Bitmap? = null
//    private var frameW = 0
//    private var frameH = 0
//    private var lastSent = 0L
//    private val jpeg = ByteArrayOutputStream(256 * 1024)
//    private val trailing = Runnable { sendCurrent() }
//
//    // H.264 state
//    @Volatile private var h264Active = false
//    @Volatile private var encoder: MediaCodec? = null
//    private var encSurface: Surface? = null
//    private var encThread: Thread? = null
//    private var lastKeyReq = 0L
//
//    // Audio state
//    @Volatile private var audioRunning = false
//    private var audioThread: Thread? = null
//
//    override fun onCreate() {
//        super.onCreate()
//        thread.start()
//        handler = Handler(thread.looper)
//    }
//
//    override fun onBind(intent: Intent?): IBinder? = null
//
//    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
//        if (intent == null) { stopSelf(); return START_NOT_STICKY }
//        if (projection != null) return START_NOT_STICKY
//
//        val code = intent.getIntExtra(EXTRA_CODE, 0)
//        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
//            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
//        } else {
//            @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)
//        }
//        val pin = intent.getStringExtra(EXTRA_PIN) ?: ""
//        if (data == null || pin.isEmpty()) { stopSelf(); return START_NOT_STICKY }
//
//        startAsForeground()
//
//        val mpm = getSystemService(MediaProjectionManager::class.java)
//        val p = mpm.getMediaProjection(code, data)
//        p.registerCallback(object : MediaProjection.Callback() {
//            override fun onStop() { stopSelf() }
//        }, handler)
//        projection = p
//
//        try {
//            server = MirrorServer(
//                PORT, pin, assets,
//                onInput = { json -> main.post { InputService.instance?.handle(json) } },
//                onClientsChanged = {
//                    server?.broadcastText("{\"t\":\"audio\",\"on\":$audioRunning}")
//                    handler.post {
//                        applyMode()
//                        if (h264Active) requestKeyframe() else sendCurrent()
//                    }
//                },
//                onNeedKeyframe = { requestKeyframe() },
//            ).also { it.start(0, false) }
//        } catch (e: IOException) {
//            stopSelf()
//            return START_NOT_STICKY
//        }
//
//        startCapture()
//        startAudio()
//        return START_NOT_STICKY
//    }
//
//    private fun startAsForeground() {
//        val nm = getSystemService(NotificationManager::class.java)
//        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Screen mirroring", NotificationManager.IMPORTANCE_LOW))
//        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
//        val n = Notification.Builder(this, CHANNEL)
//            .setContentTitle("Screen mirroring is on")
//            .setContentText("Your screen is shared on port $PORT")
//            .setSmallIcon(android.R.drawable.ic_menu_view)
//            .setContentIntent(open)
//            .setOngoing(true)
//            .build()
//        if (Build.VERSION.SDK_INT >= 29) {
//            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
//        } else {
//            startForeground(1, n)
//        }
//    }
//
//    // ---- capture setup ----------------------------------------------------------------------
//
//    private fun computeSize() {
//        val dm = DisplayMetrics()
//        @Suppress("DEPRECATION")
//        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
//        dpi = dm.densityDpi
//        val scale = minOf(1f, MAX_LONG_SIDE.toFloat() / maxOf(dm.widthPixels, dm.heightPixels))
//        // Multiples of 16: some hardware encoders reject anything else.
//        capW = maxOf(16, (dm.widthPixels * scale).toInt() and 15.inv())
//        capH = maxOf(16, (dm.heightPixels * scale).toInt() and 15.inv())
//    }
//
//    private fun newReader(): ImageReader =
//        ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2).also {
//            it.setOnImageAvailableListener({ r -> onImage(r) }, handler)
//        }
//
//    private fun startCapture() {
//        computeSize()
//        val r = newReader()
//        reader = r
//        display = projection!!.createVirtualDisplay(
//            "phone-mirror", capW, capH, dpi,
//            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler,
//        )
//    }
//
//    override fun onConfigurationChanged(newConfig: Configuration) {
//        super.onConfigurationChanged(newConfig)
//        val d = display ?: return
//        handler.post {
//            val oldW = capW
//            val oldH = capH
//            computeSize()
//            if (capW == oldW && capH == oldH) return@post
//            val wasH264 = h264Active
//            if (wasH264) stopEncoder()
//            val old = reader
//            val r = newReader()
//            reader = r
//            d.resize(capW, capH, dpi)
//            d.surface = r.surface
//            old?.close()
//            bmp = null
//            if (wasH264) { startEncoder(); requestKeyframe() }
//        }
//    }
//
//    private fun applyMode() {
//        val srv = server ?: return
//        if (srv.hasH264()) startEncoder() else stopEncoder()
//    }
//
//    // ---- H.264 path -------------------------------------------------------------------------
//
//    private fun encoderFormat(withProfile: Boolean): MediaFormat {
//        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, capW, capH)
//        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
//        f.setInteger(MediaFormat.KEY_BIT_RATE, H264_BITRATE)
//        f.setInteger(MediaFormat.KEY_FRAME_RATE, H264_FPS)
//        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
//        f.setInteger(MediaFormat.KEY_PRIORITY, 0) // real-time
//        if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LATENCY, 1)
//        // Static screen: keep emitting frames so a newly connected viewer always gets a picture.
//        f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
//        if (withProfile) {
//            // Baseline = no B-frames = lowest latency.
//            f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
//        }
//        return f
//    }
//
//    private fun startEncoder() {
//        if (h264Active) return
//        val d = display ?: return
//        var codec: MediaCodec? = null
//        try {
//            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
//            try {
//                codec.configure(encoderFormat(true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
//            } catch (e: Exception) {
//                codec.reset()
//                codec.configure(encoderFormat(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
//            }
//            val surface = codec.createInputSurface()
//            codec.start()
//            encoder = codec
//            encSurface = surface
//            d.surface = surface
//            h264Active = true
//            val c = codec
//            encThread = Thread { drain(c) }.also { it.start() }
//        } catch (e: Exception) {
//            try { codec?.release() } catch (_: Exception) {}
//            encoder = null
//            encSurface = null
//            server?.broadcastText("{\"t\":\"nocodec\"}") // browser falls back to JPEG
//        }
//    }
//
//    private fun stopEncoder() {
//        if (!h264Active) return
//        h264Active = false
//        reader?.let { display?.surface = it.surface }
//        encThread?.interrupt()
//        try { encThread?.join(500) } catch (_: InterruptedException) {}
//        encThread = null
//        try { encoder?.stop() } catch (_: Exception) {}
//        try { encoder?.release() } catch (_: Exception) {}
//        try { encSurface?.release() } catch (_: Exception) {}
//        encoder = null
//        encSurface = null
//    }
//
//    private fun requestKeyframe() {
//        val now = SystemClock.elapsedRealtime()
//        if (now - lastKeyReq < 250) return
//        lastKeyReq = now
//        try {
//            encoder?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
//        } catch (_: Exception) {}
//    }
//
//    /** Pulls encoded frames and forwards them. Keyframes get SPS/PPS prepended so a viewer can start on any of them. */
//    private fun drain(codec: MediaCodec) {
//        val info = MediaCodec.BufferInfo()
//        var config: ByteArray? = null
//        try {
//            while (!Thread.currentThread().isInterrupted) {
//                val i = codec.dequeueOutputBuffer(info, 10_000)
//                if (i < 0) continue
//                val buf = codec.getOutputBuffer(i)
//                if (buf != null && info.size > 0) {
//                    val bytes = ByteArray(info.size)
//                    buf.position(info.offset)
//                    buf.limit(info.offset + info.size)
//                    buf.get(bytes)
//                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
//                        config = bytes
//                    } else {
//                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
//                        val cfg = if (key) config else null
//                        val cfgLen = cfg?.size ?: 0
//                        val out = ByteArray(1 + cfgLen + bytes.size)
//                        out[0] = (if (key) MirrorServer.TYPE_KEY else MirrorServer.TYPE_DELTA).toByte()
//                        cfg?.copyInto(out, 1)
//                        bytes.copyInto(out, 1 + cfgLen)
//                        server?.broadcastVideo(out, key)
//                    }
//                }
//                codec.releaseOutputBuffer(i, false)
//            }
//        } catch (_: Exception) {
//            // codec stopped underneath us
//        }
//    }
//
//    // ---- audio (phone's internal sound, Android 10+) ------------------------------------------
//
//    /** Captures what apps are playing (media, games) via MediaProjection and streams it as raw PCM. */
//    private fun startAudio() {
//        if (Build.VERSION.SDK_INT < 29) return
//        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
//        val p = projection ?: return
//        try {
//            val cfg = AudioPlaybackCaptureConfiguration.Builder(p)
//                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
//                .addMatchingUsage(AudioAttributes.USAGE_GAME)
//                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
//                .build()
//            val fmt = AudioFormat.Builder()
//                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
//                .setSampleRate(AUDIO_RATE)
//                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
//                .build()
//            val minBuf = AudioRecord.getMinBufferSize(AUDIO_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
//            val rec = AudioRecord.Builder()
//                .setAudioPlaybackCaptureConfig(cfg)
//                .setAudioFormat(fmt)
//                .setBufferSizeInBytes(maxOf(minBuf, AUDIO_CHUNK * 4))
//                .build()
//            rec.startRecording()
//            audioRunning = true
//            audioThread = Thread {
//                val buf = ByteArray(1 + AUDIO_CHUNK)
//                buf[0] = MirrorServer.TYPE_AUDIO.toByte()
//                while (audioRunning) {
//                    val n = rec.read(buf, 1, AUDIO_CHUNK)
//                    if (n < 0) break
//                    if (n == 0) continue
//                    val srv = server
//                    if (srv != null && srv.hasClients()) srv.broadcastAudio(buf.copyOf(1 + n))
//                }
//                try { rec.stop() } catch (_: Exception) {}
//                rec.release()
//            }.also { it.start() }
//        } catch (e: Exception) {
//            audioRunning = false
//        }
//    }
//
//    private fun stopAudio() {
//        audioRunning = false
//        try { audioThread?.join(500) } catch (_: InterruptedException) {}
//        audioThread = null
//    }
//
//    // ---- JPEG fallback path -----------------------------------------------------------------
//
//    private fun onImage(r: ImageReader) {
//        val img = try { r.acquireLatestImage() } catch (e: Exception) { null } ?: return
//        try {
//            val plane = img.planes[0]
//            val fullW = plane.rowStride / plane.pixelStride
//            var b = bmp
//            if (b == null || b.width != fullW || b.height != img.height) {
//                b = Bitmap.createBitmap(fullW, img.height, Bitmap.Config.ARGB_8888)
//                bmp = b
//            }
//            b.copyPixelsFromBuffer(plane.buffer)
//            frameW = img.width
//            frameH = img.height
//        } finally {
//            img.close()
//        }
//        val wait = lastSent + 1000L / JPEG_FPS - SystemClock.elapsedRealtime()
//        handler.removeCallbacks(trailing)
//        if (wait <= 0) sendCurrent() else handler.postDelayed(trailing, wait)
//    }
//
//    private fun sendCurrent() {
//        val srv = server ?: return
//        val b = bmp ?: return
//        if (h264Active || !srv.hasJpeg()) return
//        lastSent = SystemClock.elapsedRealtime()
//        val out = if (b.width != frameW) Bitmap.createBitmap(b, 0, 0, frameW, frameH) else b
//        jpeg.reset()
//        jpeg.write(MirrorServer.TYPE_JPEG)
//        out.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, jpeg)
//        if (out !== b) out.recycle()
//        srv.broadcastJpeg(jpeg.toByteArray())
//    }
//
//    override fun onDestroy() {
//        handler.removeCallbacksAndMessages(null)
//        stopAudio()
//        stopEncoder()
//        display?.release()
//        reader?.close()
//        server?.stop()
//        projection?.stop()
//        thread.quitSafely()
//        super.onDestroy()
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
////import android.app.Notification
////import android.app.NotificationChannel
////import android.app.NotificationManager
////import android.app.PendingIntent
////import android.app.Service
////import android.content.Intent
////import android.content.pm.ServiceInfo
////import android.content.res.Configuration
////import android.graphics.Bitmap
////import android.graphics.PixelFormat
////import android.hardware.display.DisplayManager
////import android.hardware.display.VirtualDisplay
////import android.media.ImageReader
////import android.media.projection.MediaProjection
////import android.media.projection.MediaProjectionManager
////import android.os.Build
////import android.os.Handler
////import android.os.HandlerThread
////import android.os.IBinder
////import android.os.Looper
////import android.os.SystemClock
////import android.util.DisplayMetrics
////import android.view.Display
////import java.io.ByteArrayOutputStream
////import java.io.IOException
////
/////** Foreground service: MediaProjection -> VirtualDisplay -> ImageReader -> JPEG -> WebSocket. */
////class MirrorService : Service() {
////
////    companion object {
////        const val PORT = 8080
////        const val EXTRA_CODE = "code"
////        const val EXTRA_DATA = "data"
////        const val EXTRA_PIN = "pin"
////
////        private const val MAX_LONG_SIDE = 1280
////        private const val FPS = 60
////        private const val JPEG_QUALITY = 50
////        private const val CHANNEL = "mirror"
////    }
////
////    private val thread = HandlerThread("capture")
////    private lateinit var handler: Handler
////    private val main = Handler(Looper.getMainLooper())
////
////    private var projection: MediaProjection? = null
////    private var display: VirtualDisplay? = null
////    private var reader: ImageReader? = null
////    private var server: MirrorServer? = null
////
////    private var dpi = 320
////    private var capW = 0
////    private var capH = 0
////    private var bmp: Bitmap? = null
////    private var frameW = 0
////    private var frameH = 0
////    private var lastSent = 0L
////    private val jpeg = ByteArrayOutputStream(256 * 1024)
////    private val trailing = Runnable { sendCurrent() }
////
////    override fun onCreate() {
////        super.onCreate()
////        thread.start()
////        handler = Handler(thread.looper)
////    }
////
////    override fun onBind(intent: Intent?): IBinder? = null
////
////    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
////        if (intent == null) { stopSelf(); return START_NOT_STICKY }
////        if (projection != null) return START_NOT_STICKY // already running
////
////        val code = intent.getIntExtra(EXTRA_CODE, 0)
////        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
////            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
////        } else {
////            @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)
////        }
////        val pin = intent.getStringExtra(EXTRA_PIN) ?: ""
////        if (data == null || pin.isEmpty()) { stopSelf(); return START_NOT_STICKY }
////
////        // Android 14+: the mediaProjection foreground service must be running BEFORE getMediaProjection().
////        startAsForeground()
////
////        val mpm = getSystemService(MediaProjectionManager::class.java)
////        val p = mpm.getMediaProjection(code, data)
////        // Android 14+: a callback must be registered before createVirtualDisplay().
////        p.registerCallback(object : MediaProjection.Callback() {
////            override fun onStop() { stopSelf() }
////        }, handler)
////        projection = p
////
////        try {
////            server = MirrorServer(
////                PORT, pin, assets,
////                onInput = { json -> main.post { InputService.instance?.handle(json) } },
////                onClientConnected = { handler.post { sendCurrent() } },
////            ).also { it.start(0, false) } // 0 = no socket read timeout (WebSockets sit idle while the screen is static)
////        } catch (e: IOException) {
////            stopSelf()
////            return START_NOT_STICKY
////        }
////
////        startCapture()
////        return START_NOT_STICKY
////    }
////
////    private fun startAsForeground() {
////        val nm = getSystemService(NotificationManager::class.java)
////        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Screen mirroring", NotificationManager.IMPORTANCE_LOW))
////        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
////        val n = Notification.Builder(this, CHANNEL)
////            .setContentTitle("Screen mirroring is on")
////            .setContentText("Your screen is shared on port $PORT")
////            .setSmallIcon(android.R.drawable.ic_menu_view)
////            .setContentIntent(open)
////            .setOngoing(true)
////            .build()
////        if (Build.VERSION.SDK_INT >= 29) {
////            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
////        } else {
////            startForeground(1, n)
////        }
////    }
////
////    private fun computeSize() {
////        val dm = DisplayMetrics()
////        @Suppress("DEPRECATION")
////        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
////        dpi = dm.densityDpi
////        val scale = minOf(1f, MAX_LONG_SIDE.toFloat() / maxOf(dm.widthPixels, dm.heightPixels))
////        capW = (dm.widthPixels * scale).toInt() and 1.inv()
////        capH = (dm.heightPixels * scale).toInt() and 1.inv()
////    }
////
////    private fun newReader(): ImageReader =
////        ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2).also {
////            it.setOnImageAvailableListener({ r -> onImage(r) }, handler)
////        }
////
////    private fun startCapture() {
////        computeSize()
////        val r = newReader()
////        reader = r
////        display = projection!!.createVirtualDisplay(
////            "phone-mirror", capW, capH, dpi,
////            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler,
////        )
////    }
////
////    override fun onConfigurationChanged(newConfig: Configuration) {
////        super.onConfigurationChanged(newConfig)
////        val d = display ?: return
////        handler.post {
////            val oldW = capW
////            val oldH = capH
////            computeSize()
////            if (capW == oldW && capH == oldH) return@post
////            val old = reader
////            val r = newReader()
////            reader = r
////            d.resize(capW, capH, dpi)
////            d.surface = r.surface
////            old?.close()
////            bmp = null
////        }
////    }
////
////    /** Runs on the capture thread. Copies the latest pixels, then encodes at most FPS times per second. */
////    private fun onImage(r: ImageReader) {
////        val img = try { r.acquireLatestImage() } catch (e: Exception) { null } ?: return
////        try {
////            val plane = img.planes[0]
////            val fullW = plane.rowStride / plane.pixelStride // includes row padding
////            var b = bmp
////            if (b == null || b.width != fullW || b.height != img.height) {
////                b = Bitmap.createBitmap(fullW, img.height, Bitmap.Config.ARGB_8888)
////                bmp = b
////            }
////            b.copyPixelsFromBuffer(plane.buffer)
////            frameW = img.width
////            frameH = img.height
////        } finally {
////            img.close()
////        }
////        val wait = lastSent + 1000L / FPS - SystemClock.elapsedRealtime()
////        handler.removeCallbacks(trailing)
////        // Trailing send guarantees the final frame of an animation is delivered even when throttled.
////        if (wait <= 0) sendCurrent() else handler.postDelayed(trailing, wait)
////    }
////
////    private fun sendCurrent() {
////        val srv = server ?: return
////        val b = bmp ?: return
////        if (!srv.hasClients()) return
////        lastSent = SystemClock.elapsedRealtime()
////        val out = if (b.width != frameW) Bitmap.createBitmap(b, 0, 0, frameW, frameH) else b
////        jpeg.reset()
////        jpeg.write(MirrorServer.TYPE_JPEG)
////        out.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, jpeg)
////        if (out !== b) out.recycle()
////        srv.broadcast(jpeg.toByteArray())
////    }
////
////    override fun onDestroy() {
////        handler.removeCallbacksAndMessages(null)
////        display?.release()
////        reader?.close()
////        server?.stop()
////        projection?.stop()
////        thread.quitSafely()
////        super.onDestroy()
////    }
////}
