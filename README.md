# OxygenOS WeChat Live Photo Unlock

> 让国行版微信在 OxygenOS 16（全球版）上重新发送「实况照片」的 Xposed/LSPosed 模块。
>
> An Xposed module that restores WeChat Live Photo sending on OxygenOS 16 global builds.

## 状态

在一加 12 `CPH2581`、OxygenOS `16.0.10.601(EX01)`（ROW / SG）、Android 16、国行微信 `8.0.81`（`versionCode 3240`）上实测可用：

- 相册选择器能够识别本机实况图，出现「实况」开关
- 选中后 `getVideoMetaData` 返回 `errorCode: 0`，能生成并发送实况照片
- 需要 KernelSU + Zygisk（NeoZygisk/ReZygisk 等）+ Vector/LSPosed 环境

## 为什么 OxygenOS 发不了实况

在 OxygenOS 16 全球版上，微信（包括换成国行版 APK 之后）发不出实况图，卡在系统 OEM 接口的两层限制，而不是 JPEG 文件格式：

1. **`domestic` 区域门闩**  
   系统框架 `com.motion.core.rus.LivePhotoSupportCheck.isDeviceSupport()` 读取 `ro.oplus.image.system_ext.area`，只有等于 `domestic` 才放行。全球版 OxygenOS 该属性是 `gdpr`，于是 `LivePhotoCore.mDeviceSupport = false`，微信看到“设备不支持实况”。

2. **MediaStore 缺少 Oplus 私有列**  
   绕过第一层后，微信相册在识别实况图时会调用系统 `com.motion.core.LivePhotoCore.isLivePhoto(List<Long>)`。OEM 实现查询 `content://media/external/file`，projection 写死了 Oplus 私有列：
   `o_is_live_photo`、`o_video_width`、`o_video_height`。  
   但 OxygenOS 16 的 MediaProvider 是 Google 版（`com.google.android.providers.media.module`），数据库 `external.db` 中没有这些列，查询抛异常后返回空 `HashMap`。微信因此永远不会把普通图片转换成 `GalleryItem$LivePhotoMediaItem`（type 6），预览页也就不会出现「实况」开关。

本模块同时处理这些层：

- 把 `LivePhotoSupportCheck.isDeviceSupport()`、`LivePhotoCore.isSupport()`、`mDeviceSupport` 打开
- 让 `LivePhotoCore.isLivePhoto(List)` 在原始查询为空时回退到 OxygenOS 16 MediaStore 真正存在的 `_special_format = 2`（Motion Photo / O-Live 标记）
- 如果 `_special_format` 也不可用，再回退到读取图片头部 XMP 中的 `OpCamera:OLivePhotoVersion` / `GCamera:MotionPhoto="1"`
- 当点击实况发送时，`LivePhotoCore.getVideoMetaData()` 同样会因为查询 `o_*` 列失败而返回 `errorCode=4`（表现为实况勾选被立刻取消、“原图”提示无法读取媒体）。模块会回退到标准 `_data` 路径，调用 OEM 的 `OLiveDecode` / `extractVideo` 抽出视频，并用 `MediaMetadataRetriever` 补齐元数据后返回 `errorCode=0`

这里不修改 `/system/framework/oplus-framework.jar`，也不修改系统属性，只作用于微信进程（作用域 `com.tencent.mm`）。

## 已验证的设备环境

| 项目 | 值 |
| --- | --- |
| 机型 | OnePlus 12 (`CPH2581`) |
| 系统 | OxygenOS `16.0.10.601(EX01)` / Android 16 |
| 地区 | ROW / SG |
| 微信 | 国内版 `8.0.81` (`versionCode 3240`) |
| Root | KernelSU Next |
| Zygisk | NeoZygisk v2.4 |
| Xposed | Vector v2.2 |
| 模块作用域 | `com.tencent.mm` |

其他 OxygenOS / ColorOS 版本、其他微信版本或其他品牌设备可能同样适用，也可能需要调整判定条件；详见 [docs/ANALYSIS.md](docs/ANALYSIS.md)。

## 安装

### 方式 A：下载 Release APK

从本仓库的 GitHub Releases 下载 `wx_livephoto_oem_gate.apk`，安装到手机。

1. 确认手机已经安装并运行 Zygisk + Vector/LSPosed
2. 安装模块 APK
3. 在 Vector/LSPosed 管理器中启用 `WeChat OEM LivePhoto Gate`
4. 作用域只勾选 **微信**（`com.tencent.mm`）
5. 强制停止微信并重新打开

> 模块不需要桌面图标，安装后在 Xposed 管理器里启用即可。

### 方式 B：自行构建

需要：

- Python 3.9+
- JDK 11+（`javac`、`keytool`）
- Android SDK：`build-tools` 36.x 和 `platforms/android-36`
- Xposed API 82 jar，放在 `module/libs/api-82.jar`（本仓库已附带）

```bash
cd oxygenos-wechat-livephoto-unlock
python module/build_apk.py
```

输出：

```text
dist/wx_livephoto_oem_gate.apk
```

Android SDK 路径通过 `ANDROID_HOME`、`ANDROID_SDK_ROOT` 或 Windows 默认的 `%LOCALAPPDATA%\Android\Sdk` 查找。首次构建会在 `module/debug.keystore` 生成本地签名密钥；后续升级请保留同一个 keystore，否则覆盖安装会因签名不一致失败。

## 验证方法

安装并重启微信后，打开任意聊天 → `+` → 相册 → 选择本机相机拍的实况图（如 `IMG20261224075713.jpg`），预览页应出现「实况」开关。

Vector/LSPosed 日志中可看到：

```text
WxOemLivePhotoGate: isDeviceSupport -> true
WxOemLivePhotoGate: LivePhotoCore.mDeviceSupport = true
WxOemLivePhotoGate: initCore -> 0 ex=null
WxOemLivePhotoGate: getCoreMetaData -> {"coreVersion":1,"sysVersion":"1.0.9","wechatKey":"..."}
WxOemLivePhotoGate: isLivePhoto called ids=138
WxOemLivePhotoGate: isLivePhoto original size=0 ex=null
WxOemLivePhotoGate: fallback _special_format query ok, live=90
WxOemLivePhotoGate: isLivePhoto fallback size=90
WxOemLivePhotoGate: OEM_LOG_E LivePhotoCore | [getVideoMetaData] fail to query, e = Invalid column o_is_live_photo
WxOemLivePhotoGate: getVideoMetaData -> {"errorCode":4,"videoPath":"",...} ex=null
WxOemLivePhotoGate: fallback sourcePath=/storage/emulated/0/DCIM/Camera/IMG...jpg
WxOemLivePhotoGate: fallback extractVideo ret=0
WxOemLivePhotoGate: getVideoMetaData fallback -> {"errorCode":0,"videoPath":"/data/data/com.tencent.mm/cache/temp/LivePhoto/gallery_...","videoSize":7249952,"videoHeight":1296,"videoWidth":1728,"videoDuration":2771,"coverTimeStampMs":1583}
```

更详细的技术分析、证据链和限制说明见 [docs/ANALYSIS.md](docs/ANALYSIS.md)；完整开发过程、工具与反编译方法见 [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)。

## 风险与免责声明

- 使用本模块需要解锁/root 设备并安装 Zygisk/Xposed 框架。解锁、刷机、Root 可能影响设备保修和安全模型。
- 在微信进程内做 hook 可能触发微信的环境检测或风控；请自行评估账号风险。
- 微信 / OxygenOS 更新可能改变接口、MediaStore 字段或类实现，届时可能需要更新模块。
- 本项目仅供技术研究与个人学习交流使用，不提供任何形式的担保；因使用本模块产生的任何风险由使用者自行承担。

## License

MIT License。第三方 Xposed API jar 的版权归其原作者所有。
