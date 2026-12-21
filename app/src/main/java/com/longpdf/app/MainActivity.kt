package com.longpdf.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private lateinit var pickBtn: Button
    private lateinit var openBtn: Button
    private lateinit var createBtn: Button
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var options: LinearLayout
    private lateinit var infoTv: TextView
    private lateinit var qualityLabel: TextView
    private lateinit var seek: SeekBar
    private lateinit var scaleGroup: RadioGroup
    private lateinit var estimateTv: TextView
    private lateinit var detailTv: TextView

    private var lastPdf: Uri? = null

    // ---- selection / settings state (main thread only) ----
    private var uris: List<Uri> = emptyList()
    private var originalBytes = -1L
    private var quality = 75
    private var scalePct = 100
    private var ready: Compressed? = null

    // Bumped on every settings change; running estimate jobs notice and abort.
    @Volatile private var gen = 0
    private val workLock = Any()

    private companion object {
        const val REQ_PICK = 1
        // PDF viewers choke above ~14400 units per side; we scale the PAGE
        // units down (pixels are kept at full resolution).
        const val MAX_PAGE_UNITS = 14400
        const val MAX_DECODE_PIXELS = 60_000_000L
        const val TMP_PREFIX = "lp_"
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // remove leftovers from a previous crashed run
        cacheDir.listFiles()?.forEach { if (it.name.startsWith(TMP_PREFIX)) it.delete() }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(32), dp(24), dp(32))
        }
        val title = TextView(this).apply {
            text = "Shad Pipeline"
            textSize = 28f
            gravity = Gravity.CENTER
        }
        val hint = TextView(this).apply {
            text = "Pick one or more long screenshots (or share them to this app).\n" +
                "Result: one continuous page, no margins.\n" +
                "Choose compression and see the final PDF size before saving."
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(20))
        }
        pickBtn = Button(this).apply {
            text = "Choose images"
            setOnClickListener { pick() }
        }

        // ---- compression options (hidden until images are chosen) ----
        options = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(20), 0, 0)
        }
        infoTv = TextView(this)
        qualityLabel = TextView(this).apply { setPadding(0, dp(16), 0, 0) }
        seek = SeekBar(this).apply {
            min = 20
            max = 100
            progress = quality
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    quality = p
                    updateQualityLabel()
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {
                    scheduleEstimate()
                }
            })
        }
        val scaleLabel = TextView(this).apply {
            text = "Resolution (share of original pixels)"
            setPadding(0, dp(16), 0, 0)
        }
        scaleGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        for (p in listOf(100, 75, 50, 25)) {
            scaleGroup.addView(RadioButton(this).apply {
                id = View.generateViewId()
                text = "$p%"
                tag = p
                isChecked = (p == scalePct)
            })
        }
        scaleGroup.setOnCheckedChangeListener { g, id ->
            val p = g.findViewById<View>(id)?.tag as? Int ?: return@setOnCheckedChangeListener
            if (p != scalePct) {
                scalePct = p
                scheduleEstimate()
            }
        }
        estimateTv = TextView(this).apply {
            textSize = 20f
            setPadding(0, dp(20), 0, 0)
        }
        detailTv = TextView(this).apply { setPadding(0, dp(4), 0, dp(12)) }
        createBtn = Button(this).apply {
            text = "Create PDF"
            isEnabled = false
            setOnClickListener { createPdf() }
        }
        options.addView(infoTv)
        options.addView(qualityLabel)
        options.addView(seek)
        options.addView(scaleLabel)
        options.addView(scaleGroup)
        options.addView(estimateTv)
        options.addView(detailTv)
        options.addView(createBtn)
        updateQualityLabel()

        progress = ProgressBar(this).apply { visibility = View.GONE }
        status = TextView(this).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(16))
        }
        openBtn = Button(this).apply {
            text = "Open PDF"
            visibility = View.GONE
            setOnClickListener { openPdf() }
        }
        root.addView(title)
        root.addView(hint)
        root.addView(Button(this).apply {
            text = "Enable Shad capture (Accessibility)"
            setOnClickListener {
                startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        })
        root.addView(pickBtn)
        root.addView(options)
        root.addView(progress)
        root.addView(status)
        root.addView(openBtn)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }
        setContentView(scroll)

        handleIntent(intent)
    }

    override fun onDestroy() {
        gen++
        discard(ready)
        ready = null
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    @Suppress("DEPRECATION")
    private fun handleIntent(i: Intent?) {
        i ?: return
        val list = ArrayList<Uri>()
        when (i.action) {
            Intent.ACTION_SEND ->
                (i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let { list.add(it) }
            Intent.ACTION_SEND_MULTIPLE ->
                i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { list.addAll(it) }
        }
        if (list.isNotEmpty()) onImagesSelected(list)
    }

    private fun pick() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = "image/*"
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_PICK)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return
        val list = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (n in 0 until clip.itemCount) list.add(clip.getItemAt(n).uri)
        } else data.data?.let { list.add(it) }
        if (list.isNotEmpty()) onImagesSelected(list)
    }

    private fun ui(block: () -> Unit) = runOnUiThread(block)

    // ------------------------------------------------------------------
    //  UI helpers
    // ------------------------------------------------------------------

    private fun updateQualityLabel() {
        qualityLabel.text = "JPEG quality: $quality"
    }

    private fun fmtSize(b: Long): String =
        if (b >= 1024L * 1024L) String.format(Locale.US, "%.1f MB", b / 1048576.0)
        else String.format(Locale.US, "%d KB", max(1L, (b + 512) / 1024))

    private fun setControlsEnabled(enabled: Boolean) {
        pickBtn.isEnabled = enabled
        seek.isEnabled = enabled
        for (n in 0 until scaleGroup.childCount) scaleGroup.getChildAt(n).isEnabled = enabled
        createBtn.isEnabled = enabled && ready != null
    }

    private fun setBusy(busy: Boolean, msg: String) = ui {
        setControlsEnabled(!busy)
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        status.text = msg
        if (busy) openBtn.visibility = View.GONE
    }

    // ------------------------------------------------------------------
    //  Selection + live size estimate
    // ------------------------------------------------------------------

    private fun onImagesSelected(list: List<Uri>) {
        uris = list
        originalBytes = -1L
        options.visibility = View.VISIBLE
        status.text = ""
        openBtn.visibility = View.GONE
        infoTv.text = list.size.toString() + (if (list.size == 1) " image" else " images") + " selected"
        scheduleEstimate()
        // original total size (cheap, done off the UI thread)
        val snapshot = list
        Thread {
            var total = 0L
            var known = true
            for (u in snapshot) {
                val sz = querySize(u)
                if (sz < 0) known = false else total += sz
            }
            ui {
                if (snapshot === uris) {
                    originalBytes = if (known) total else -1L
                    ready?.let { showEstimate(it) }
                    if (known) {
                        infoTv.text = snapshot.size.toString() +
                            (if (snapshot.size == 1) " image" else " images") +
                            " · original " + fmtSize(total)
                    }
                }
            }
        }.start()
    }

    private fun scheduleEstimate() {
        if (uris.isEmpty()) return
        val myGen = ++gen
        discard(ready)
        ready = null
        status.text = ""
        openBtn.visibility = View.GONE
        progress.visibility = View.VISIBLE
        estimateTv.text = "Estimating final size…"
        detailTv.text = ""
        setControlsEnabled(true) // sliders stay usable, Create stays disabled (ready == null)

        val list = uris
        val q = quality
        val sc = scalePct
        Thread {
            try {
                Thread.sleep(350) // debounce quick successive changes
                if (myGen != gen) return@Thread
                val c = compressAll(list, q, sc, myGen) ?: return@Thread
                ui {
                    if (myGen == gen) {
                        ready = c
                        progress.visibility = View.GONE
                        showEstimate(c)
                        setControlsEnabled(true)
                    } else discard(c)
                }
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                ui {
                    if (myGen == gen) {
                        progress.visibility = View.GONE
                        estimateTv.text = "Failed: " + (t.message ?: t.javaClass.simpleName)
                    }
                }
            }
        }.start()
    }

    private fun showEstimate(c: Compressed) {
        estimateTv.text = "Estimated PDF size: " + fmtSize(c.pdfSize)
        val sb = StringBuilder()
        if (originalBytes > 0) {
            val delta = (1.0 - c.pdfSize.toDouble() / originalBytes) * 100.0
            sb.append("Original images: ").append(fmtSize(originalBytes)).append(" · ")
            if (delta >= 0) sb.append("saves ").append(delta.roundToInt()).append("%")
            else sb.append((-delta).roundToInt()).append("% larger")
            sb.append('\n')
        }
        sb.append("Page: ").append(c.pageW).append(" × ").append(c.pageH).append(" units")
        detailTv.text = sb.toString()
    }

    // ------------------------------------------------------------------
    //  Compression (each image -> JPEG file in cacheDir)
    // ------------------------------------------------------------------

    private data class Dim(val w: Int, val h: Int)

    private class Jpeg(val file: File, val w: Int, val h: Int, val bytes: Long)

    private class Compressed(
        val jpegs: List<Jpeg>,
        val heights: List<Int>,   // per-image height in layout pixel space (width = W)
        val totalH: Int,
        val pageW: Int,
        val pageH: Int,
        val pdfSize: Long
    )

    private fun discard(c: Compressed?) {
        c?.jpegs?.forEach { it.file.delete() }
    }

    private fun querySize(uri: Uri): Long {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst() && !it.isNull(0)) return it.getLong(0)
            }
        } catch (_: Exception) {}
        return -1L
    }

    private fun bounds(uri: Uri): Dim {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, o) }
        if (o.outWidth <= 0 || o.outHeight <= 0) throw IllegalStateException("Not an image")
        return Dim(o.outWidth, o.outHeight)
    }

    /** Returns null if cancelled (a newer settings change arrived). */
    private fun compressAll(list: List<Uri>, q: Int, sc: Int, myGen: Int): Compressed? =
        synchronized(workLock) { compressLocked(list, q, sc, myGen) }

    private fun compressLocked(list: List<Uri>, q: Int, sc: Int, myGen: Int): Compressed? {
        if (myGen != gen) return null

        // 1) layout: target width = widest image
        val dims = list.map { bounds(it) }
        val W = dims.maxOf { it.w }
        val heights = dims.map { max(1, (it.h.toDouble() * W / it.w).roundToInt()) }
        val totalH = heights.sum()
        val s = minOf(1.0, MAX_PAGE_UNITS.toDouble() / max(W, totalH))
        val pageW = max(1, (W * s).roundToInt())
        val pageH = max(1, ceil(totalH * s).toInt())

        // 2) compress every image
        val jpegs = ArrayList<Jpeg>()
        try {
            for (i in list.indices) {
                if (myGen != gen) {
                    jpegs.forEach { it.file.delete() }
                    return null
                }
                ui { if (myGen == gen) estimateTv.text = "Compressing " + (i + 1) + " / " + list.size + "…" }
                jpegs.add(compressOne(list[i], dims[i], sc, q, File(cacheDir, TMP_PREFIX + myGen + "_" + i + ".jpg")))
            }
        } catch (t: Throwable) {
            jpegs.forEach { it.file.delete() }
            throw t
        }

        // 3) exact final size: run the real PDF writer into a counting sink
        val draft = Compressed(jpegs, heights, totalH, pageW, pageH, 0L)
        val counter = CountingOut(null)
        writePdf(counter, draft)
        return Compressed(jpegs, heights, totalH, pageW, pageH, counter.count)
    }

    private fun compressOne(uri: Uri, d: Dim, scalePct: Int, quality: Int, outFile: File): Jpeg {
        var tw = max(1L, d.w.toLong() * scalePct / 100)
        var th = max(1L, d.h.toLong() * scalePct / 100)
        while (tw * th > MAX_DECODE_PIXELS) { tw = max(1L, tw / 2); th = max(1L, th / 2) }

        // largest power-of-two subsample that still leaves >= target pixels
        var sample = 1
        while (d.w / (sample * 2) >= tw && d.h / (sample * 2) >= th) sample *= 2

        val o = BitmapFactory.Options().apply { inSampleSize = sample }
        var bmp = contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, o) }
            ?: throw IllegalStateException("Could not decode image")

        if (bmp.width != tw.toInt() || bmp.height != th.toInt()) {
            val scaled = Bitmap.createScaledBitmap(bmp, tw.toInt(), th.toInt(), true)
            if (scaled !== bmp) bmp.recycle()
            bmp = scaled
        }
        // JPEG has no alpha: flatten transparent PNGs onto white
        if (bmp.hasAlpha()) {
            val flat = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
            val cv = Canvas(flat)
            cv.drawColor(Color.WHITE)
            cv.drawBitmap(bmp, 0f, 0f, null)
            bmp.recycle()
            bmp = flat
        }
        val w = bmp.width
        val h = bmp.height
        try {
            BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use {
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, quality, it))
                    throw IllegalStateException("JPEG compression failed")
            }
        } finally {
            bmp.recycle()
        }
        return Jpeg(outFile, w, h, outFile.length())
    }

    // ------------------------------------------------------------------
    //  Minimal PDF writer: one page, JPEG streams embedded as-is (DCTDecode)
    //  so the file size is exactly sum(JPEG bytes) + a few hundred bytes.
    // ------------------------------------------------------------------

    private class CountingOut(private val sink: OutputStream?) : OutputStream() {
        var count = 0L
            private set
        override fun write(b: Int) { sink?.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { sink?.write(b, off, len); count += len }
        fun text(s: String) { val b = s.toByteArray(Charsets.ISO_8859_1); write(b, 0, b.size) }
        fun file(f: File, size: Long) {
            if (sink == null) { count += size; return }
            FileInputStream(f).use { ins ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    write(buf, 0, n)
                }
            }
        }
    }

    private fun num(v: Double) = String.format(Locale.US, "%.3f", v)

    private fun writePdf(os: CountingOut, c: Compressed) {
        val n = c.jpegs.size
        val offsets = LongArray(5 + n)

        os.text("%PDF-1.4\n")
        os.write(byteArrayOf('%'.code.toByte(), 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), '\n'.code.toByte()))

        offsets[1] = os.count
        os.text("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")
        offsets[2] = os.count
        os.text("2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n")

        val xobjs = StringBuilder()
        for (i in 0 until n) xobjs.append("/Im").append(i).append(' ').append(5 + i).append(" 0 R ")
        offsets[3] = os.count
        os.text(
            "3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 " + c.pageW + " " + c.pageH + "] " +
                "/Resources << /XObject << " + xobjs + ">> >> /Contents 4 0 R >>\nendobj\n"
        )

        // content stream: stack images top to bottom, full page width
        val content = StringBuilder()
        var cum = 0
        val overlap = 0.5 // tiny overlap hides hairline seams between images
        for (i in 0 until n) {
            val top = c.pageH.toDouble() * cum / c.totalH
            val hUnits = c.pageH.toDouble() * c.heights[i] / c.totalH
            val yBottom = c.pageH - top - hUnits - overlap
            content.append("q ").append(c.pageW).append(" 0 0 ").append(num(hUnits + overlap)).append(" 0 ")
                .append(num(yBottom)).append(" cm /Im").append(i).append(" Do Q\n")
            cum += c.heights[i]
        }
        val contentBytes = content.toString().toByteArray(Charsets.ISO_8859_1)
        offsets[4] = os.count
        os.text("4 0 obj\n<< /Length " + contentBytes.size + " >>\nstream\n")
        os.write(contentBytes, 0, contentBytes.size)
        os.text("endstream\nendobj\n")

        for (i in 0 until n) {
            val j = c.jpegs[i]
            offsets[5 + i] = os.count
            os.text(
                (5 + i).toString() + " 0 obj\n<< /Type /XObject /Subtype /Image /Width " + j.w +
                    " /Height " + j.h + " /ColorSpace /DeviceRGB /BitsPerComponent 8 " +
                    "/Filter /DCTDecode /Length " + j.bytes + " >>\nstream\n"
            )
            os.file(j.file, j.bytes)
            os.text("\nendstream\nendobj\n")
        }

        val xrefPos = os.count
        val total = 5 + n
        val xref = StringBuilder()
        xref.append("xref\n0 ").append(total).append("\n0000000000 65535 f \n")
        for (k in 1 until total) xref.append(String.format(Locale.US, "%010d 00000 n \n", offsets[k]))
        xref.append("trailer\n<< /Size ").append(total).append(" /Root 1 0 R >>\nstartxref\n")
            .append(xrefPos).append("\n%%EOF\n")
        os.text(xref.toString())
    }

    // ------------------------------------------------------------------
    //  Save
    // ------------------------------------------------------------------

    private fun displayName(uri: Uri): String {
        var name: String? = null
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) name = it.getString(0)
            }
        } catch (_: Exception) {}
        val base = name?.substringBeforeLast('.')?.takeIf { it.isNotBlank() }
            ?: ("long_" + System.currentTimeMillis())
        return base
    }

    private fun createPdf() {
        val c = ready ?: return
        val first = uris.firstOrNull() ?: return
        setBusy(true, "Saving…")
        Thread {
            try {
                val out = savePdf(c, first)
                lastPdf = out
                ui {
                    setControlsEnabled(true)
                    progress.visibility = View.GONE
                    status.text = "Saved to Downloads ✔  (" + fmtSize(c.pdfSize) + ")"
                    openBtn.visibility = View.VISIBLE
                }
            } catch (t: Throwable) {
                setBusy(false, "Failed: " + (t.message ?: t.javaClass.simpleName))
            }
        }.start()
    }

    private fun savePdf(c: Compressed, first: Uri): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName(first) + ".pdf")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/pdf")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val out = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create file")
        try {
            contentResolver.openOutputStream(out)!!.use { raw ->
                val buffered = BufferedOutputStream(raw, 64 * 1024)
                writePdf(CountingOut(buffered), c)
                buffered.flush()
            }
        } catch (t: Throwable) {
            try { contentResolver.delete(out, null, null) } catch (_: Exception) {}
            throw t
        }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        contentResolver.update(out, values, null, null)
        return out
    }

    private fun openPdf() {
        val u = lastPdf ?: return
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(u, "application/pdf")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "No PDF viewer installed. File is in Downloads.", Toast.LENGTH_LONG).show()
        }
    }
}
