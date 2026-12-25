# APK 开发过程回顾

本文记录 `WeChat OEM LivePhoto Gate` 这个 Xposed/LSPosed 模块从问题定位到可用版本（v1.0.1）的完整开发过程，包括使用的工具、排查思路和反编译技术。

## 1. 项目背景

目标是在一加 12（`CPH2581`）OxygenOS 16 全球版（`16.0.10.601(EX01)`，Android 16）上，让国内版微信 `8.0.81`（`versionCode 3240`）能够正常识别并发送系统相机拍摄的实况照片。

初始现象：

- 系统相册可以正常播放实况照片
- 实况 JPG 本身格式完整：JPEG 主图 + GainMap + MP4 + `jxrs` 尾块
- 微信聊天中选图时不出现「实况」开关，只能当普通图片发送
- 即使换成国行版微信 APK 也无效

最终结果：

- v1.0.0：解决实况图识别，相册出现「实况」开关
- v1.0.1：解决点击发送时勾选被取消、「原图」提示无法读取媒体的问题，实况照片可成功发送

## 2. 使用到的技术和工具

### 2.1 设备与运行环境

| 类别 | 内容 |
| --- | --- |
| 测试设备 | OnePlus 12 `CPH2581` |
| 系统 | OxygenOS 16 / Android 16 / arm64-v8a |
| 目标应用 | 微信国内版 `8.0.81`（`versionCode 3240`） |
| Root | KernelSU Next |
| Zygisk | NeoZygisk v2.4 |
| Xposed 框架 | Vector v2.2（LSPosed 后继） |
| 模块作用域 | 仅 `com.tencent.mm` |

### 2.2 分析、逆向工具

- **jadx 1.5.7 CLI**：将 DEX/JAR 中的指定类反编译为 Java 源码
- **自写 Python DEX 解析/扫描脚本**：直接解析 DEX 结构，在 18 个 dex 中搜索字符串、方法调用、字段引用
- **Python `zipfile`**：解包微信 APK、`oplus-framework.jar`、MediaProvider APK 等
- **SQLite（Python `sqlite3`）**：只读分析从手机拉取的 MediaStore `external.db`
- **XMP / EXIF 字节级检查**：直接查看实况 JPG 头部的 XMP 字段
- **`logcat` / Vector 模块日志 / XposedBridge.log**：运行时观察
- **Shell 调试通道**：通过一台常驻 Termux 的 HTTP MCP 服务执行 root shell、拉取文件和查看日志

### 2.3 开发与构建工具

- **Java / `javac`**：编写模块源码
- **Android SDK build-tools 36**：`d8`、`aapt2`、`zipalign`、`apksigner`
- **`keytool`**：生成本地 debug keystore
- **Python 3**：构建脚本 `module/build_apk.py`
- **Xposed API 82**：`de.robv.android.xposed.*`，提供 `IXposedHookLoadPackage`、`XposedHelpers`、`XC_MethodHook` 等
- **Git / GitHub CLI**：版本管理与公开发布

### 2.4 关键 Android / 系统知识

- Android ART 类加载与 boot classpath 优先加载机制
- `oplus-framework.jar` 提供的 OEM 系统框架类
- MediaStore、ContentResolver、MediaProvider 与 SQLite 表结构
- Android Motion Photo / Oplus O-Live 实况照片文件格式
- Xposed 模块加载时机：`handleLoadPackage` 发生在微信进程启动早期，适合 hook 系统类
- `MediaMetadataRetriever` 读取视频元数据
- `OLiveDecode` / `OLivePhoto` 解析实况 JPG 并导出内嵌 MP4

## 3. 排查思路与迭代过程

整个开发采用“从现象到系统层、逐层验证、最小化 hook”的思路，分为五个阶段。

### 3.1 确认不是文件格式问题

先检查系统相机拍出的实况图本身：

```text
文件大小: 12,536,639 字节
EXIF UserComment: oplus_11534336
GCamera:MotionPhoto = 1
OpCamera:OLivePhotoVersion = 2
OpCamera:VideoLength = 8954308
Container MotionPhoto Length = 9725508
videoOffset = 12536639 - 9725508 = 2811131
偏移 2811131 处字节: ftypmp42
文件尾部: jxrs
```

说明 OxygenOS 的实况 JPG 与 ColorOS 使用的是同一套 O-Live v2 / Google Motion Photo 结构，转换 JPG 格式解决不了问题，必须去查微信和系统框架。

### 3.2 定位第一层：OEM 的 `domestic` 门闩

反编译微信 APK 后发现：

- 微信 APK 内的 `com.motion.core.LivePhotoCore` 只是桩
- 真正实现来自 boot classpath：`/system/framework/oplus-framework.jar`
- 反编译系统类 `com.motion.core.rus.LivePhotoSupportCheck` 得到：

```java
String area = SystemProperties.get("ro.oplus.image.system_ext.area", "domestic");
if (!"domestic".equals(area)) {
    LogUtil.e(TAG, "wechat livephoto only support in domestic area!");
    this.mIsDeviceSupport = false;
    return false;
}
```

本机 `ro.oplus.image.system_ext.area` 是 `gdpr`，因此 `LivePhotoCore` 构造后 `mDeviceSupport=false`，后续 `initCore()` / `isSupport()` / `isLivePhoto()` 全部不可用。

解决思路：

- 安装 NeoZygisk + Vector（LSPosed）
- 做一个最小 Xposed 模块，只作用于 `com.tencent.mm`
- hook 三个点：
  - `LivePhotoSupportCheck.isDeviceSupport()` 强制返回 `true`
  - `LivePhotoCore` 构造方法执行后把 `mDeviceSupport` 设为 `true`
  - `LivePhotoCore.isSupport()` 强制返回 `true`
- 不改 `/system/framework/oplus-framework.jar`，也不改系统属性

第一版模块上线后，日志确认：

```text
isDeviceSupport -> true
LivePhotoCore.mDeviceSupport = true
initCore -> 0
getCoreMetaData -> {"coreVersion":1,"sysVersion":"1.0.9","wechatKey":"..."}
```

但实况开关仍然没有出现，说明还有第二层问题。

### 3.3 定位第二层：MediaStore 缺少 Oplus 私有列

追踪微信相册识别实况图的调用链：

```text
微信 classes9.dex
  -> oe3.e（MediaLoaderCore）查询 MediaStore 得到普通图片（type=1）
  -> et.v.Zj(...)
  -> iq.b.Zj(...)
  -> OEM com.motion.core.LivePhotoCore.isLivePhoto(List<Long>)
  -> 若返回 true，则把图片转换成 GalleryItem$LivePhotoMediaItem（type=6）
```

反编译 OEM `LivePhotoCore.isLivePhoto()`，看到它查询：

```java
Uri uri = MediaStore.Files.getContentUri("external");
String[] projection = {
    "_id",
    "o_is_live_photo",
    "width",
    "height",
    "o_video_width",
    "o_video_height",
    "_data"
};
```

随后从手机拉取实际 MediaStore 数据库：

```text
/data/user/0/com.google.android.providers.media.module/databases/external.db
```

检查 `files` 表发现：

- 不存在 `o_is_live_photo`
- 不存在 `o_video_width` / `o_video_height`
- 不存在 `o_video_size` / `o_cover_time_stamps` / `o_video_duration`

同时扫描 `MediaProviderGoogle.apk` 全部条目，dex/native 中都不存在这些字符串。

进一步统计数据库发现，MediaStore 的真实列 `_special_format` 与实况图完全对应：

```text
_special_format IS NULL : 1611 行（无 MotionPhoto）
_special_format = 0      :  218 行（无 MotionPhoto）
_special_format = 2      :  387 行（全部带 MotionPhoto / OLivePhotoVersion 的 XMP）
```

因此 OEM `isLivePhoto()` 查询失败后 catch 异常返回空 Map，微信把所有图片都当作普通图片。

解决方案：在模块里 hook `LivePhotoCore.isLivePhoto(List)`：

1. 原方法返回空时，用 `_special_format = 2` 查询同一批 mediaId
2. 若 `_special_format` 查询不可用，再退回读取 `_data` 文件头 384 KiB，检查 `OpCamera:OLivePhotoVersion` / `GCamera:MotionPhoto`
3. 返回正确的 `HashMap<Long, Boolean>` 给微信

实测日志：

```text
isLivePhoto called ids=138
isLivePhoto original size=0 ex=null
fallback _special_format query ok, live=88
isLivePhoto fallback size=88
```

相册里开始出现「实况」开关。

### 3.4 定位第三层：发送时 `getVideoMetaData` 的 errorCode=4

v1.0.0 之后点击实况发送按钮会被立刻取消勾选，点「原图」提示无法读取媒体。

这时通过 hook OEM 的日志类 `com.motion.core.utils.LogUtil`（静态 `e` 方法）把被吞掉的系统错误日志转发到 Vector 日志，看到：

```text
OEM_LOG_E LivePhotoCore | [getVideoMetaData] fail to query, e = Invalid column o_is_live_photo
getVideoMetaData -> {"errorCode":4,"videoPath":"","videoSize":0,...}
```

原因还是同一组不存在的 `o_*` 列：`getVideoMetadata(long)` 查询失败，返回 `errorCode=4`，导致微信 UI 判定视频元数据无效，取消实况勾选，并且「原图」校验也失败。

解决方案：在 `getVideoMetaData(long, String)` 返回非 0 或空路径时进行回退：

1. 用标准 MediaStore `_data` 列按 mediaId 找原始实况 JPG 路径
2. 调用 OEM `LivePhotoCore.extractVideo(sourcePath, destPath)`（内部使用 `OLiveDecode` 解析并导出 MP4）；若反射调用失败，直接通过反射调用 `OLiveDecode.create/isLivePhoto/decode/exportVideo`
3. 用 `MediaMetadataRetriever` 读取导出 MP4 的宽高和时长
4. 从原图头部 XMP 解析 `MotionPhoto*TimestampUs` 得到 `coverTimeStampMs`
5. 组装并返回 `errorCode=0` 的 JSON

实测日志：

```text
fallback extractVideo ret=0
getVideoMetaData fallback -> {"errorCode":0,
 "videoPath":"/data/data/com.tencent.mm/cache/temp/LivePhoto/gallery_...",
 "videoSize":7249952,"videoHeight":1296,"videoWidth":1728,
 "videoDuration":2771,"coverTimeStampMs":1583}
```

之后实况开关保持勾选，实况照片成功发送，v1.0.1 发布。

## 4. 反编译技术与方法

### 4.1 APK / DEX / JAR 解包

- 使用 Python `zipfile` 解压微信 APK 中的 18 个 `classes*.dex`
- `oplus-framework.jar` 作为系统 framework jar，内部同样包含 `classes.dex`，可以直接交给 jadx 解析
- 对 MediaProvider APK 逐条目读取（包括 dex/native），用字节级字符串搜索确认没有 `o_is_live_photo` 等列名

### 4.2 自写 Python DEX 解析器

微信 APK 很大、类名被混淆，直接全量反编译耗时且结果阅读困难。因此写了一个轻量的 DEX 扫描器：

- 解析 DEX header 中的 `string_ids`、`type_ids`、`proto_ids`、`field_ids`、`method_ids`、`class_defs`
- 解析 `class_def` → `class_data_item`，还原每个方法的字节码指令
- 识别 `const-string` / `const-string/jumbo` 指令提取字符串常量
- 识别 `invoke-*` 指令列出方法调用关系
- 按目标字符串（如 `MicroMsg.MMLivePhotoCore`、`LivePhoto`、`is_live_photo`）或目标方法名反查所有引用它的类和方法

用它可以快速定位：

- `classes9.dex` 的 `iq.b`（`MMLivePhotoCore` 包装类）
- `et.v`（服务代理）
- `oe3.e`（微信相册 MediaLoaderCore）
- `GalleryItem$MediaItem` / `GalleryItem$LivePhotoMediaItem` 的转换逻辑
- 微信 8.0.81 中 `iq.b` 的初始化门控（`clicfg_live_photo_switch`、厂商白名单、`initCore` / `isSupport` / `getCoreMetaData`）

脚本还用于扫描微信 APK 中是否存在 `o_is_live_photo` / `_special_format` 相关字符串，确认微信自身没有兼容逻辑。

### 4.3 jadx 单类反编译

使用 jadx 1.5.7 的：

```bash
jadx --single-class <class> --single-class-output <out.java> <input.dex|jar>
```

只反编译关注类，避免全量反编译大型 APK：

- 系统框架：`com.motion.core.LivePhotoCore`、`com.motion.core.rus.LivePhotoSupportCheck`、`com.motion.core.olive.decoder.OLiveDecode`、`com.motion.core.utils.LogUtil`
- 微信：`iq.b`、`et.v`、`oe3.e`、`com.tencent.mm.plugin.gallery.model.GalleryItem$*`、`GalleryItem` 相关类、`xl3.p` 等

实际经验：

- 大类的反编译（例如 `ImagePreviewUI`，约 2800+ 指令单位）jadx 可能会报 `finished with errors` 或跳过 `initView()`，此时依靠字节码扫描器交叉验证调用链，而不是依赖单一反编译结果
- 反编译结果用于理解逻辑，最终结论都通过运行时 hook 日志验证

### 4.4 运行时动态分析

有些关键错误被 OEM `LogUtil` 吞掉，静态反编译只能看到“catch 后返回空”，无法直接知道实际异常。动态分析手段包括：

- hook `com.motion.core.utils.LogUtil.e`，把系统框架自己记录的 `e = Invalid column o_is_live_photo` 转发到 Xposed 日志，直接确认异常来源
- hook 关键方法打印参数和返回值：`initCore`、`getCoreMetaData`、`isLivePhoto`、`getVideoMetaData`、`exportLivePhoto`
- 在 hook 中通过 `XposedHelpers` 反射读取私有字段 `mDeviceSupport` / `mContext`，修改或使用其上下文
- 反射调用私有方法 `extractVideo(String, String)`，必要时直接用 `XposedHelpers.findClass` + 反射调用 `OLiveDecode`
- `logcat` 观察系统日志（但手机默认 ring buffer 只有 256 KiB，因此更依赖模块自身日志）
- 直接只读分析 MediaStore SQLite 数据库与 MediaProvider APK，验证“列不存在”这一假设
- 用同一套模块做 A/B 对照：先只开 domestic hook，确认无开关；再加 `isLivePhoto` fallback，确认有开关；再加 `getVideoMetaData` fallback，确认可发送

### 4.5 Xposed hook 与类加载细节

- 系统类在 boot classpath 上，Xposed 的 `findClass` 能够在微信进程中拿到 OEM 实现
- `LivePhotoCore` 构造完成后立刻设置私有字段，而不是只 hook `isSupport()`（因为 `initCore()` 也会检查 `mDeviceSupport`）
- hook `getVideoMetaData` 时使用 `afterHookedMethod` 检查结果 JSON，只在原来失败时覆盖返回值，保留 OEM 正常路径
- 用真实返回结构 JSON（`errorCode`、`videoPath`、`videoSize`、`videoHeight`、`videoWidth`、`videoDuration`、`coverTimeStampMs`）与微信期望格式一致，避免上层解析失败

## 5. 最终模块 hook 清单

| Hook 目标 | 处理方式 |
| --- | --- |
| `LivePhotoSupportCheck.isDeviceSupport()` | before 强制返回 `true` |
| `LivePhotoCore` 构造方法 | after 设 `mDeviceSupport = true` |
| `LivePhotoCore.isSupport()` | before 强制返回 `true` |
| `LivePhotoCore.isLivePhoto(List)` | 原始结果为空/异常时，用 `_special_format=2` 回退，再不行读 XMP |
| `LivePhotoCore.getVideoMetaData(long, String)` | 原始 `errorCode != 0` 或路径为空时，回退提取 MP4 并补全元数据 |
| `LogUtil.e` / `initCore` / `getCoreMetaData` / `exportLivePhoto` | 仅用于诊断日志 |

## 6. 关键工程决策

1. **不修改系统分区和系统 JAR**：只在微信进程内 hook，风险最小，也方便升级/卸载。
2. **只依赖系统类名，不依赖微信混淆类名**：hook 的是 `com.motion.core.*` 系统类，微信升级后只要仍调用系统实况接口，模块通常还能工作。
3. **fallback 而非硬替换**：原方法正常时保留原结果；只在返回空或错误时介入。
4. **多级降级**：`_special_format=2` → XMP 文件头扫描；OEM `extractVideo` → 直接 `OLiveDecode`。
5. **每一步都有日志和实机验证**：从“有开关”到“能发送”分两版发布，问题定位准确。

## 7. 构建与发布流程

- 源码：`module/src/local/oxygenos/wx/livephoto/oemgate/MainHook.java`
- Manifest：`module/AndroidManifest.xml`，声明 `xposedmodule`、`xposedscope=com.tencent.mm`
- 入口：`module/assets/xposed_init`
- 构建：`python module/build_apk.py`
  - `javac` 编译
  - `d8` 生成 `classes.dex`
  - `aapt2 link` 打包资源与 Manifest
  - 将 `classes.dex` 写入 APK
  - `zipalign` 对齐
  - `apksigner` 签名（本地 `module/debug.keystore`，不提交仓库）
- 发布：GitHub Releases 附 APK；`README.md` 说明安装与风险；`docs/ANALYSIS.md` 记录完整技术分析

## 8. 开发过程时间线

| 阶段 | 结果 |
| --- | --- |
| 初始调研 | 确认实况 JPG 为 O-Live v2，格式无问题；定位 OEM `domestic` 门闩 |
| v1.0.0 第一期 | 安装 NeoZygisk + Vector，写最小 Xposed 模块打开门闩 |
| 第二期定位 | 发现 `isLivePhoto()` 依赖 `o_*` 私有列，MediaProvider 没有这些列 |
| v1.0.0 最终 | 加 `_special_format=2` / XMP 回退，相册出现实况开关 |
| 第三期定位 | 点击发送时 `getVideoMetaData()` 返回 `errorCode=4`，实况勾选被取消 |
| v1.0.1 | 加视频抽取与元数据回退，实况可正常发送 |
| 发布 | 公开 GitHub 仓库 + Release APK + 文档 |

## 9. 可复用的经验

- 遇到“系统相机能播、第三方 App 不能用”时，优先怀疑系统给 App 的 OEM 接口或 MediaStore 适配，而不是文件格式
- 对于被 catch 吞掉的异常，hook 日志工具类（如 `LogUtil.e`）往往比继续静态分析更快
- 大 APK 的混淆类定位，自写 DEX 字符串/引用扫描器 + jadx 单类反编译组合效率最高
- hook 系统框架类比 hook App 混淆类更稳定
- 每加一层修复都用实机日志验证，保留可回退路径，是这次能快速定位两层隐藏问题的关键
