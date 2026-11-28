package com.example.phototv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import org.json.JSONArray
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

internal class PcPhoto(val path: String, val mtime: Long, val horizontal: Boolean?)   // horizontal: null = unknown

internal enum class SyncOutcome { OK, PC_NOT_FOUND, EMPTY_PC_FOLDER, BUSY, ERROR }

/**
 * Keeps the TV's own copies of the photos up to date.
 * Rules: only horizontal photos are saved; photos deleted on the PC are removed here;
 * at most 3 GB (or half of the free space, if smaller); newest photos first.
 */
internal object PhotoSync {
    private const val HTTP_PORT = 8765
    private const val FIND_PORT = 8766
    private const val MAX_SIDE = 1920
    private val running = AtomicBoolean(false)

    // ---------- the TV's copies ----------

    fun photoDir(ctx: Context): File = File(ctx.filesDir, "photos").apply { mkdirs() }

    fun localList(ctx: Context): List<File> =
        photoDir(ctx).listFiles { f -> f.name.endsWith(".jpg") }?.toList() ?: emptyList()

    private fun cacheName(rel: String): String =
        MessageDigest.getInstance("SHA-1").digest(rel.toByteArray())
            .joinToString("") { "%02x".format(it) } + ".jpg"

    /** Tiny marker file: "this photo is not horizontal, do not download it again". */
    private fun skipName(rel: String): String = cacheName(rel).removeSuffix(".jpg") + ".skip"

    // ---------- the update ----------

    /**
     * If the PC is on: copy new horizontal photos to the TV and remove ones deleted on the PC.
     * status(text, hideAfterMs) shows short progress notes; onNewPhotos() is called when photos were added.
     */
    fun run(ctx: Context, status: (String, Long) -> Unit, onNewPhotos: () -> Unit): SyncOutcome {
        if (!running.compareAndSet(false, true)) return SyncOutcome.BUSY
        try {
            val prefs = ctx.getSharedPreferences("phototv", Context.MODE_PRIVATE)
            var h = prefs.getString("host", "") ?: ""
            var list = if (h.isNotEmpty()) fetchList(h) else null
            if (list == null) {
                val found = discover()
                if (found != null) {
                    h = found
                    list = fetchList(h)
                }
            }
            if (list == null) return SyncOutcome.PC_NOT_FOUND
            prefs.edit().putString("host", h).apply()
            if (list.isEmpty()) return SyncOutcome.EMPTY_PC_FOLDER

            val dir = photoDir(ctx)
            val keep = list.flatMap { listOf(cacheName(it.path), skipName(it.path)) }.toSet()
            dir.listFiles()?.forEach { if (it.name !in keep) it.delete() }   // deleted on the PC -> gone here too

            val budget = minOf(3L * 1024 * 1024 * 1024, (dir.usableSpace * 0.5).toLong())
            var used = dir.listFiles()?.sumOf { it.length() } ?: 0L
            val todo = list.sortedByDescending { it.mtime }
                .filter { it.horizontal != false && !File(dir, cacheName(it.path)).exists() && !File(dir, skipName(it.path)).exists() }
            var got = 0
            var checked = 0
            var unreadable = 0
            for (p in todo) {
                if (used > budget) break
                checked++
                if (checked == 1 || checked % 5 == 0) {
                    status("Checking photos: $checked of ${todo.size} (saved $got)", 0L)
                }
                val url = "http://$h:$HTTP_PORT/photo?p=" + URLEncoder.encode(p.path, "UTF-8")
                val bytes = httpGet(url, 8000)
                val bmp = if (bytes != null) shrink(bytes) else null
                if (bmp == null) {
                    unreadable++
                    continue
                }
                if (bmp.height >= bmp.width) {   // only horizontal photos are used
                    runCatching { File(dir, skipName(p.path)).createNewFile() }
                    continue
                }
                val out = File(dir, cacheName(p.path))
                val tmp = File(dir, out.name + ".tmp")
                try {
                    FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }
                    tmp.renameTo(out)
                    used += out.length()
                    got++
                } catch (e: Exception) {
                    tmp.delete()
                    continue
                }
                if (got == 1 || got % 10 == 0) onNewPhotos()
            }
            if (got > 0) {
                onNewPhotos()
                status("Saved $got new photos on this TV", 5000L)
            } else if (checked > 0) {
                status("No new horizontal photos found ($unreadable could not be read)", 8000L)
            } else {
                status("", 0L)
            }
            return SyncOutcome.OK
        } catch (e: Exception) {
            status("Sync problem: ${e.message}", 5000L)
            return SyncOutcome.ERROR
        } finally {
            running.set(false)
        }
    }

    // ---------- talking to the PC ----------

    private fun httpGet(url: String, timeoutMs: Int): ByteArray? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = timeoutMs
        c.readTimeout = 20000
        val bytes = if (c.responseCode == 200) c.inputStream.use { it.readBytes() } else null
        c.disconnect()
        bytes
    } catch (e: Exception) {
        null
    }

    private fun fetchList(h: String): List<PcPhoto>? {
        if (h.isEmpty()) return null
        val bytes = httpGet("http://$h:$HTTP_PORT/photos", 3000) ?: return null
        return try {
            val a = JSONArray(String(bytes))
            List(a.length()) {
                val o = a.getJSONObject(it)
                PcPhoto(o.getString("p"), o.optLong("m", 0L), if (o.isNull("h")) null else o.getBoolean("h"))
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Shouts on the home network: "where is Photo Sync?" The PC answers. */
    private fun discover(): String? {
        return try {
            DatagramSocket().use { s ->
                s.broadcast = true
                s.soTimeout = 2000
                val data = "PHOTOSYNC?".toByteArray()
                repeat(3) {
                    s.send(DatagramPacket(data, data.size, InetAddress.getByName("255.255.255.255"), FIND_PORT))
                    try {
                        val p = DatagramPacket(ByteArray(64), 64)
                        s.receive(p)
                        if (String(p.data, 0, p.length).startsWith("PHOTOSYNC:")) return p.address.hostAddress
                    } catch (e: SocketTimeoutException) {
                        // try again
                    }
                }
                null
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Turns a downloaded photo into an upright, screen-size picture (so the TV copy stays small). */
    private fun shrink(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val degrees = try {
            when (ExifInterface(ByteArrayInputStream(bytes))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (e: Exception) {
            0
        }
        if (degrees != 0) {
            val m = Matrix().apply { postRotate(degrees.toFloat()) }
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        }
        val big = max(bmp.width, bmp.height)
        if (big > MAX_SIDE) {
            val r = MAX_SIDE.toFloat() / big
            bmp = Bitmap.createScaledBitmap(bmp, (bmp.width * r).toInt(), (bmp.height * r).toInt(), true)
        }
        return bmp
    }
}
