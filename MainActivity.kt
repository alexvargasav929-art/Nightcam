package com.example.nightcam

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import kotlin.math.abs

class MainActivity : ComponentActivity() {
    private lateinit var preview: PreviewView
    private lateinit var status: TextView
    private lateinit var button: Button
    private var capture: ImageCapture? = null
    private var camera: Camera? = null
    private val exec = Executors.newSingleThreadExecutor()
    private val frames = 8

    private val perm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else status.text = "Permesso fotocamera negato"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this)
        preview = PreviewView(this)
        status = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 16f
            gravity = Gravity.CENTER; setPadding(24, 90, 24, 24)
        }
        button = Button(this).apply { text = "NOTTE"; setOnClickListener { shoot() } }
        root.addView(preview, FrameLayout.LayoutParams(-1, -1))
        root.addView(status, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        root.addView(button, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = 160 })
        setContentView(root)
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else perm.launch(Manifest.permission.CAMERA)
    }

    private fun startCamera() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            val p = f.get()
            val pv = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            capture = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build()
            p.unbindAll()
            camera = p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, capture)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun shoot() {
        val cap = capture ?: return
        val cam = camera ?: return
        button.isEnabled = false
        // Sovraesposizione AE al massimo: ogni frame cattura più luce
        cam.cameraControl.setExposureCompensationIndex(cam.cameraInfo.exposureState.exposureCompensationRange.upper)
        val shots = ArrayList<ByteArray>()
        fun next() {
            status.text = "Scatto ${shots.size + 1}/$frames - tieni fermo il telefono"
            cap.takePicture(exec, object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val buf = image.planes[0].buffer
                    val bytes = ByteArray(buf.remaining()); buf.get(bytes)
                    val rot = image.imageInfo.rotationDegrees
                    image.close()
                    shots.add(bytes)
                    if (shots.size < frames) runOnUiThread { next() } else merge(shots, rot)
                }
                override fun onError(exception: ImageCaptureException) {
                    runOnUiThread { finish(exception.message ?: "Errore di scatto") }
                }
            })
        }
        next()
    }

    private fun finish(msg: String) {
        camera?.cameraControl?.setExposureCompensationIndex(0)
        status.text = msg
        button.isEnabled = true
    }

    private fun small(px: IntArray, w: Int, h: Int): IntArray {
        val sw = w / 8; val sh = h / 8
        val o = IntArray(sw * sh)
        for (y in 0 until sh) for (x in 0 until sw) {
            val p = px[(y * 8) * w + x * 8]
            o[y * sw + x] = (Color.red(p) * 3 + Color.green(p) * 6 + Color.blue(p)) / 10
        }
        return o
    }

    // Allineamento globale: cerca lo spostamento (±6 px a risoluzione ridotta, ×8 reale) con minor differenza
    private fun findShift(ref: IntArray, cur: IntArray, sw: Int, sh: Int): Pair<Int, Int> {
        val r = 6; var best = Long.MAX_VALUE; var bx = 0; var by = 0
        for (dy in -r..r) for (dx in -r..r) {
            var s = 0L
            for (y in r until sh - r) for (x in r until sw - r) s += abs(ref[y * sw + x] - cur[(y + dy) * sw + x + dx])
            if (s < best) { best = s; bx = dx; by = dy }
        }
        return Pair(bx * 8, by * 8)
    }

    private fun merge(shots: List<ByteArray>, rot: Int) {
        runOnUiThread { status.text = "Elaborazione..." }
        try {
            val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
            var w = 0; var h = 0
            var sr = IntArray(0); var sg = IntArray(0); var sb = IntArray(0)
            var refSmall = IntArray(0)
            for ((i, jpg) in shots.withIndex()) {
                val bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.size, opts)
                if (i == 0) { w = bmp.width; h = bmp.height; sr = IntArray(w * h); sg = IntArray(w * h); sb = IntArray(w * h) }
                val px = IntArray(w * h)
                bmp.getPixels(px, 0, w, 0, 0, w, h); bmp.recycle()
                val sm = small(px, w, h)
                var dx = 0; var dy = 0
                if (i == 0) refSmall = sm else { val s = findShift(refSmall, sm, w / 8, h / 8); dx = s.first; dy = s.second }
                for (y in 0 until h) {
                    val row = (y + dy).coerceIn(0, h - 1) * w
                    for (x in 0 until w) {
                        val p = px[row + (x + dx).coerceIn(0, w - 1)]
                        val k = y * w + x
                        sr[k] += (p shr 16) and 255; sg[k] += (p shr 8) and 255; sb[k] += p and 255
                    }
                }
            }
            val n = shots.size
            var sum = 0L
            for (k in 0 until w * h) sum += (sr[k] * 3 + sg[k] * 6 + sb[k]) / 10
            val mean = sum.toFloat() / (w * h) / n
            val gain = (110f / mean.coerceAtLeast(1f)).coerceIn(1f, 2.5f)
            // Tone mapping: guadagno sulle ombre + curva gamma
            val lut = IntArray(255 * n + 1) { s ->
                (255.0 * Math.pow(minOf(1.0, s.toDouble() / n * gain / 255.0), 0.8)).toInt()
            }
            val out = IntArray(w * h) { k -> Color.rgb(lut[sr[k]], lut[sg[k]], lut[sb[k]]) }
            var res = Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
            if (rot != 0) res = Bitmap.createBitmap(res, 0, 0, w, h, Matrix().apply { postRotate(rot.toFloat()) }, true)
            val cv = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "NIGHT_${System.currentTimeMillis()}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/NightCam")
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)!!
            contentResolver.openOutputStream(uri)!!.use { res.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            runOnUiThread { finish("Foto salvata in Pictures/NightCam") }
        } catch (e: Throwable) {
            runOnUiThread { finish("Errore: ${e.message}") }
        }
    }
}
