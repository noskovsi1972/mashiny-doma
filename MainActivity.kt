package com.dom.plates

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.dom.plates.databinding.ActivityMainBinding
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var cameraExecutor: ExecutorService
    private var imageCapture: ImageCapture? = null
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private var entries: List<Entry> = emptyList()

    data class Entry(val apt: Int, val plates: List<String>, val owners: String)
    private data class Match(val entry: Entry, val plate: String, val score: Int)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera()
            else Toast.makeText(this, "Без камеры сканирование недоступно", Toast.LENGTH_LONG).show()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        cameraExecutor = Executors.newSingleThreadExecutor()
        entries = loadEntries()
        b.tvInfo.text = "Квартир: ${entries.size} · номеров: ${entries.sumOf { it.plates.size }}"

        b.btnCapture.setOnClickListener { takePhoto() }
        b.btnFind.setOnClickListener { search(b.etQuery.text.toString()) }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) startCamera() else permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    // ---------------- база ----------------

    private fun loadEntries(): List<Entry> {
        val json = assets.open("plates.json").bufferedReader().use { it.readText() }
        val arr = JSONObject(json).getJSONArray("apartments")
        val list = ArrayList<Entry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val plates = o.getJSONArray("plates")
            val ps = ArrayList<String>(plates.length())
            for (j in 0 until plates.length()) ps.add(plates.getString(j))
            list.add(Entry(o.getInt("apt"), ps, o.optString("owners", "")))
        }
        return list
    }

    // ---------------- камера ----------------

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(b.previewView.surfaceProvider)
                }
                imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                provider.unbindAll()
                provider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture
                )
            } catch (e: Exception) {
                Toast.makeText(this, "Камера недоступна: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun takePhoto() {
        val cap = imageCapture ?: return
        b.tvResult.text = "Снимаю…"
        cap.takePicture(cameraExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val bmp = image.toBitmap()
                val rotation = image.imageInfo.rotationDegrees
                image.close()
                recognizer.process(InputImage.fromBitmap(bmp, rotation))
                    .addOnSuccessListener { text ->
                        runOnUiThread { onRecognized(text.text) }
                    }
                    .addOnFailureListener { e ->
                        runOnUiThread { b.tvResult.text = "Не удалось распознать: ${e.message}" }
                    }
            }

            override fun onError(exception: ImageCaptureException) {
                runOnUiThread { b.tvResult.text = "Ошибка камеры: ${exception.message}" }
            }
        })
    }

    // ---------------- распознавание и поиск ----------------

    private fun onRecognized(text: String) {
        if (text.isBlank()) {
            b.tvResult.text = "Текст на фото не найден.\nСфотографируйте номер ближе и ровнее или введите его вручную."
            return
        }
        val m = bestMatch(text)
        b.tvResult.text = when {
            m == null -> "Номер не распознан.\nВведите номер вручную.\n\nРаспознанный текст:\n$text"
            m.score <= 2 -> format(m)
            m.score <= 3 -> "Распознано неуверенно. Возможно, это:\n\n" + format(m) +
                    "\n\nПроверьте номер вручную.\nРаспознанный текст:\n$text"
            else -> "Такого номера нет в базе.\n\nРаспознанный текст:\n$text"
        }
    }

    private fun format(m: Match): String {
        val sb = StringBuilder()
        sb.append("КВАРТИРА № ").append(m.entry.apt).append("\n\n")
        sb.append("Номера: ").append(m.entry.plates.joinToString(", ")).append("\n")
        if (m.entry.owners.isNotBlank()) sb.append("Владелец(ы): ").append(m.entry.owners).append("\n")
        sb.append("\nРаспознан номер: ").append(m.plate)
        return sb.toString()
    }

    private fun search(query: String) {
        val q = query.trim()
        if (q.isEmpty()) return
        if (q.matches(Regex("\\d{1,3}"))) {
            val e = entries.firstOrNull { it.apt == q.toIntOrNull() }
            b.tvResult.text = if (e != null) {
                "КВАРТИРА № ${e.apt}\n\nНомера: ${e.plates.joinToString(", ")}\n" +
                        (if (e.owners.isNotBlank()) "Владелец(ы): ${e.owners}" else "")
            } else "Квартиры № $q нет в базе."
            return
        }
        val m = bestMatch(q)
        b.tvResult.text = when {
            m == null -> "Не найдено."
            m.score <= 3 -> format(m)
            else -> "Похожего номера нет в базе (ближайший: ${m.plate}, кв. ${m.entry.apt})."
        }
    }

    // ---------------- сопоставление ----------------

    private val plateRegex =
        Regex("[АВЕКМНОРСТУХ][0-9]{3}[АВЕКМНОРСТУХ]{2}[0-9]{0,3}")

    private fun normalize(src: String): String {
        val look = mapOf(
            'A' to 'А', 'B' to 'В', 'E' to 'Е', 'K' to 'К', 'M' to 'М', 'H' to 'Н',
            'O' to 'О', 'P' to 'Р', 'C' to 'С', 'T' to 'Т', 'Y' to 'У', 'X' to 'Х'
        )
        val allowed = "АВЕКМНОРСТУХ"
        val sb = StringBuilder()
        for (ch in src.uppercase()) {
            val c = look[ch] ?: ch
            if (c.isDigit() || allowed.contains(c)) sb.append(c)
        }
        return sb.toString()
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev; prev = cur; cur = tmp
        }
        return prev[b.length]
    }

    private fun score(cand: String, plate: String): Int {
        val d1 = levenshtein(cand, plate)
        val d2 = if (cand.length >= 6 && plate.length >= 6)
            levenshtein(cand.take(6), plate.take(6)) + 1 else 99
        return minOf(d1, d2)
    }

    private fun bestMatch(raw: String): Match? {
        val t = normalize(raw)
        val found = plateRegex.findAll(t).map { it.value }.toList()
        val candidates = when {
            found.isNotEmpty() -> found
            t.length >= 6 -> listOf(t.take(9))
            else -> return null
        }
        var best: Match? = null
        for (c in candidates) {
            for (e in entries) {
                for (p in e.plates) {
                    val s = score(c, normalize(p))
                    if (best == null || s < best!!.score) best = Match(e, p, s)
                }
            }
        }
        return best
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }
}

