# 漫游（Roam）

一款 Android 本地漫画阅读器：支持 ZIP / RAR / 7z / PDF / 文件夹等格式的漫画读取与端上 AI 画质增强，可连接本地文件与远程服务器流式阅读。服务器侧开发主要围绕 **OPDS 协议**（重点适配 **Komga**，兼顾 Kavita / Calibre，另支持 WebDAV / SMB）。

本软件目前为 **vibe coding** 产物——需求取舍、技术调研与实现均由开发者与 AI 编码助手对话迭代完成，过程记录见 [docs/需求与范围.md](file:///C:/Users/74779/Desktop/project/iosKeda/docs/需求与范围.md)。可能会有些小bug，欢迎提issue。

所有图像处理均在设备端离线完成：不联网、不上传图片、不落盘。

## 功能概览

### 阅读核心
- 格式支持：ZIP / ZIP64 / 加密 ZIP / RAR / CBZ / CBR / 7z / PDF（系统 PdfRenderer）/ 纯文件夹，嵌套档案自动识别（EPUB、MOBI 为规划中，当前会过滤提示不支持）
- 压缩包免解压按需读取单页（HTTP Range 流式 / 本地随机解压）
- 翻页：分页 / 无缝滚动 / 双页，大图切分、小图合并；仿真翻页 / 滑动 / 无动画
- 手势与按键：点击分区、双击与双指缩放、音量键翻页
- 阅读进度记忆、书签、目录树、密码簿（记住压缩包密码并自动尝试）

### 画质增强（端上推理）
- **Waifu2x**：ONNX Runtime + 官方 upconv 权重，漫画 / 照片 × 降噪 0~3 全套 10 个预设（模型打包在 `app/src/main/assets`）
- **Anime4K 风格着色器**：离屏 EGL + GLES2 实时超分（边缘强化 + 降噪 + 反锐化 + 高质量重采样），三档参数预设
- 自动切白边、ColorMatrix 滤镜（黑白 / 伽马 / 锐化 / 色调 / 文档漂白）、纸张纹理背景
- GPU 不可用时自动回退等价 CPU 实现；独立「画质增强」页支持 Before/After 拖动分割线对比预览

### 文件来源
- 本地存储 / SAF 目录导入
- WiFi 传书（内嵌 NanoHTTPD 服务器，浏览器上传下载，可设账号密码）
- WebDAV、SMB 流式阅读
- OPDS（Komga / Kavita / Calibre），含 Komga 的 OPDS-PSE 逐页流式方案（详见需求文档第五节）

### 管理与体验
- 书架网格 / 列表、封面自动提取、排序分组、搜索
- 服务器缓存管理（容量上限、自动过期、手动清理）
- 隐私模式（密码 / 生物识别）、深浅色三态主题、8 种主题色可切换
- iOS 风格 UI（浅色 `#F2F2F7` 底、圆角分组卡片、底部三 Tab），平板双栏与全部页面横竖屏自适应

## 技术栈

| 项 | 说明 |
|---|---|
| 语言 | Kotlin（JVM 17），ViewBinding，无 Compose |
| 构建 | AGP 8.4.2 / Kotlin 1.9.24，`compileSdk 34`，`minSdk 26` |
| ABI | 仅打包 arm64-v8a / armeabi-v7a（控制 ONNX Runtime .so 体积） |
| 档案 | zip4j（加密 zip）、junrar（RAR4）、commons-compress + xz（7z） |
| 网络 | OkHttp（WebDAV / OPDS）、jcifs（SMB）、NanoHTTPD（WiFi 传书） |
| 推理 | onnxruntime-android 1.19.2（纯离线） |

## 目录结构

```
├── android/                  # Gradle 工程（rootProject: Roam）
│   └── app/src/main/
│       ├── java/com/manlu/reader/   # 全部源码，扁平单模块
│       │   ├── MainActivity / BrowseActivity / ReaderActivity   # 三大主界面
│       │   ├── Enhance* / Waifu2x / ModelPresets / ScaleModes   # 画质增强
│       │   ├── Archive / PageCache / RemoteZip / PsePageSource  # 档案与流式读取
│       │   ├── Remote / ServerDialogs / WifiTransferActivity    # 服务器与传书
│       │   └── BookStore / ReaderOptions / ThemeColors ...      # 存储与设置
│       ├── assets/           # waifu2x / Anime4K ONNX 模型
│       └── res/              # 布局、主题、图标
├── docs/需求与范围.md         # 需求、范围取舍、版本演进与兼容性调研（权威文档）
└── 漫游-v0.29.1.apk          # 当前构建产物（旧名「漫读」时期打包，装机显示名需重新构建后生效）
```

## 构建

需要 JDK 17 与 Android SDK（本地路径见 `android/local.properties`）：

```bash
cd android
./gradlew :app:assembleDebug
```

> 详细需求边界、各版本的实现说明与 Komga OPDS 兼容性调研，见 [docs/需求与范围.md](file:///C:/Users/74779/Desktop/project/iosKeda/docs/需求与范围.md)。
