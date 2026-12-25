# 技术分析：OxygenOS 16 全球版微信实况照片失效原因与修复

## 1. 问题描述

测试设备：一加 12 `CPH2581`，OxygenOS `16.0.10.601(EX01)` / Android 16，区域 `ROW / SG`，微信国内版 `8.0.81`（`versionCode 3240`）。

现象：OxygenOS 相机拍摄的实况照片在系统相册中可正常播放，文件也是 O-Live v2 / Google Motion Photo 结构（JPEG 主图 + GainMap + MP4 + `jxrs` 尾块），但在微信聊天里点相册选图时，不出现「实况」开关，只能当普通图片发送。即使换装国行版微信 APK 仍然无效。

## 2. 第一层原因：OEM 框架的 domestic 区域门闩

微信 APK 中的 `com.motion.core.LivePhotoCore` 只是桩类，实际加载的是 boot classpath 上 `/system/framework/oplus-framework.jar` 中的 OEM 实现。

OEM `com.motion.core.rus.LivePhotoSupportCheck.isDeviceSupport()` 的核心逻辑：

```java
String area = SystemProperties.get("ro.oplus.image.system_ext.area", "domestic");
if (!"domestic".equals(area)) {
    LogUtil.e(TAG, "wechat livephoto only support in domestic area!");
    this.mIsDeviceSupport = false;
    return false;
}
```

本机 `ro.oplus.image.system_ext.area = gdpr`，所以 `LivePhotoCore` 构造后 `mDeviceSupport = false`。后续 `initCore()` 返回 `-1`，`isSupport()` 返回 `false`。

微信 `MMLivePhotoCore` 的静态初始化逻辑（8.0.81）：

1. 检查 `clicfg_live_photo_switch`
2. 检查厂商白名单（包含 `OnePlus` 且 Android SDK >= 35）
3. `new LivePhotoCore()`
4. `initCore(context)`，失败则直接返回
5. `isSupport()`，为 false 则 `e = false`
6. `getCoreMetaData()`，要求 JSON 中 `coreVersion != 0` 且 `wechatKey` 正确

本机实测 hook 第一层后日志：

```text
WxOemLivePhotoGate: isDeviceSupport -> true
WxOemLivePhotoGate: LivePhotoCore.mDeviceSupport = true
WxOemLivePhotoGate: initCore -> 0 ex=null
WxOemLivePhotoGate: getCoreMetaData -> {"coreVersion":1,"sysVersion":"1.0.9","wechatKey":"303e1e50a7e5a84dc261223a0dd6a083"}
```

第一层门闩被绕过，但微信相册里仍然没有实况开关，说明还有第二层阻塞。

## 3. 第二层原因：OxygenOS 16 MediaProvider 缺少 Oplus 私有列

### 3.1 微信相册如何识别实况图

微信 8.0.81 `classes9.dex` 中：

- `oe3.e`（`MediaLoaderCore`）查询 MediaStore 得到普通图片（type=1）
- 随后调用 `((et.v) n0.c(t7.class)).Zj(arrayList)`，最终进入 OEM `LivePhotoCore.isLivePhoto(List<Long>)`
- 如果返回的 Map 中对应 mediaId 为 `true`，就把图片转换成 `GalleryItem$LivePhotoMediaItem`（type=6），然后预览页才提供实况按钮

### 3.2 OEM isLivePhoto 的查询

反编译 `oplus-framework.jar` 中的 `com.motion.core.LivePhotoCore`：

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
String selection = "_id in (" + ids + ")";
Cursor c = mContext.getContentResolver().query(uri, projection, selection, null, null);
```

同类的 `getVideoMetadata(long mediaId)` 也查询：

```text
o_is_live_photo, o_video_size, o_cover_time_stamps,
o_video_width, o_video_height, o_video_duration, _data, width, height
```

### 3.3 本机 MediaStore 的真实结构

从设备拉取：

```text
/data/user/0/com.google.android.providers.media.module/databases/external.db
```

`files` 表共 102 列，相关列只有：

- `_special_format`
- `has_gain_map`
- `oem_metadata`
- `xmp`

不存在 `o_is_live_photo`、`o_video_width`、`o_video_height`、`o_video_size`、`o_cover_time_stamps`、`o_video_duration` 中任意一列。

同时扫描 `MediaProviderGoogle.apk` 的全部条目（dex/native），搜索 `o_is_live_photo` / `o_video_width` / `o_video_height` 均无命中；`MediaProviderLegacy.apk` 同样没有。

因此 OEM `LivePhotoCore.isLivePhoto()` 的查询会抛异常，被内部 `catch (Exception e)` 捕获并返回空 `HashMap`，不会抛给上层。微信收到的永远是空结果，所以所有图片都停留在普通 type=1。

### 3.4 OxygenOS 16 上可用的替代判定

对 `external.db` 做统计：

```text
_special_format IS NULL : 1611 行（无 XMP MotionPhoto）
_special_format = 0      :  218 行（无 XMP MotionPhoto）
_special_format = 2      :  387 行（全部 XMP 含 MotionPhoto / OLivePhotoVersion）
```

即 `_special_format = 2` 与实况 / Motion Photo 完全对应。通过 hook 用 `_special_format = 2` 查询 MediaStore 成功返回了正确结果：

```text
WxOemLivePhotoGate: isLivePhoto called ids=138
WxOemLivePhotoGate: isLivePhoto original size=0 ex=null
WxOemLivePhotoGate: fallback _special_format query ok, live=90
WxOemLivePhotoGate: isLivePhoto fallback size=90
WxOemLivePhotoGate: isLivePhoto called ids=434
WxOemLivePhotoGate: isLivePhoto original size=0 ex=null
WxOemLivePhotoGate: fallback _special_format query ok, live=285
WxOemLivePhotoGate: isLivePhoto fallback size=285
```

随后用户选中实况图发送时：

```text
WxOemLivePhotoGate: getVideoMetaData -> {"errorCode":0,"videoPath":"/data/data/com.tencent.mm/cache/temp/LivePhoto/gallery_...","videoSize":0,"videoHeight":1296,"videoWidth":1728,"videoDuration":0,"coverTimeStampMs":0} ex=null
```

说明 OEM 的 O-Live 解码 / 视频抽取逻辑在 OxygenOS 16 上本身可用，缺的只是 `isLivePhoto` 的 MediaStore 查询。

### 3.5 点击发送时的第二个失败点：getVideoMetaData 返回 errorCode=4

修好 `isLivePhoto` 后，相册能出现实况开关了，但点击发送按钮会立刻取消勾选，“原图”也会提示无法读取媒体。抓日志发现：

```text
OEM_LOG_E LivePhotoCore | [getVideoMetaData] fail to query, e = Invalid column o_is_live_photo
WxOemLivePhotoGate: getVideoMetaData -> {"errorCode":4,"videoPath":"","videoSize":0,...} ex=null
```

原因还是同一组缺失的 Oplus 私有列：OEM `getVideoMetadata(long)` 查询 `o_is_live_photo` 等列时失败，进入内层 catch 并返回 `errorCode=4`。公众号/UI 校验视频元数据失败，所以勾选被取消、“原图”也读不到媒体。

模块在 `getVideoMetaData` 返回非 0 或空路径时进行回退：

1. 用标准 MediaStore `_data` 列按 mediaId 取到原始实况 JPG 路径
2. 调用 OEM `LivePhotoCore.extractVideo(sourcePath, destPath)`（内部即 `OLiveDecode` 解析 O-Live JPEG 并导出 MP4）；若反射失败再直接调用 `OLiveDecode.create/isLivePhoto/decode/exportVideo`
3. 用 `MediaMetadataRetriever` 读取导出视频的宽高和时长
4. 从原 JPG 头部 XMP 解析 `MotionPhoto*TimestampUs` 得到 `coverTimeStampMs`
5. 组装 `{"errorCode":0,"videoPath":...,"videoSize":...,"videoHeight":...,"videoWidth":...,"videoDuration":...,"coverTimeStampMs":...}` 返回给微信

实测日志：

```text
WxOemLivePhotoGate: fallback extractVideo ret=0
WxOemLivePhotoGate: getVideoMetaData fallback -> {"errorCode":0,"videoPath":"/data/data/com.tencent.mm/cache/temp/LivePhoto/gallery_...","videoSize":7249952,"videoHeight":1296,"videoWidth":1728,"videoDuration":2771,"coverTimeStampMs":1583}
```

之后实况开关保持勾选，发送成功。

## 4. 模块实现

模块包名：`local.oxygenos.wx.livephoto.oemgate`  
源码：`module/src/local/oxygenos/wx/livephoto/oemgate/MainHook.java`

Hook 点：

| Hook | 动作 |
| --- | --- |
| `LivePhotoSupportCheck.isDeviceSupport()` | before 强制返回 `true` |
| `LivePhotoCore` 构造方法 | after 把 `mDeviceSupport` 设为 `true` |
| `LivePhotoCore.isSupport()` | before 强制返回 `true` |
| `LivePhotoCore.isLivePhoto(List)` | 原结果为空/异常时，用 `_special_format=2` 重新查询并返回 `HashMap<Long,Boolean>`；若该列不可用，则读取 `_data` 文件头 384 KiB 检查 `OpCamera:OLivePhotoVersion` / `GCamera:MotionPhoto` |
| `LivePhotoCore.getVideoMetaData(long, String)` | 原结果 `errorCode != 0` 或路径为空时，回退取 `_data` 路径、调用 OEM `extractVideo`/`OLiveDecode` 导出 MP4、用 `MediaMetadataRetriever` 补齐元数据并返回 `errorCode=0` 的 JSON |
| `initCore` / `getCoreMetaData` / `exportLivePhoto` | 仅日志，方便诊断 |

不修改系统 jar 或系统属性，仅作用于 `com.tencent.mm` 进程。

## 5. 兼容性与限制

- 已验证：OnePlus 12 `CPH2581` / OxygenOS `16.0.10.601(EX01)` / Android 16 / 微信 `8.0.81` (3240) / KernelSU Next + NeoZygisk v2.4 + Vector v2.2。
- 若后续 OxygenOS 更新重新加入 Oplus MediaStore 列，原方法可能自行成功，fallback 只会在原结果为空时触发，不影响原路径。
- 若 MediaProvider 修改 `_special_format` 语义或阻止应用查询该列，将自动走文件头 XMP 判定。
- 微信更新只要继续调用系统 `com.motion.core.LivePhotoCore` 接口，模块不依赖微信混淆类名，通常无需改动；如果微信改为自有实现则会失效。
- 需要 root + Zygisk + Vector/LSPosed；存在微信环境检测/风控风险，请自行评估。

## 6. 复现 / 验证步骤

1. 安装 APK 并在 Vector/LSPosed 中启用，作用域勾选 `com.tencent.mm`
2. 强制停止并重新启动微信
3. 在 Vector 日志中确认出现 `hooked com.motion.core...`、`initCore -> 0`、`isLivePhoto fallback size=...`
4. 微信聊天 → `+` → 相册 → 选一张实况图，确认出现「实况」开关并发送

更简明的使用说明见仓库根目录 [README.md](../README.md)。
