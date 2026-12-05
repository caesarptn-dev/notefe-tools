package dev.notefe.flash

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val permAction = "dev.notefe.flash.USB_PERMISSION"
    private lateinit var log: TextView
    private lateinit var scroll: ScrollView
    private lateinit var part: EditText
    private lateinit var usb: UsbManager
    private var adb: AdbUsb? = null
    private var pendingUri: Uri? = null
    private var pendingSize = 0L

    private val reqFlash = 1
    private val reqBackup = 2

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val d: UsbDevice? = i.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && d != null) open(d)
            else say("USB permission denied")
        }
    }

    private fun say(t: String) = runOnUiThread { log.append(t + "\n"); scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) } }

    private fun btn(l: LinearLayout, text: String, f: () -> Unit) {
        val b = Button(this); b.text = text; b.setOnClickListener { f() }
        l.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        usb = getSystemService(Context.USB_SERVICE) as UsbManager
        ContextCompat.registerReceiver(this, receiver, IntentFilter(permAction), ContextCompat.RECEIVER_NOT_EXPORTED)
        val root = LinearLayout(this); root.orientation = LinearLayout.VERTICAL; root.setPadding(24, 24, 24, 24)
        part = EditText(this); part.setText("BOOT"); part.inputType = InputType.TYPE_CLASS_TEXT
        root.addView(TextView(this).apply { text = "Partition (by-name):" })
        root.addView(part)
        btn(root, "1. Connect phone (USB-OTG, phone in TWRP)") { connect() }
        btn(root, "2. Check") { needAdb { a -> thread { check(a) } } }
        btn(root, "3. Flash image to partition...") { pick(reqFlash) }
        btn(root, "4. Back up partition...") { needAdb { startBackup() } }
        btn(root, "Reboot phone") { needAdb { a -> thread { try { a.shell("reboot") } catch (_: Exception) {}; say("reboot sent") } } }
        scroll = ScrollView(this); log = TextView(this); log.textSize = 12f; scroll.addView(log)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        say("Connect the Note FE (in TWRP) with an OTG cable, then press 1.")
    }

    override fun onDestroy() { unregisterReceiver(receiver); adb?.close(); super.onDestroy() }

    private fun partName(): String? {
        val p = part.text.toString().trim()
        return if (Regex("[A-Za-z0-9_]+").matches(p)) p else { say("bad partition name"); null }
    }

    private fun needAdb(f: (AdbUsb) -> Unit) { val a = adb; if (a == null) say("not connected: press 1") else f(a) }

    private fun connect() {
        val d = usb.deviceList.values.firstOrNull { AdbUsb.findInterface(it) != null }
        if (d == null) { say("no ADB device found (TWRP running? OTG cable?)"); return }
        if (usb.hasPermission(d)) { open(d); return }
        val fl = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        usb.requestPermission(d, PendingIntent.getBroadcast(this, 0, Intent(permAction).setPackage(packageName), fl))
    }

    private fun open(d: UsbDevice) = thread {
        try {
            adb?.close()
            val a = AdbUsb(usb, d); a.connect(); adb = a
            say("connected: ${a.banner}")
        } catch (e: Exception) { say("connect failed: ${e.message}") }
    }

    private fun check(a: AdbUsb) {
        val p = partName() ?: return
        try {
            say(a.shell("ls -l /dev/block/by-name/$p; getprop ro.product.device").trim())
        } catch (e: Exception) { say("error: ${e.message}") }
    }

    private fun pick(req: Int) {
        needAdb {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            startActivityForResult(i, req)
        }
    }

    private fun startBackup() {
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, "backup.img")
        startActivityForResult(i, reqBackup)
    }

    @Deprecated("simple flow")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        val u = data?.data ?: return
        if (res != RESULT_OK) return
        if (req == reqFlash) {
            var size = 0L
            contentResolver.query(u, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) { val ix = c.getColumnIndex(OpenableColumns.SIZE); if (ix >= 0) size = c.getLong(ix) }
            }
            pendingUri = u; pendingSize = size
            val p = partName() ?: return
            AlertDialog.Builder(this).setTitle("Flash")
                .setMessage("Write this file ($size bytes) to $p?")
                .setPositiveButton("Flash") { _, _ -> needAdb { a -> thread { flash(a, p) } } }
                .setNegativeButton("Cancel", null).show()
        } else if (req == reqBackup) {
            val p = partName() ?: return
            needAdb { a -> thread { backup(a, p, u) } }
        }
    }

    private fun flash(a: AdbUsb, p: String) {
        try {
            val u = pendingUri ?: return
            say("pushing...")
            var last = 0L
            contentResolver.openInputStream(u)!!.use { a.push(it, "/sdcard/notefe_flash.img") { n -> if (n - last > 1_000_000) { last = n; say("  $n bytes") } } }
            val ls = a.shell("ls -l /sdcard/notefe_flash.img")
            say(ls.trim())
            if (pendingSize > 0 && !ls.contains(pendingSize.toString())) { say("STOP: size on phone differs from $pendingSize. Not flashing."); return }
            val out = a.shell("dd if=/sdcard/notefe_flash.img of=/dev/block/by-name/$p bs=4096 && sync; echo RC=\$?")
            say(out.trim())
            say(if (out.contains("RC=0")) "FLASHED. You can press Reboot." else "dd FAILED")
        } catch (e: Exception) { say("error: ${e.message}") }
    }

    private fun backup(a: AdbUsb, p: String, dest: Uri) {
        try {
            say("copying partition on phone...")
            val out = a.shell("dd if=/dev/block/by-name/$p of=/sdcard/notefe_backup.img bs=4096 && sync; echo RC=\$?")
            if (!out.contains("RC=0")) { say("dd failed: $out"); return }
            var last = 0L
            contentResolver.openOutputStream(dest)!!.use { a.pull("/sdcard/notefe_backup.img", it) { n -> if (n - last > 4_000_000) { last = n; say("  $n bytes") } } }
            say("backup saved.")
        } catch (e: Exception) { say("error: ${e.message}") }
    }
}
