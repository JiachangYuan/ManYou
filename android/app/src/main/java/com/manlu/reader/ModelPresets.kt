package com.manlu.reader

/**
 * 最近一次阅读到的页。画质增强页用它重新打开书、取真实漫画页做 Before/After 对比，
 * 而不是显示一张固定的示例图。uri 对远端书就是 http(s) 地址。
 */
data class SampleBook(
    val uri: String,
    val name: String,
    val size: Long,
    val type: String,
    val user: String,
    val pass: String,
    val page: Int,
    /** OPDS 页流模板（Komga / OPDS-PSE）；有值时预览也走逐页流式，不整包下载 */
    val pseUrl: String = "",
    val pseCount: Int = 0,
) {
    val isRemote: Boolean
        get() = uri.startsWith("http://", true) || uri.startsWith("https://", true)
}

/**
 * AI 超分模型的统一注册表。
 *
 * 以后要新增模型只需要两步：
 *   1. 把 ONNX 权重文件放进 assets（卷积网络、输入动态宽高、输出 = scale × 输入）；
 *   2. 在 MODELS 里加一条 SrModel —— 预设列表、偏好存储、推理引擎、状态文案全部自动生效。
 *
 * waifu2x 官方模型的 key 与旧版本完全一致，老用户的偏好平滑迁移，不需要任何转换。
 */
data class SrModel(
    val key: String,
    /** 预设选择列表里显示的完整名称 */
    val label: String,
    /** 阅读器 / 预览页状态行里的短名 */
    val short: String,
    /** 预设下方的一句说明 */
    val desc: String,
    /** assets 目录里的 ONNX 文件名 */
    val asset: String,
    /** 模型输出倍率：输出宽高 = 输入 × scale */
    val scale: Int,
)

object SrModels {

    // ---------- waifu2x 官方（nagadomi / upconv_7，MIT；key 沿用旧版本） ----------

    const val ANIME_PLAIN = "anime_plain"
    const val ANIME_N0 = "anime_n0"
    const val ANIME_N1 = "anime_n1"
    const val ANIME_N2 = "anime_n2"
    const val ANIME_N3 = "anime_n3"
    const val PHOTO_PLAIN = "photo_plain"
    const val PHOTO_N0 = "photo_n0"
    const val PHOTO_N1 = "photo_n1"
    const val PHOTO_N2 = "photo_n2"
    const val PHOTO_N3 = "photo_n3"

    // ---------- 轻快档补充（SRVGGNetCompact / SRVGG 架构，几 MB 级） ----------

    /** Real-ESRGAN 官方动漫视频模型：线条锐利，一个权重覆盖 4×，速度快 */
    const val REALESR_V3 = "realesr_v3_4x"
    /** Phips 动漫紧凑模型：干净源图的 2×，比 waifu2x 快好几倍 */
    const val COMPACT_HFA2K = "anime_compact_2x"
    /** Phips 动漫紧凑模型（Parimg）：插画/上色页 2×，抗压缩噪点 */
    const val COMPACT_PARIMG = "anime_parimg_2x"

    val MODELS: List<SrModel> = listOf(
        // waifu2x 官方：按「风格 × 降噪等级」
        SrModel(
            ANIME_PLAIN, "Waifu2x 漫画 · 2× 不降噪", "W2x 漫画 2×",
            "官方漫画模型，只放大不去噪。适合干净的原图，细线保留最完整。",
            "w2x_anime_plain.onnx", 2,
        ),
        SrModel(
            ANIME_N0, "Waifu2x 漫画 · 2× 降噪 0", "W2x 漫画 2× 降0",
            "官方漫画模型，最轻降噪，几乎只压掉压缩噪点。",
            "w2x_anime_n0.onnx", 2,
        ),
        SrModel(
            ANIME_N1, "Waifu2x 漫画 · 2× 降噪 1", "W2x 漫画 2× 降1",
            "官方漫画模型，轻度降噪，日常扫描件推荐。",
            "w2x_anime_n1.onnx", 2,
        ),
        SrModel(
            ANIME_N2, "Waifu2x 漫画 · 2× 降噪 2", "W2x 漫画 2× 降2",
            "官方漫画模型，中度降噪，适合网点杂色明显的老漫画。",
            "w2x_anime_n2.onnx", 2,
        ),
        SrModel(
            ANIME_N3, "Waifu2x 漫画 · 2× 降噪 3", "W2x 漫画 2× 降3",
            "官方漫画模型，最强降噪；噪点很重时用，可能抹掉细线。",
            "w2x_anime_n3.onnx", 2,
        ),
        SrModel(
            PHOTO_PLAIN, "Waifu2x 照片 · 2× 不降噪", "W2x 照片 2×",
            "官方照片模型，只放大不去噪，适合干净的照片素材。",
            "w2x_photo_plain.onnx", 2,
        ),
        SrModel(
            PHOTO_N0, "Waifu2x 照片 · 2× 降噪 0", "W2x 照片 2× 降0",
            "官方照片模型，最轻降噪。",
            "w2x_photo_n0.onnx", 2,
        ),
        SrModel(
            PHOTO_N1, "Waifu2x 照片 · 2× 降噪 1", "W2x 照片 2× 降1",
            "官方照片模型，轻度降噪。",
            "w2x_photo_n1.onnx", 2,
        ),
        SrModel(
            PHOTO_N2, "Waifu2x 照片 · 2× 降噪 2", "W2x 照片 2× 降2",
            "官方照片模型，中度降噪。",
            "w2x_photo_n2.onnx", 2,
        ),
        SrModel(
            PHOTO_N3, "Waifu2x 照片 · 2× 降噪 3", "W2x 照片 2× 降3",
            "官方照片模型，最强降噪，可能抹掉细节。",
            "w2x_photo_n3.onnx", 2,
        ),
        // 轻快档
        SrModel(
            REALESR_V3, "RealESR-AnimeVideoV3 · 4×（官方轻量）", "RESR V3 4×",
            "Real-ESRGAN 官方动漫轻量模型（BSD-3），线条锐利、速度快，一个权重直接 4× 放大。",
            "realesr_animevideov3_x4.onnx", 4,
        ),
        SrModel(
            COMPACT_HFA2K, "Anime Compact · 2×（干净源图）", "Compact 2×",
            "轻量动漫紧凑网络（CC BY 4.0），2× 放大速度比 waifu2x 快数倍，适合本来就比较干净的源图。",
            "anime_compact_2x.onnx", 2,
        ),
        SrModel(
            COMPACT_PARIMG, "Anime Compact · 2×（插画 / 抗压缩）", "Compact 插画 2×",
            "轻量动漫紧凑网络（CC BY 4.0），针对插画与压缩噪点训练，上色页和老扫描件表现好。",
            "anime_parimg_2x.onnx", 2,
        ),
    )

    private val byKey = MODELS.associateBy { it.key }

    val keys = MODELS.map { it.key }
    val labels = MODELS.map { it.label }

    /** 默认沿用上一版的漫画降噪 1，升级后观感不变 */
    val default = ANIME_N1

    fun normalize(key: String): String = if (key in byKey) key else default

    fun find(key: String): SrModel = byKey.getValue(normalize(key))

    fun asset(key: String): String = find(key).asset

    fun scale(key: String): Int = find(key).scale

    fun label(key: String): String = find(key).label

    fun short(key: String): String = find(key).short

    fun description(key: String): String = find(key).desc
}

/**
 * Waifu2x 官方模型子集（nagadomi upconv_7，全部 2×）：增强页 Waifu2x 档位下的
 * 预设列表。判断依据是 assets 文件名前缀，官方权重统一为 w2x_*.onnx。
 */
object Waifu2xModels {
    private val models = SrModels.MODELS.filter { it.asset.startsWith("w2x_") }

    val keys = models.map { it.key }
    val labels = models.map { it.label }
    val default = SrModels.ANIME_N1

    fun contains(key: String) = key in keys
    fun normalize(key: String): String = if (contains(key)) key else default
    fun label(key: String) = SrModels.label(normalize(key))
    fun short(key: String) = SrModels.short(normalize(key))
    fun description(key: String) = SrModels.description(normalize(key))
    fun scale(key: String) = SrModels.scale(normalize(key))
}

/**
 * 轻量 AI 模型子集（几 MB 级紧凑网络）：增强页独立的「轻量 AI」档位，
 * 与 Anime4K / Waifu2x 平级。速度比 Waifu2x 快数倍，画质明显优于 Anime4K。
 */
object CompactModels {
    private val models = SrModels.MODELS.filterNot { it.asset.startsWith("w2x_") }

    val keys = models.map { it.key }
    val labels = models.map { it.label }
    val default = SrModels.REALESR_V3

    fun contains(key: String) = key in keys
    fun normalize(key: String): String = if (contains(key)) key else default
    fun label(key: String) = SrModels.label(normalize(key))
    fun short(key: String) = SrModels.short(normalize(key))
    fun description(key: String) = SrModels.description(normalize(key))
    fun scale(key: String) = SrModels.scale(normalize(key))
}

/**
 * Anime4K 的强度 / 倍率预设。Anime4K 本身是着色器算法而非神经网络权重，
 * 改的是线条 push 强度、降噪量、反锐化量和输出倍率。
 *
 * 倍率说明：线条 push 在原分辨率完成，放大倍率越高画面越软（靠反锐化补偿），
 * 3×/4× 适合高分辨率屏或需要放大截图的场景；日常阅读推荐 1.6×/2×。
 */
object Anime4kPresets {
    const val LIGHT = "light"
    const val STANDARD = "standard"
    const val STRONG = "strong"
    const val X3 = "x3"
    const val X4 = "x4"

    val keys = listOf(LIGHT, STANDARD, STRONG, X3, X4)
    val labels = listOf(
        "轻量 · 1.6×（最快）",
        "标准 · 2×",
        "强力 · 2×（线条更锐）",
        "标准 · 3×",
        "标准 · 4×（画面偏软）",
    )
    val default = STANDARD

    fun normalize(key: String): String = if (key in keys) key else default
    fun label(key: String): String = labels[keys.indexOf(normalize(key))]
    fun short(key: String): String = when (normalize(key)) {
        LIGHT -> "轻量 1.6×"
        STRONG -> "强力 2×"
        X3 -> "标准 3×"
        X4 -> "标准 4×"
        else -> "标准 2×"
    }

    fun scale(key: String): Float = when (normalize(key)) {
        LIGHT -> 1.6f
        X3 -> 3f
        X4 -> 4f
        else -> 2f
    }
    fun strength(key: String): Float = when (normalize(key)) {
        LIGHT -> 0.62f
        STRONG -> 1.22f
        else -> 0.95f
    }
    fun denoise(key: String): Float = when (normalize(key)) {
        LIGHT -> 0.32f
        STRONG -> 0.72f
        else -> 0.55f
    }
    fun sharpen(key: String): Float = when (normalize(key)) {
        LIGHT -> 0.28f
        STRONG -> 0.56f
        else -> 0.42f
    }
}
