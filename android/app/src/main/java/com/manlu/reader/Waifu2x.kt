package com.manlu.reader

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * AI 超分推理引擎：跑 SrModels 注册表里的全部 ONNX 模型（随 APK 打包，纯离线）。
 *
 * - 模型按 SrModels 的 key 按需加载；最多同时保留 2 个会话，切换模型时
 *   淘汰最久未用的那个，避免所有模型全部常驻内存。
 * - 张量名从会话动态读取（waifu2x 导出为 input，其它模型可能是 x 等），
 *   模型只需满足「卷积网络、输入动态宽高、输出 = scale × 输入」的约定。
 * - 整页直接推理太慢，这里按 192px 分块 + 12px 重叠推理，只把「块芯」写回结果，
 *   既控制单次内存峰值，也不会在块边界出现接缝。
 * - 推理失败（设备缺少对应 ABI / 模型加载异常）时返回 null，
 *   由 ImageProcessor 退回 Anime4K，界面始终保持可用。
 */
object Waifu2x {

    private const val TILE = 192
    private const val PAD = 12
    /**
     * 输出边长预算。输入上限 = 预算 ÷ 模型倍率：
     * 2× 模型输入最多 1280px（与旧版行为一致），4× 模型输入最多 640px，
     * 保证不同倍率模型的输出尺寸与内存占用在同一量级。
     * 输入不低于原图的一半，输出就必定 ≥ 原图，不会被 ensureResolution() 拉伸。
     */
    private const val MAX_OUTPUT_EDGE = 2560

    /** 常驻会话上限：每个约 2MB 权重 + 运行时缓冲 */
    private const val MAX_SESSIONS = 2

    @Volatile
    private var appCtx: Context? = null

    @Volatile
    var lastError: String? = null
        private set

    private val lock = Any()
    private val sessions = LinkedHashMap<String, OrtSession>()
    private val failed = HashSet<String>()

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    private fun session(preset: String): OrtSession? {
        val key = SrModels.normalize(preset)
        synchronized(lock) {
            sessions[key]?.let {
                // 访问过的移到队尾，淘汰时才是真正「最久未用」
                sessions.remove(key)
                sessions[key] = it
                return it
            }
            if (key in failed) return null
            val ctx = appCtx ?: return null
            return try {
                val bytes = ctx.assets.open(SrModels.asset(key)).use { it.readBytes() }
                val opts = OrtSession.SessionOptions()
                opts.setIntraOpNumThreads(min(4, max(2, Runtime.getRuntime().availableProcessors())))
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                val env: OrtEnvironment = OrtEnvironment.getEnvironment()
                val s = env.createSession(bytes, opts)
                runCatching { opts.close() }
                while (sessions.size >= MAX_SESSIONS) {
                    val oldest = sessions.keys.firstOrNull() ?: break
                    runCatching { sessions.remove(oldest)?.close() }
                }
                sessions[key] = s
                s
            } catch (t: Throwable) {
                lastError = t.message
                failed.add(key)
                null
            }
        }
    }

    /** 把一页漫画按指定模型超分到对应倍率；src 不会被修改或回收 */
    fun upscale(src: Bitmap, preset: String, highQuality: Boolean = false): Bitmap? {
        val s = session(preset) ?: return null
        if (src.width < 8 || src.height < 8) return null
        return try {
            upscaleInternal(s, src, preset)
        } catch (t: Throwable) {
            lastError = t.message
            null
        }
    }

    /** 当前模型的 ONNX 是否可用（用于界面提示） */
    fun available(preset: String = SrModels.default): Boolean = session(preset) != null

    private fun upscaleInternal(s: OrtSession, src: Bitmap, preset: String): Bitmap {
        val scale = SrModels.scale(preset)
        val maxEdge = MAX_OUTPUT_EDGE / scale
        val k = min(1f, maxEdge.toFloat() / max(src.width, src.height))
            .coerceAtLeast(0.5f)
        val inW = (src.width * k).toInt().coerceAtLeast(8)
        val inH = (src.height * k).toInt().coerceAtLeast(8)
        val scaled = if (inW != src.width || inH != src.height) {
            Bitmap.createScaledBitmap(src, inW, inH, true)
        } else src
        val px = IntArray(inW * inH)
        scaled.getPixels(px, 0, inW, 0, 0, inW, inH)

        val outW = inW * scale
        val outH = inH * scale
        val result = IntArray(outW * outH)
        val env = OrtEnvironment.getEnvironment()
        // 张量名从会话动态读取：waifu2x 导出叫 input，社区模型可能是 x / data
        val inputName = s.inputNames.firstOrNull() ?: "input"

        val cols = ceil(inW.toFloat() / TILE).toInt()
        val rows = ceil(inH.toFloat() / TILE).toInt()

        for (ty in 0 until rows) {
            for (tx in 0 until cols) {
                val cx0 = tx * TILE
                val cy0 = ty * TILE
                val cx1 = min(inW, cx0 + TILE)
                val cy1 = min(inH, cy0 + TILE)
                val x0 = max(0, cx0 - PAD)
                val y0 = max(0, cy0 - PAD)
                val x1 = min(inW, cx1 + PAD)
                val y1 = min(inH, cy1 + PAD)
                val tw = x1 - x0
                val th = y1 - y0
                if (tw < 8 || th < 8) continue

                // NCHW：通道优先，值域 0..1
                val floats = FloatArray(3 * th * tw)
                val plane = th * tw
                for (y in y0 until y1) {
                    var i = y * inW + x0
                    for (x in x0 until x1) {
                        val c = px[i++]
                        val off = (y - y0) * tw + (x - x0)
                        floats[off] = ((c shr 16) and 0xFF) / 255f
                        floats[plane + off] = ((c shr 8) and 0xFF) / 255f
                        floats[plane * 2 + off] = (c and 0xFF) / 255f
                    }
                }
                val direct = ByteBuffer.allocateDirect(floats.size * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer()
                direct.put(floats)
                direct.position(0)

                val input = OnnxTensor.createTensor(
                    env, direct, longArrayOf(1, 3, th.toLong(), tw.toLong())
                )
                val out: FloatBuffer? = try {
                    val outputs = s.run(mapOf(inputName to input))
                    try {
                        val tensor = outputs.get(0) as? OnnxTensor
                        val fb = tensor?.floatBuffer
                        if (tensor == null || fb == null) {
                            null
                        } else {
                            // 结果缓冲区属于 outputs，必须先复制出来再关闭
                            val copy = FloatArray(fb.remaining())
                            fb.get(copy)
                            FloatBuffer.wrap(copy)
                        }
                    } finally {
                        outputs.close()
                    }
                } finally {
                    input.close()
                }
                val fb = out ?: continue
                val tileOutW = tw * scale
                val tileOutH = th * scale
                val tilePlane = tileOutW * tileOutH

                for (y in cy0 until cy1) {
                    for (x in cx0 until cx1) {
                        for (dy in 0 until scale) {
                            for (dx in 0 until scale) {
                                val o = (scale * (y - y0) + dy) * tileOutW +
                                    (scale * (x - x0) + dx)
                                val r = clamp255(fb.get(o))
                                val g = clamp255(fb.get(tilePlane + o))
                                val b = clamp255(fb.get(tilePlane * 2 + o))
                                val dest = (scale * y + dy) * outW + (scale * x + dx)
                                result[dest] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                            }
                        }
                    }
                }
            }
        }

        if (scaled !== src) scaled.recycle()
        return Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888).apply {
            setPixels(result, 0, outW, 0, 0, outW, outH)
        }
    }

    private fun clamp255(v: Float): Int = (v * 255f).toInt().coerceIn(0, 255)
}
