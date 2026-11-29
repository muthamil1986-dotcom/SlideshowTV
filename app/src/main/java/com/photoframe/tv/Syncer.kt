package com.photoframe.tv

import android.content.Context
import android.net.wifi.WifiManager
import org.json.JSONObject
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/** Talks to the PC app: finds it on Wi-Fi, downloads new photos, removes old ones. */
object Syncer {
    const val HTTP_PORT = 8780
    const val UDP_PORT = 8781
    private val busy = AtomicBoolean(false)

    fun photosDir(ctx: Context): File = File(ctx.filesDir, "photos").also { it.mkdirs() }
    fun prefs(ctx: Context) = ctx.getSharedPreferences("photoframe", Context.MODE_PRIVATE)

    /** Blocking - call from a background thread. Returns a status message. */
    fun sync(ctx: Context): String {
        if (!busy.compareAndSet(false, true)) return "Sync already running"
        try {
            val host = findPc(ctx) ?: return "PC not found - using saved photos"
            val ids = fetchManifest(host) ?: return "PC not reachable - using saved photos"
            val dir = photosDir(ctx)
            val have = dir.list()?.toSet() ?: emptySet()

            // 1) download everything new first (old photos stay until this succeeds)
            var downloaded = 0
            for (id in ids) {
                if (id in have) continue
                if (!download(host, id, dir)) return "Download interrupted - keeping saved photos"
                downloaded++
            }

            // 2) only now remove photos that are no longer in the PC's latest 50
            var removed = 0
            if (ids.isNotEmpty()) {
                val keep = ids.toSet()
                dir.listFiles()?.forEach { f ->
                    if (f.name !in keep) { f.delete(); removed++ }
                }
            }
            prefs(ctx).edit()
                .putString("last_host", host)
                .putLong("last_sync", System.currentTimeMillis())
                .apply()
            return "Synced: $downloaded new, $removed removed, ${ids.size} photos on TV"
        } catch (e: Exception) {
            return "Sync error: ${e.message}"
        } finally {
            busy.set(false)
        }
    }

    private fun findPc(ctx: Context): String? {
        val p = prefs(ctx)
        val candidates = listOf(p.getString("manual_host", ""), p.getString("last_host", ""))
            .mapNotNull { it?.trim() }.filter { it.isNotEmpty() }.distinct()
        for (c in candidates) if (fetchManifest(c) != null) return c
        return discover(ctx)
    }

    /** Broadcasts "is anyone there?" on the Wi-Fi network; the PC app answers. */
    private fun discover(ctx: Context): String? {
        val targets = mutableListOf<InetAddress>(InetAddress.getByName("255.255.255.255"))
        try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val d = wm?.dhcpInfo
            if (d != null && d.ipAddress != 0) {
                val bc = (d.ipAddress and d.netmask) or d.netmask.inv()
                val b = ByteArray(4) { i -> ((bc shr (8 * i)) and 0xFF).toByte() }
                targets.add(InetAddress.getByAddress(b))
            }
        } catch (_: Exception) {}

        val msg = "FIRETV_PHOTO_DISCOVER".toByteArray()
        DatagramSocket().use { s ->
            s.broadcast = true
            s.soTimeout = 1200
            repeat(3) {
                for (t in targets) {
                    try { s.send(DatagramPacket(msg, msg.size, t, UDP_PORT)) } catch (_: Exception) {}
                }
                try {
                    val buf = ByteArray(64)
                    val pkt = DatagramPacket(buf, buf.size)
                    s.receive(pkt)
                    if (String(pkt.data, 0, pkt.length) == "FIRETV_PHOTO_PC") {
                        return pkt.address.hostAddress
                    }
                } catch (_: SocketTimeoutException) {}
            }
        }
        return null
    }

    private fun fetchManifest(host: String): List<String>? {
        return try {
            val c = URL("http://$host:$HTTP_PORT/manifest.json").openConnection() as HttpURLConnection
            c.connectTimeout = 3000
            c.readTimeout = 15000
            val text = c.inputStream.bufferedReader().use { it.readText() }
            val arr = JSONObject(text).getJSONArray("photos")
            List(arr.length()) { arr.getJSONObject(it).getString("id") }
        } catch (_: Exception) {
            null
        }
    }

    private fun download(host: String, id: String, dir: File): Boolean {
        val tmp = File(dir, "$id.tmp")
        return try {
            val c = URL("http://$host:$HTTP_PORT/photo/$id").openConnection() as HttpURLConnection
            c.connectTimeout = 5000
            c.readTimeout = 30000
            if (c.responseCode != 200) return false
            c.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
            tmp.renameTo(File(dir, id))
        } catch (_: Exception) {
            tmp.delete()
            false
        }
    }
}
