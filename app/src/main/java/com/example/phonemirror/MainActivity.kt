package com.example.phonemirror

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

class MainActivity : Activity() {

    private val reqCapture = 1
    private lateinit var info: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()

        info = TextView(this).apply {
            textSize = 18f
            text = "Not running.\n\nOne-time setup:\n1) Enable remote control (Accessibility)\n2) Enable the Phone Mirror keyboard\n\nThen: 3) Start mirroring"
            setPadding(0, 0, 0, pad)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { onClick() }
        }
        root.addView(info)
        root.addView(button("1. Enable remote control (Accessibility)") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        root.addView(button("2. Enable 'Phone Mirror keyboard'") {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        })
        root.addView(button("3. Start mirroring") {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), reqCapture)
        })
        root.addView(button("Choose keyboard now") {
            getSystemService(InputMethodManager::class.java).showInputMethodPicker()
        })
        root.addView(button("Stop") {
            stopService(Intent(this, MirrorService::class.java))
            info.text = "Stopped."
        })
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(root)
        })

        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            perms += Manifest.permission.POST_NOTIFICATIONS
        }
        if (Build.VERSION.SDK_INT >= 29 && !granted(Manifest.permission.RECORD_AUDIO)) {
            perms += Manifest.permission.RECORD_AUDIO
        }
        if (perms.isNotEmpty()) requestPermissions(perms.toTypedArray(), 2)
    }

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != reqCapture) return
        if (resultCode != RESULT_OK || data == null) {
            info.text = "Screen capture permission was denied."
            return
        }
        val pin = "%06d".format(SecureRandom().nextInt(1_000_000))
        startForegroundService(
            Intent(this, MirrorService::class.java)
                .putExtra(MirrorService.EXTRA_CODE, resultCode)
                .putExtra(MirrorService.EXTRA_DATA, data)
                .putExtra(MirrorService.EXTRA_PIN, pin)
        )
        val control = if (InputService.instance != null) "enabled" else "NOT enabled (step 1)"
        val audio = when {
            Build.VERSION.SDK_INT < 29 -> "not supported (needs Android 10+)"
            granted(Manifest.permission.RECORD_AUDIO) -> "on"
            else -> "OFF - allow the Microphone permission in App info, then Stop and Start again"
        }
        val kb = if (isMirrorKeyboardDefault()) "active" else "not selected yet (tap a text box on the phone, then pick 'Phone Mirror keyboard')"
        info.text = "Open this on your computer (same Wi-Fi):\n\nhttp://${localIp()}:${MirrorService.PORT}\n\n" +
                "PIN: $pin\n\nRemote control: $control\nSound: $audio\nKeyboard: $kb"
    }

    private fun isMirrorKeyboardDefault(): Boolean =
        Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.startsWith(packageName) == true

    private fun localIp(): String = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && it.isSiteLocalAddress }
            ?.hostAddress ?: "PHONE_IP"
    } catch (e: Exception) {
        "PHONE_IP"
    }
}






//package com.example.phonemirror
//
//import android.Manifest
//import android.app.Activity
//import android.content.Intent
//import android.content.pm.PackageManager
//import android.media.projection.MediaProjectionManager
//import android.os.Build
//import android.os.Bundle
//import android.provider.Settings
//import android.widget.Button
//import android.widget.LinearLayout
//import android.widget.ScrollView
//import android.widget.TextView
//import java.net.Inet4Address
//import java.net.NetworkInterface
//import java.security.SecureRandom
//
//class MainActivity : Activity() {
//
//    private val reqCapture = 1
//    private lateinit var info: TextView
//
//    override fun onCreate(savedInstanceState: Bundle?) {
//        super.onCreate(savedInstanceState)
//        val pad = (16 * resources.displayMetrics.density).toInt()
//
//        info = TextView(this).apply {
//            textSize = 18f
//            text = "Not running.\n\n1) Enable remote control once (Accessibility).\n2) Start mirroring."
//            setPadding(0, 0, 0, pad)
//        }
//        val root = LinearLayout(this).apply {
//            orientation = LinearLayout.VERTICAL
//            setPadding(pad, pad, pad, pad)
//        }
//        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
//            text = label
//            isAllCaps = false
//            setOnClickListener { onClick() }
//        }
//        root.addView(info)
//        root.addView(button("1. Enable remote control (Accessibility)") {
//            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
//        })
//        root.addView(button("2. Start mirroring") {
//            val mpm = getSystemService(MediaProjectionManager::class.java)
//            @Suppress("DEPRECATION")
//            startActivityForResult(mpm.createScreenCaptureIntent(), reqCapture)
//        })
//        root.addView(button("Stop") {
//            stopService(Intent(this, MirrorService::class.java))
//            info.text = "Stopped."
//        })
//        setContentView(ScrollView(this).apply {
//            fitsSystemWindows = true
//            addView(root)
//        })
//
//        val perms = mutableListOf<String>()
//        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
//            perms += Manifest.permission.POST_NOTIFICATIONS
//        }
//        // "Record audio" is what Android requires to capture the phone's internal sound for the browser.
//        if (Build.VERSION.SDK_INT >= 29 && !granted(Manifest.permission.RECORD_AUDIO)) {
//            perms += Manifest.permission.RECORD_AUDIO
//        }
//        if (perms.isNotEmpty()) requestPermissions(perms.toTypedArray(), 2)
//    }
//
//    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
//
//    @Suppress("DEPRECATION")
//    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
//        super.onActivityResult(requestCode, resultCode, data)
//        if (requestCode != reqCapture) return
//        if (resultCode != RESULT_OK || data == null) {
//            info.text = "Screen capture permission was denied."
//            return
//        }
//        val pin = "%06d".format(SecureRandom().nextInt(1_000_000))
//        startForegroundService(
//            Intent(this, MirrorService::class.java)
//                .putExtra(MirrorService.EXTRA_CODE, resultCode)
//                .putExtra(MirrorService.EXTRA_DATA, data)
//                .putExtra(MirrorService.EXTRA_PIN, pin)
//        )
//        val control = if (InputService.instance != null) "enabled" else "NOT enabled (step 1)"
//        val audio = when {
//            Build.VERSION.SDK_INT < 29 -> "not supported (needs Android 10+)"
//            granted(Manifest.permission.RECORD_AUDIO) -> "on"
//            else -> "OFF - allow the Microphone permission in App info, then Stop and Start again"
//        }
//        info.text = "Open this on your computer (same Wi-Fi):\n\nhttp://${localIp()}:${MirrorService.PORT}\n\n" +
//                "PIN: $pin\n\nRemote control: $control\nSound: $audio"
//    }
//
//    private fun localIp(): String = try {
//        NetworkInterface.getNetworkInterfaces().toList()
//            .flatMap { it.inetAddresses.toList() }
//            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && it.isSiteLocalAddress }
//            ?.hostAddress ?: "PHONE_IP"
//    } catch (e: Exception) {
//        "PHONE_IP"
//    }
//}
//
//
//
//
//
//
//
//
////package com.example.phonemirror
////
////import android.Manifest
////import android.app.Activity
////import android.content.Intent
////import android.content.pm.PackageManager
////import android.media.projection.MediaProjectionManager
////import android.os.Build
////import android.os.Bundle
////import android.provider.Settings
////import android.widget.Button
////import android.widget.LinearLayout
////import android.widget.ScrollView
////import android.widget.TextView
////import java.net.Inet4Address
////import java.net.NetworkInterface
////import java.security.SecureRandom
////
////class MainActivity : Activity() {
////
////    private val reqCapture = 1
////    private lateinit var info: TextView
////
////    override fun onCreate(savedInstanceState: Bundle?) {
////        super.onCreate(savedInstanceState)
////        val pad = (16 * resources.displayMetrics.density).toInt()
////
////        info = TextView(this).apply {
////            textSize = 18f
////            text = "Not running.\n\n1) Enable remote control once (Accessibility).\n2) Start mirroring."
////            setPadding(0, 0, 0, pad)
////        }
////        val root = LinearLayout(this).apply {
////            orientation = LinearLayout.VERTICAL
////            setPadding(pad, pad, pad, pad)
////        }
////        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
////            text = label
////            isAllCaps = false
////            setOnClickListener { onClick() }
////        }
////        root.addView(info)
////        root.addView(button("1. Enable remote control (Accessibility)") {
////            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
////        })
////        root.addView(button("2. Start mirroring") {
////            val mpm = getSystemService(MediaProjectionManager::class.java)
////            @Suppress("DEPRECATION")
////            startActivityForResult(mpm.createScreenCaptureIntent(), reqCapture)
////        })
////        root.addView(button("Stop") {
////            stopService(Intent(this, MirrorService::class.java))
////            info.text = "Stopped."
////        })
////        setContentView(ScrollView(this).apply {
////            fitsSystemWindows = true
////            addView(root)
////        })
////
////        if (Build.VERSION.SDK_INT >= 33 &&
////            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
////        ) {
////            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
////        }
////    }
////
////    @Suppress("DEPRECATION")
////    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
////        super.onActivityResult(requestCode, resultCode, data)
////        if (requestCode != reqCapture) return
////        if (resultCode != RESULT_OK || data == null) {
////            info.text = "Screen capture permission was denied."
////            return
////        }
////        val pin = "%06d".format(SecureRandom().nextInt(1_000_000))
////        startForegroundService(
////            Intent(this, MirrorService::class.java)
////                .putExtra(MirrorService.EXTRA_CODE, resultCode)
////                .putExtra(MirrorService.EXTRA_DATA, data)
////                .putExtra(MirrorService.EXTRA_PIN, pin)
////        )
////        val control = if (InputService.instance != null) "enabled" else "NOT enabled (step 1)"
////        info.text = "Open this on your computer (same Wi-Fi):\n\nhttp://${localIp()}:${MirrorService.PORT}\n\n" +
////            "PIN: $pin\n\nRemote control: $control"
////    }
////
////    private fun localIp(): String = try {
////        NetworkInterface.getNetworkInterfaces().toList()
////            .flatMap { it.inetAddresses.toList() }
////            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && it.isSiteLocalAddress }
////            ?.hostAddress ?: "PHONE_IP"
////    } catch (e: Exception) {
////        "PHONE_IP"
////    }
////}
