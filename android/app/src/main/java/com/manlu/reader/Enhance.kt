package com.manlu.reader

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.sqrt

/** 传给 GPU 着色器的一组增强参数 */
data class GlParams(
    val scale: Float,
    val strength: Float,
    val denoise: Float,
    val sharpen: Float,
    val gamma: Float,
    val bleach: Float,
)

/**
 * Anime4K 风格的 GPU 多遍增强（设备本地 OpenGL ES 2.0，不联网、不落盘）。
 *
 * 流程：梯度计算 → 两遍梯度引导的线条 push + 平坦区降噪 → 2× 细线重建放大 + 反锐化。
 * 相比单遍滤镜，线条会更细更实、色块更干净，放大后锯齿明显更少。
 *
 * EGL context 只能在其创建线程使用，因此所有请求都投递到单一 worker 线程；
 * 任何一步失败（无 GPU / 驱动不支持 / 显存不足）都会自动退回 CPU 版本。
 */
object GpuEnhancer {

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "gl-enhance").apply { isDaemon = true }
    }

    @Volatile
    private var broken = false
    private var ready = false

    private var display: EGLDisplay? = null
    private var context: EGLContext? = null
    private var surface: EGLSurface? = null
    private var quad: java.nio.FloatBuffer? = null
    private val programs = HashMap<String, Int>()

    private class Target(val tex: Int, val fbo: Int, val w: Int, val h: Int)

    fun process(src: Bitmap, p: GlParams): Bitmap {
        if (broken || src.width < 8 || src.height < 8) return CpuEnhance.process(src, p)
        return try {
            worker.submit(Callable<Bitmap> {
                if (!ready && !init()) {
                    broken = true
                    return@Callable CpuEnhance.process(src, p)
                }
                try {
                    render(src, p) ?: CpuEnhance.process(src, p)
                } catch (_: Throwable) {
                    CpuEnhance.process(src, p)
                }
            }).get()
        } catch (_: Throwable) {
            CpuEnhance.process(src, p)
        }
    }

    // ---------- EGL / GLES 初始化 ----------

    private fun init(): Boolean = try {
        val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (dpy == null || dpy == EGL14.EGL_NO_DISPLAY) false
        else {
            val ver = IntArray(2)
            if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) false
            else {
                val attrs = intArrayOf(
                    EGL14.EGL_RENDERABLE_TYPE, 0x0004,   // EGL_OPENGL_ES2_BIT
                    EGL14.EGL_SURFACE_TYPE, 0x0001,     // EGL_PBUFFER_BIT
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_NONE,
                )
                val configs = arrayOfNulls<EGLConfig>(1)
                val count = IntArray(1)
                if (!EGL14.eglChooseConfig(dpy, attrs, 0, configs, 0, 1, count, 0) || count[0] < 1) false
                else {
                    val cfg = configs[0]!!
                    val ctxAttrs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
                    val ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, ctxAttrs, 0)
                    val surfAttrs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
                    val surf = EGL14.eglCreatePbufferSurface(dpy, cfg, surfAttrs, 0)
                    if (ctx == EGL14.EGL_NO_CONTEXT || surf == EGL14.EGL_NO_SURFACE ||
                        !EGL14.eglMakeCurrent(dpy, surf, surf, ctx)
                    ) false
                    else {
                        val g = buildProgram(FRAG_GRAD)
                        val push = buildProgram(FRAG_PUSH)
                        val fin = buildProgram(FRAG_FINAL)
                        if (g == 0 || push == 0 || fin == 0) false
                        else {
                            programs["grad"] = g
                            programs["push"] = push
                            programs["final"] = fin
                            val verts = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
                            val fb = ByteBuffer.allocateDirect(verts.size * 4)
                                .order(ByteOrder.nativeOrder()).asFloatBuffer()
                            fb.put(verts); fb.position(0)
                            quad = fb
                            display = dpy; context = ctx; surface = surf
                            ready = true
                            true
                        }
                    }
                }
            }
        }
    } catch (_: Throwable) {
        false
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        if (s == 0) return 0
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            GLES20.glDeleteShader(s)
            return 0
        }
        return s
    }

    private fun buildProgram(frag: String): Int {
        val vs = compile(GLES20.GL_VERTEX_SHADER, VERT)
        if (vs == 0) return 0
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, frag)
        if (fs == 0) {
            GLES20.glDeleteShader(vs)
            return 0
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs)
        GLES20.glAttachShader(p, fs)
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (ok[0] == 0) {
            GLES20.glDeleteProgram(p)
            return 0
        }
        return p
    }

    // ---------- FBO 小工具 ----------

    private fun makeTarget(w: Int, h: Int): Target? {
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
        )
        val fbo = IntArray(1)
        GLES20.glGenFramebuffers(1, fbo, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, tex[0], 0,
        )
        if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glDeleteFramebuffers(1, fbo, 0)
            GLES20.glDeleteTextures(1, tex, 0)
            return null
        }
        return Target(tex[0], fbo[0], w, h)
    }

    private fun makeSourceTexture(bmp: Bitmap): Int {
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        return tex[0]
    }

    private fun bindTex(unit: Int, tex: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
    }

    private fun drawTo(t: Target, prog: Int, setup: (Int) -> Unit) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, t.fbo)
        GLES20.glViewport(0, 0, t.w, t.h)
        GLES20.glUseProgram(prog)
        setup(prog)
        val aPos = GLES20.glGetAttribLocation(prog, "aPos")
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad!!)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
    }

    private fun u1(prog: Int, name: String, v: Float) =
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, name), v)

    private fun u2(prog: Int, name: String, a: Float, b: Float) =
        GLES20.glUniform2f(GLES20.glGetUniformLocation(prog, name), a, b)

    // ---------- 多遍渲染 ----------

    private fun render(src: Bitmap, p: GlParams): Bitmap? {
        // 超大纹理在部分 GPU 上会失败，先限制输入边长
        val input = if (maxOf(src.width, src.height) > 2048) {
            val k = 2048f / maxOf(src.width, src.height)
            Bitmap.createScaledBitmap(
                src,
                (src.width * k).toInt().coerceAtLeast(1),
                (src.height * k).toInt().coerceAtLeast(1),
                true,
            )
        } else src
        val iw = input.width
        val ih = input.height

        // 输出上限：避免高倍率档在长条漫画上产生几十 MB 的位图。
        // 3×/4× 档在大页上会被等比压低到上限内（内存保护），小页可达满倍率。
        var s = p.scale
        var ow = (iw * s).toInt().coerceAtLeast(1)
        var oh = (ih * s).toInt().coerceAtLeast(1)
        val maxEdge = 3000f
        if (ow > maxEdge || oh > maxEdge) {
            s *= minOf(maxEdge / ow.toFloat(), maxEdge / oh.toFloat())
            ow = (iw * s).toInt().coerceAtLeast(1)
            oh = (ih * s).toInt().coerceAtLeast(1)
        }
        if (ow.toLong() * oh > 7_000_000L) {
            s *= sqrt(7_000_000f / (ow.toFloat() * oh.toFloat()))
            ow = (iw * s).toInt().coerceAtLeast(1)
            oh = (ih * s).toInt().coerceAtLeast(1)
        }

        val targets = mutableListOf<Target>()
        var srcTex = 0
        return try {
            srcTex = makeSourceTexture(input)
            val grad = makeTarget(iw, ih) ?: return null
            targets.add(grad)
            val ping = makeTarget(iw, ih) ?: return null
            targets.add(ping)
            val pong = makeTarget(iw, ih) ?: return null
            targets.add(pong)
            val out = makeTarget(ow, oh) ?: return null
            targets.add(out)

            // 1) Sobel 亮度梯度 + 归一化方向
            drawTo(grad, programs["grad"]!!) { prog ->
                bindTex(0, srcTex)
                GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0)
                u2(prog, "uTexel", 1f / iw, 1f / ih)
            }

            // 2/3) 两遍线条 push：沿梯度方向把颜色推向邻域极值
            drawTo(ping, programs["push"]!!) { prog ->
                bindTex(0, srcTex)
                bindTex(1, grad.tex)
                GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0)
                GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uGrad"), 1)
                u2(prog, "uTexel", 1f / iw, 1f / ih)
                u1(prog, "uStrength", p.strength)
                u1(prog, "uDenoise", p.denoise)
            }
            drawTo(pong, programs["push"]!!) { prog ->
                bindTex(0, ping.tex)
                bindTex(1, grad.tex)
                GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0)
                GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uGrad"), 1)
                u2(prog, "uTexel", 1f / iw, 1f / ih)
                u1(prog, "uStrength", p.strength * 0.65f)
                u1(prog, "uDenoise", p.denoise * 0.5f)
            }

            // 4) 2× 细线重建 + 反锐化 + 伽马 / 漂白
            drawTo(out, programs["final"]!!) { prog ->
                bindTex(0, pong.tex)
                bindTex(1, grad.tex)
                GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0)
                GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uGrad"), 1)
                u2(prog, "uTexel", 1f / iw, 1f / ih)
                u1(prog, "uSharpen", p.sharpen)
                u1(prog, "uGamma", p.gamma)
                u1(prog, "uBleach", p.bleach)
            }

            val buf = ByteBuffer.allocateDirect(ow * oh * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, ow, oh, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
            buf.rewind()
            val raw = IntArray(ow * oh)
            buf.asIntBuffer().get(raw)
            // RGBA(小端) → ARGB。所有 pass 用同一套非翻转坐标，读回时无需再上下翻转。
            fun argb(c: Int): Int =
                (c and 0xFF00FF00.toInt()) or
                    ((c shl 16) and 0x00FF0000) or
                    ((c shr 16) and 0x000000FF)
            for (i in raw.indices) raw[i] = argb(raw[i])
            Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888).apply {
                setPixels(raw, 0, ow, 0, 0, ow, oh)
            }
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            targets.forEach {
                GLES20.glDeleteFramebuffers(1, intArrayOf(it.fbo), 0)
                GLES20.glDeleteTextures(1, intArrayOf(it.tex), 0)
            }
            if (srcTex != 0) GLES20.glDeleteTextures(1, intArrayOf(srcTex), 0)
            if (input !== src) input.recycle()
        }
    }

    /**
     * 所有 pass 统一用「不翻转 Y」的纹理坐标，中间 FBO 纹理彼此对齐；
     * 读回时保持原顺序即为正确方向（见 render() 里的说明）。
     */
    private const val VERT = """
        attribute vec2 aPos;
        varying vec2 vTex;
        void main() {
            vTex = aPos * 0.5 + 0.5;
            gl_Position = vec4(aPos, 0.0, 1.0);
        }
    """

    /** 第一遍：亮度梯度，RG 存归一化方向、B 存梯度幅值 */
    private const val FRAG_GRAD = """
        precision highp float;
        varying vec2 vTex;
        uniform sampler2D uTex;
        uniform vec2 uTexel;
        float l(vec2 p) { return dot(texture2D(uTex, p).rgb, vec3(0.299, 0.587, 0.114)); }
        void main() {
            float nw = l(vTex + vec2(-uTexel.x, -uTexel.y));
            float n  = l(vTex + vec2( 0.0,     -uTexel.y));
            float ne = l(vTex + vec2( uTexel.x, -uTexel.y));
            float w  = l(vTex + vec2(-uTexel.x,  0.0));
            float e  = l(vTex + vec2( uTexel.x,  0.0));
            float sw = l(vTex + vec2(-uTexel.x,  uTexel.y));
            float s  = l(vTex + vec2( 0.0,       uTexel.y));
            float se = l(vTex + vec2( uTexel.x,  uTexel.y));
            float gx = (ne + 2.0 * e + se) - (nw + 2.0 * w + sw);
            float gy = (sw + 2.0 * s + se) - (nw + 2.0 * n + ne);
            float len = length(vec2(gx, gy));
            // 不用 normalize + 三元表达式，部分老旧 GLES2 驱动对向量 ?: 支持不一致
            vec2 dir = vec2(gx, gy) / max(len, 0.0001);
            gl_FragColor = vec4(dir * 0.5 + 0.5, clamp(len * 1.35, 0.0, 1.0), 1.0);
        }
    """

    /** 第二/三遍：Anime4K push —— 沿梯度把颜色推向明暗极值，让线条更细更实 */
    private const val FRAG_PUSH = """
        precision highp float;
        varying vec2 vTex;
        uniform sampler2D uTex;
        uniform sampler2D uGrad;
        uniform vec2 uTexel;
        uniform float uStrength;
        uniform float uDenoise;
        float lum(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }
        void main() {
            vec3 c = texture2D(uTex, vTex).rgb;
            vec4 g = texture2D(uGrad, vTex);
            vec2 dir = (g.xy - 0.5) * 2.0;
            float mag = g.z;
            float amt = clamp(uStrength * mag, 0.0, 1.0);
            vec2 d = dir * uTexel * amt;
            vec3 p = texture2D(uTex, vTex + d).rgb;
            vec3 m = texture2D(uTex, vTex - d).rgb;
            vec3 lightest = max(c, max(p, m));
            vec3 darkest  = min(c, min(p, m));
            float avg = lum((c + p + m) / 3.0);
            vec3 target = mix(darkest, lightest, step(avg, lum(c)));
            vec3 pushed = mix(c, target, clamp(amt * 0.9, 0.0, 0.92));
            vec3 n = texture2D(uTex, vTex + vec2(0.0, -uTexel.y)).rgb;
            vec3 s = texture2D(uTex, vTex + vec2(0.0,  uTexel.y)).rgb;
            vec3 w = texture2D(uTex, vTex + vec2(-uTexel.x, 0.0)).rgb;
            vec3 e = texture2D(uTex, vTex + vec2( uTexel.x, 0.0)).rgb;
            vec3 blur = (c * 2.0 + n + s + w + e) / 6.0;
            vec3 col = mix(pushed, blur, uDenoise * (1.0 - mag));
            gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
        }
    """

    /** 最后一遍：梯度引导的 2× 细线重建 + 反锐化 + 伽马 / 漂白 */
    private const val FRAG_FINAL = """
        precision highp float;
        varying vec2 vTex;
        uniform sampler2D uTex;
        uniform sampler2D uGrad;
        uniform vec2 uTexel;
        uniform float uSharpen;
        uniform float uGamma;
        uniform float uBleach;
        float lum(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }
        void main() {
            vec4 g = texture2D(uGrad, vTex);
            vec2 dir = (g.xy - 0.5) * 2.0;
            float mag = g.z;
            vec3 c = texture2D(uTex, vTex).rgb;
            vec3 a = texture2D(uTex, vTex + dir * uTexel * 0.6).rgb;
            vec3 b = texture2D(uTex, vTex - dir * uTexel * 0.6).rgb;
            vec3 dark  = min(c, min(a, b));
            vec3 light = max(c, max(a, b));
            float avg = (lum(a) + lum(b)) * 0.5;
            vec3 target = mix(dark, light, step(avg, lum(c)));
            vec3 base = mix(c, target, clamp(mag * 0.5, 0.0, 0.62));
            vec3 n = texture2D(uTex, vTex + vec2(0.0, -uTexel.y)).rgb;
            vec3 s = texture2D(uTex, vTex + vec2(0.0,  uTexel.y)).rgb;
            vec3 w = texture2D(uTex, vTex + vec2(-uTexel.x, 0.0)).rgb;
            vec3 e = texture2D(uTex, vTex + vec2( uTexel.x, 0.0)).rgb;
            vec3 blur = (c * 2.0 + n + s + w + e) / 6.0;
            vec3 col = base + (base - blur) * uSharpen;
            col = pow(clamp(col, 0.0, 1.0), vec3(1.0 / max(uGamma, 0.35)));
            if (uBleach > 0.001) {
                float l = lum(col);
                float t = smoothstep(0.60, 0.90, l);
                col = mix(col, vec3(1.0), t * uBleach);
                col *= 1.0 - (1.0 - t) * uBleach * 0.06;
            }
            gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
        }
    """
}

/** 自动切除白边：缩略图上按行列统计近白像素比例，最多裁掉每边 12% */
object AutoCrop {
    fun crop(src: Bitmap): Bitmap {
        if (src.width < 40 || src.height < 40) return src
        val sw = 180
        val sh = (src.height * sw.toFloat() / src.width).toInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(src, sw, sh, true)
        val px = IntArray(sw * sh)
        small.getPixels(px, 0, sw, 0, 0, sw, sh)

        fun nearWhite(c: Int): Boolean {
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            return r > 236 && g > 236 && b > 236
        }

        fun whiteRow(y: Int): Boolean {
            var n = 0
            val off = y * sw
            for (x in 0 until sw) if (nearWhite(px[off + x])) n++
            return n >= sw * 0.965
        }

        fun whiteCol(x: Int): Boolean {
            var n = 0
            for (y in 0 until sh) if (nearWhite(px[y * sw + x])) n++
            return n >= sh * 0.965
        }

        val maxTop = (sh * 0.12f).toInt()
        val maxSide = (sw * 0.12f).toInt()
        var top = 0
        while (top < maxTop && whiteRow(top)) top++
        var bottom = 0
        while (bottom < maxTop && whiteRow(sh - 1 - bottom)) bottom++
        var left = 0
        while (left < maxSide && whiteCol(left)) left++
        var right = 0
        while (right < maxSide && whiteCol(sw - 1 - right)) right++
        small.recycle()
        if (top + bottom + left + right == 0) return src

        val x = (left * src.width / sw).coerceAtLeast(0)
        val y = (top * src.height / sh).coerceAtLeast(0)
        val w = (src.width - (left + right) * src.width / sw).coerceIn(1, src.width - x)
        val h = (src.height - (top + bottom) * src.height / sh).coerceIn(1, src.height - y)
        return runCatching { Bitmap.createBitmap(src, x, y, w, h) }.getOrDefault(src)
    }
}

/** 无 GPU 环境（或显存不足）时的等价 CPU 兜底，保证功能不消失 */
object CpuEnhance {
    fun process(src: Bitmap, p: GlParams): Bitmap {
        var ow = (src.width * p.scale).toInt().coerceAtLeast(1)
        var oh = (src.height * p.scale).toInt().coerceAtLeast(1)
        // scale == 1（仅伽马 / 漂白）必须保持原始像素：缩小后再被 ensureResolution
        // 拉回去会明显发糊。放大档才做像素上限保护，避免逐像素循环卡住。
        if (p.scale > 1f && ow.toLong() * oh > 1_800_000L) {
            // 收缩下限是 1/scale：输出绝不能小于原图像素，
            // 否则 ensureResolution() 只能把结果再双线性放大回去，画面会明显发糊。
            val k = max(sqrt(1_800_000f / (ow.toFloat() * oh.toFloat())), 1f / p.scale)
            ow = (ow.toFloat() * k).toInt().coerceAtLeast(src.width)
            oh = (oh.toFloat() * k).toInt().coerceAtLeast(src.height)
        }
        val out = Bitmap.createScaledBitmap(src, ow, oh, true)
        if (p.strength <= 0f && p.sharpen <= 0f && p.gamma == 1f && p.bleach <= 0f) return out

        val px = IntArray(ow * oh)
        out.getPixels(px, 0, ow, 0, 0, ow, oh)
        val orig = px.copyOf()
        val sharpen = (p.sharpen + p.strength * 0.35f).coerceAtMost(0.8f)
        val invGamma = 1f / p.gamma.coerceAtLeast(0.35f)
        for (y in 1 until oh - 1) {
            for (x in 1 until ow - 1) {
                val i = y * ow + x
                val c = orig[i]
                val n = orig[i - ow]
                val s = orig[i + ow]
                val w = orig[i - 1]
                val e = orig[i + 1]
                var r = ((c shr 16) and 0xFF).toFloat()
                var g = ((c shr 8) and 0xFF).toFloat()
                var b = (c and 0xFF).toFloat()
                val br = (((n shr 16) and 0xFF) + ((s shr 16) and 0xFF) +
                    ((w shr 16) and 0xFF) + ((e shr 16) and 0xFF)) / 4f
                val bg = (((n shr 8) and 0xFF) + ((s shr 8) and 0xFF) +
                    ((w shr 8) and 0xFF) + ((e shr 8) and 0xFF)) / 4f
                val bb = ((n and 0xFF) + (s and 0xFF) + (w and 0xFF) + (e and 0xFF)) / 4f
                r += (r - br) * sharpen
                g += (g - bg) * sharpen
                b += (b - bb) * sharpen
                r = 255f * Math.pow((r.coerceIn(0f, 255f) / 255f).toDouble(), invGamma.toDouble()).toFloat()
                g = 255f * Math.pow((g.coerceIn(0f, 255f) / 255f).toDouble(), invGamma.toDouble()).toFloat()
                b = 255f * Math.pow((b.coerceIn(0f, 255f) / 255f).toDouble(), invGamma.toDouble()).toFloat()
                if (p.bleach > 0f) {
                    val l = 0.299f * r + 0.587f * g + 0.114f * b
                    val t = ((l - 153f) / 77f).coerceIn(0f, 1f) * p.bleach
                    r += (255f - r) * t
                    g += (255f - g) * t
                    b += (255f - b) * t
                }
                px[i] = (0xFF shl 24) or
                    (r.coerceIn(0f, 255f).toInt() shl 16) or
                    (g.coerceIn(0f, 255f).toInt() shl 8) or
                    b.coerceIn(0f, 255f).toInt()
            }
        }
        out.setPixels(px, 0, ow, 0, 0, ow, oh)
        return out
    }
}

/**
 * 单页处理的统一入口。
 * prepare() 只做切白边，结果可以立刻显示；enhance() 才是耗时的 GPU / AI 部分，
 * 由 EnhanceRenderer 放到后台，完成后再替换画面（异步渐进渲染）。
 */
object ImageProcessor {

    fun prepare(src: Bitmap, opts: EnhanceOptions): Bitmap =
        if (opts.autoCrop) AutoCrop.crop(src) else src

    /** 输入必须是 prepare() 的结果 */
    fun enhance(prepared: Bitmap, opts: EnhanceOptions): Bitmap {
        val need = opts.mode != EnhanceModes.OFF || opts.adjust != ImageAdjust.OFF
        if (!need) return prepared

        if (opts.mode == EnhanceModes.WAIFU2X || opts.mode == EnhanceModes.LIGHT) {
            // 两个 AI 档共用同一条 ONNX 推理管线，只是模型注册表不同：
            // Waifu2x 档走官方权重，轻量 AI 档走紧凑模型（快，最高 4×）。
            // 预览页用高分辨率档：推理输入不再被压到 640px，右半边才不会比左半边原图还糊
            val up = Waifu2x.upscale(prepared, opts.waifuPreset, opts.preview)
            if (up != null) {
                val aligned = ensureResolution(prepared, up)
                return if (opts.adjust != ImageAdjust.OFF) adjust(aligned, opts.adjust) else aligned
            }
            // 模型不可用时退回 Anime4K，不让用户看到「什么都没发生」
            return ensureResolution(
                prepared,
                GpuEnhancer.process(prepared, animeParams(opts.adjust, opts.animePreset))
            )
        }

        if (opts.mode == EnhanceModes.ANIME4K) {
            return ensureResolution(
                prepared,
                GpuEnhancer.process(prepared, animeParams(opts.adjust, opts.animePreset))
            )
        }

        // 仅伽马 / 漂白
        return adjust(prepared, opts.adjust)
    }

    /**
     * 分辨率对齐：任何一档增强的输出都不允许低于原图像素。
     * 否则 Before/After 里右半边会被放大显示，看起来反而比原图更糊。
     */
    private fun ensureResolution(base: Bitmap, out: Bitmap): Bitmap {
        if (out.width >= base.width && out.height >= base.height) return out
        val k = max(
            base.width.toFloat() / out.width.coerceAtLeast(1),
            base.height.toFloat() / out.height.coerceAtLeast(1)
        )
        val w = (out.width * k).toInt().coerceAtLeast(base.width)
        val h = (out.height * k).toInt().coerceAtLeast(base.height)
        return Bitmap.createScaledBitmap(out, w, h, true).also { scaled ->
            if (scaled !== out) out.recycle()
        }
    }

    private fun animeParams(adjust: String, preset: String) = GlParams(
        scale = Anime4kPresets.scale(preset),
        strength = Anime4kPresets.strength(preset),
        denoise = Anime4kPresets.denoise(preset),
        sharpen = Anime4kPresets.sharpen(preset),
        gamma = ImageAdjust.gamma(adjust),
        bleach = ImageAdjust.bleach(adjust),
    )

    private fun adjust(src: Bitmap, key: String): Bitmap = CpuEnhance.process(
        src,
        GlParams(
            scale = 1f,
            strength = 0f,
            denoise = 0f,
            sharpen = 0f,
            gamma = ImageAdjust.gamma(key),
            bleach = ImageAdjust.bleach(key),
        ),
    )

    /** 兼容旧调用 */
    fun process(src: Bitmap, opts: EnhanceOptions): Bitmap =
        enhance(prepare(src, opts), opts)
}

data class EnhanceOptions(
    val mode: String,
    val autoCrop: Boolean,
    val adjust: String,
    /** 当前模型下选中的官方预设 / 强度档；参与渲染缓存 key，切换预设不会串味 */
    val waifuPreset: String = SrModels.default,
    val animePreset: String = Anime4kPresets.default,
    /** 预览页使用高分辨率推理；阅读器保持快速档，避免翻页时排队太久 */
    val preview: Boolean = false,
) {
    fun preset(): String = when (mode) {
        EnhanceModes.WAIFU2X, EnhanceModes.LIGHT -> waifuPreset
        EnhanceModes.ANIME4K -> animePreset
        else -> "off"
    }
}
