package com.xianying.g0

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.xianying.g0.model.OnnxMobileClipProvider
import java.util.concurrent.Executors
import kotlin.math.sqrt

class MainActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var runButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 72, 56, 56)
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.rgb(244, 248, 255), Color.WHITE),
            )
        }
        layout.addView(title("显 影"))
        layout.addView(
            TextView(this).apply {
                text = "本地相册叙事引擎 · MobileCLIP-S0 双塔演示"
                textSize = 16f
                setTextColor(Color.rgb(65, 78, 96))
                setPadding(0, 10, 0, 32)
            }
        )
        layout.addView(
            card().apply {
                addView(
                    TextView(this@MainActivity).apply {
                        text = "模型：MobileCLIP-S0\n运行方式：Android端侧 ONNX Runtime\n图像塔：INT8 · 256×256\n文本塔：INT8 · 77 tokens\n网络：不需要"
                        textSize = 17f
                        setTextColor(Color.rgb(35, 48, 66))
                        setLineSpacing(8f, 1f)
                        setPadding(38, 34, 38, 34)
                    }
                )
            },
            margin(0, 0, 0, 28),
        )
        status = TextView(this).apply {
            text = "等待运行"
            textSize = 16f
            setTextColor(Color.rgb(44, 58, 78))
            setPadding(8, 22, 8, 22)
        }
        layout.addView(status)
        runButton = Button(this).apply {
            text = "运行本地模型演示"
            textSize = 17f
            setOnClickListener { runDemo() }
        }
        layout.addView(
            runButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        setContentView(layout)
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun runDemo() {
        runButton.isEnabled = false
        status.text = "正在加载双塔模型并执行端侧推理..."
        executor.execute {
            try {
                val started = System.nanoTime()
                val bitmap = demoBitmap()
                val (text, image, providerLoadAndInference) =
                    OnnxMobileClipProvider.fromAssets(applicationContext).use { provider ->
                        val loadStarted = System.nanoTime()
                        val textVector = provider.embedText("a photo of a sunset")
                        val imageVector = provider.embedImage(bitmap)
                        Triple(
                            textVector,
                            imageVector,
                            (System.nanoTime() - loadStarted) / 1_000_000.0,
                        )
                    }
                bitmap.recycle()
                val cosine = cosine(text, image)
                val elapsed = (System.nanoTime() - started) / 1_000_000.0
                mainHandler.post {
                    status.text =
                        "模型推理成功\n图像向量：512维，已归一化\n文本向量：512维，已归一化\n" +
                            "图文余弦：%.4f\n总耗时：%.0f ms（含首次模型加载）".format(
                                cosine,
                                elapsed,
                            )
                    runButton.isEnabled = true
                }
            } catch (error: Throwable) {
                mainHandler.post {
                    status.text = "模型运行失败：${error.javaClass.simpleName}"
                    runButton.isEnabled = true
                }
            }
        }
    }

    private fun demoBitmap(): Bitmap {
        val bitmap = Bitmap.createBitmap(320, 480, Bitmap.Config.ARGB_8888)
        for (y in 0 until bitmap.height) {
            val ratio = y / (bitmap.height - 1f)
            val color = Color.rgb(
                (35 + 150 * ratio).toInt(),
                (75 + 115 * ratio).toInt(),
                (160 + 70 * ratio).toInt(),
            )
            for (x in 0 until bitmap.width) bitmap.setPixel(x, y, color)
        }
        return bitmap
    }

    private fun title(value: String) =
        TextView(this).apply {
            text = value
            textSize = 34f
            setTextColor(Color.rgb(20, 35, 58))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }

    private fun card() =
        LinearLayout(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = 22f
                setColor(Color.rgb(232, 240, 252))
                setStroke(2, Color.rgb(205, 220, 240))
            }
        }

    private fun margin(left: Int, top: Int, right: Int, bottom: Int) =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            setMargins(left, top, right, bottom)
        }

    private fun cosine(first: FloatArray, second: FloatArray): Double {
        var dot = 0.0
        var left = 0.0
        var right = 0.0
        for (index in first.indices) {
            dot += first[index] * second[index]
            left += first[index] * first[index]
            right += second[index] * second[index]
        }
        return dot / (sqrt(left) * sqrt(right))
    }
}
