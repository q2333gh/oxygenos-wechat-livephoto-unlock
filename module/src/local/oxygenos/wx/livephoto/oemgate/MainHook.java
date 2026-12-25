package local.oxygenos.wx.livephoto.oemgate;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.provider.MediaStore;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Opens the OEM LivePhoto gate for WeChat on OxygenOS 16 (global) devices.
 *
 * Two blockers are handled:
 * 1. LivePhotoSupportCheck.isDeviceSupport() rejects non-domestic firmware
 *    (ro.oplus.image.system_ext.area=gdpr).
 * 2. LivePhotoCore.isLivePhoto(List) queries Oplus-only MediaStore columns
 *    (o_is_live_photo / o_video_width / o_video_height) that do not exist in
 *    OxygenOS 16's Google MediaProvider. We fall back to _special_format=2,
 *    then to inspecting the image header for O-Live / Motion Photo XMP.
 */
public class MainHook implements IXposedHookLoadPackage {
    private static final String TAG = "WxOemLivePhotoGate";
    private static final String TARGET_PKG = "com.tencent.mm";
    private static final String CHECK_CLASS = "com.motion.core.rus.LivePhotoSupportCheck";
    private static final String CORE_CLASS = "com.motion.core.LivePhotoCore";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }
        hookSupportCheck(lpparam.classLoader);
        hookCoreConstructor(lpparam.classLoader);
        hookCoreSupport(lpparam.classLoader);
        hookDiagnosticsAndFix(lpparam.classLoader);
        hookOemErrorLog(lpparam.classLoader);
    }

    private void hookOemErrorLog(ClassLoader cl) {
        try {
            Class<?> logUtil = XposedHelpers.findClass("com.motion.core.utils.LogUtil", cl);
            XposedBridge.hookAllMethods(logUtil, "e", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        StringBuilder sb = new StringBuilder();
                        for (Object a : param.args) {
                            if (sb.length() > 0) {
                                sb.append(" | ");
                            }
                            sb.append(a);
                        }
                        XposedBridge.log(TAG + ": OEM_LOG_E " + sb);
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook LogUtil failed: " + t);
        }
    }

    private void hookSupportCheck(ClassLoader cl) {
        try {
            Class<?> clazz = XposedHelpers.findClass(CHECK_CLASS, cl);
            XposedHelpers.findAndHookMethod(clazz, "isDeviceSupport", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    param.setResult(true);
                    XposedBridge.log(TAG + ": isDeviceSupport -> true");
                }
            });
            XposedBridge.log(TAG + ": hooked " + CHECK_CLASS);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook isDeviceSupport failed: " + t);
        }
    }

    private void hookCoreConstructor(ClassLoader cl) {
        try {
            Class<?> clazz = XposedHelpers.findClass(CORE_CLASS, cl);
            XposedHelpers.findAndHookConstructor(clazz, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    XposedHelpers.setBooleanField(param.thisObject, "mDeviceSupport", true);
                    XposedBridge.log(TAG + ": LivePhotoCore.mDeviceSupport = true");
                }
            });
            XposedBridge.log(TAG + ": hooked " + CORE_CLASS + " constructor");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook LivePhotoCore constructor failed: " + t);
        }
    }

    private void hookCoreSupport(ClassLoader cl) {
        try {
            Class<?> clazz = XposedHelpers.findClass(CORE_CLASS, cl);
            XposedHelpers.findAndHookMethod(clazz, "isSupport", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    param.setResult(true);
                }
            });
            XposedBridge.log(TAG + ": hooked " + CORE_CLASS + ".isSupport");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook isSupport failed: " + t);
        }
    }

    private void hookDiagnosticsAndFix(ClassLoader cl) {
        try {
            Class<?> core = XposedHelpers.findClass(CORE_CLASS, cl);

            XposedBridge.hookAllMethods(core, "initCore", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    XposedBridge.log(TAG + ": initCore -> " + param.getResult()
                            + " ex=" + param.getThrowable());
                }
            });

            XposedBridge.hookAllMethods(core, "getCoreMetaData", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    XposedBridge.log(TAG + ": getCoreMetaData -> " + param.getResult());
                }
            });

            XposedBridge.hookAllMethods(core, "isLivePhoto", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object arg = param.args.length > 0 ? param.args[0] : null;
                    int n = (arg instanceof List) ? ((List<?>) arg).size() : -1;
                    XposedBridge.log(TAG + ": isLivePhoto called ids=" + n);
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object result = param.getResult();
                    int size = (result instanceof Map) ? ((Map<?, ?>) result).size() : -1;
                    XposedBridge.log(TAG + ": isLivePhoto original size=" + size
                            + " ex=" + param.getThrowable());
                    boolean needFix = (param.getThrowable() != null)
                            || !(result instanceof Map)
                            || ((Map<?, ?>) result).isEmpty();
                    if (needFix && param.args.length > 0 && param.args[0] instanceof List) {
                        try {
                            Context ctx = (Context) XposedHelpers.getObjectField(
                                    param.thisObject, "mContext");
                            HashMap<Long, Boolean> fixed = fallbackIsLivePhoto(
                                    ctx, (List<?>) param.args[0]);
                            XposedBridge.log(TAG + ": isLivePhoto fallback size=" + fixed.size());
                            if (!fixed.isEmpty()) {
                                param.setResult(fixed);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + ": isLivePhoto fallback failed: " + t);
                        }
                    }
                }
            });

            XposedBridge.hookAllMethods(core, "getVideoMetaData", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object result = param.getResult();
                    XposedBridge.log(TAG + ": getVideoMetaData -> " + result
                            + " ex=" + param.getThrowable());
                    if (isVideoMetadataOk(result)) {
                        return;
                    }
                    if (param.args.length < 2 || !(param.args[0] instanceof Number)) {
                        return;
                    }
                    try {
                        long mediaId = ((Number) param.args[0]).longValue();
                        String videoPath = (String) param.args[1];
                        Context ctx = (Context) XposedHelpers.getObjectField(
                                param.thisObject, "mContext");
                        String fixed = fallbackGetVideoMetaData(
                                param.thisObject, ctx, mediaId, videoPath);
                        XposedBridge.log(TAG + ": getVideoMetaData fallback -> " + fixed);
                        if (fixed != null) {
                            param.setResult(fixed);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + ": getVideoMetaData fallback failed: " + t);
                    }
                }
            });

            XposedBridge.hookAllMethods(core, "exportLivePhoto", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    XposedBridge.log(TAG + ": exportLivePhoto -> " + param.getResult()
                            + " ex=" + param.getThrowable());
                }
            });

            XposedBridge.log(TAG + ": hooked core diagnostics");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook core diagnostics failed: " + t);
        }
    }

    private static HashMap<Long, Boolean> fallbackIsLivePhoto(Context ctx, List<?> ids) {
        HashMap<Long, Boolean> map = new HashMap<>();
        if (ctx == null || ids == null || ids.isEmpty()) {
            return map;
        }
        StringBuilder sb = new StringBuilder();
        for (Object o : ids) {
            if (!(o instanceof Number)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(((Number) o).longValue());
        }
        if (sb.length() == 0) {
            return map;
        }
        ContentResolver resolver = ctx.getContentResolver();
        Uri uri = MediaStore.Files.getContentUri("external");
        String selection = "_id IN (" + sb + ")";

        // OxygenOS 16 MediaProvider lacks the Oplus o_is_live_photo column.
        // The same MediaStore marks motion/live photos with _special_format=2.
        try (Cursor c = resolver.query(
                uri, new String[]{"_id", "_special_format"}, selection, null, null)) {
            if (c != null) {
                while (c.moveToNext()) {
                    long id = c.getLong(0);
                    int fmt = c.getInt(1);
                    if (fmt == 2) {
                        map.put(id, Boolean.TRUE);
                    }
                }
                XposedBridge.log(TAG + ": fallback _special_format query ok, live=" + map.size());
                return map;
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": fallback _special_format query failed: " + t);
        }

        // Last resort: inspect the file header for Motion Photo / O-Live XMP.
        try (Cursor c = resolver.query(
                uri, new String[]{"_id", "_data"}, selection, null, null)) {
            if (c != null) {
                while (c.moveToNext()) {
                    long id = c.getLong(0);
                    String path = c.getString(1);
                    if (isLivePhotoFile(path)) {
                        map.put(id, Boolean.TRUE);
                    }
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": fallback _data query failed: " + t);
        }
        return map;
    }

    private static boolean isLivePhotoFile(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        try (RandomAccessFile raf = new RandomAccessFile(path, "r")) {
            int n = (int) Math.min(raf.length(), 384 * 1024);
            byte[] buf = new byte[n];
            raf.readFully(buf);
            String head = new String(buf, StandardCharsets.ISO_8859_1);
            return head.contains("OpCamera:OLivePhotoVersion")
                    || head.contains("GCamera:MotionPhoto=\"1\"")
                    || head.contains("GCamera:MotionPhoto='1'");
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean isVideoMetadataOk(Object result) {
        if (!(result instanceof String)) {
            return false;
        }
        try {
            JSONObject jo = new JSONObject((String) result);
            return jo.optInt("errorCode", -1) == 0
                    && !jo.optString("videoPath", "").isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    private static String getMediaDataPath(Context ctx, long mediaId) {
        if (ctx == null) {
            return null;
        }
        Uri uri = MediaStore.Files.getContentUri("external", mediaId);
        try (Cursor c = ctx.getContentResolver().query(
                uri, new String[]{"_data"}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                return c.getString(0);
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": getMediaDataPath failed: " + t);
        }
        return null;
    }

    private static String fallbackGetVideoMetaData(
            Object coreObj, Context ctx, long mediaId, String videoPath) {
        if (ctx == null || videoPath == null || videoPath.isEmpty()) {
            return null;
        }
        String sourcePath = getMediaDataPath(ctx, mediaId);
        XposedBridge.log(TAG + ": fallback sourcePath=" + sourcePath
                + " dest=" + videoPath);
        if (sourcePath == null || sourcePath.isEmpty()) {
            return null;
        }
        File destFile = new File(videoPath);
        File parent = destFile.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        int ret = extractVideoNative(coreObj, sourcePath, videoPath);
        XposedBridge.log(TAG + ": fallback extractVideo ret=" + ret);
        if (ret != 0) {
            return null;
        }
        if (!destFile.isFile() || destFile.length() == 0) {
            XposedBridge.log(TAG + ": fallback destination missing/empty");
            return null;
        }
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        int width = 0;
        int height = 0;
        int duration = 0;
        try {
            mmr.setDataSource(videoPath);
            width = parseInt(mmr.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), 0);
            height = parseInt(mmr.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT), 0);
            duration = parseInt(mmr.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION), 0);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": fallback MediaMetadataRetriever failed: " + t);
        } finally {
            try {
                mmr.release();
            } catch (Throwable ignored) {
            }
        }
        try {
            JSONObject jo = new JSONObject();
            jo.put("errorCode", 0);
            jo.put("videoPath", videoPath);
            jo.put("videoSize", destFile.length());
            jo.put("videoHeight", height);
            jo.put("videoWidth", width);
            jo.put("videoDuration", duration);
            jo.put("coverTimeStampMs", parseCoverTimestampMs(sourcePath));
            return jo.toString();
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": fallback build json failed: " + t);
            return null;
        }
    }

    private static int extractVideoNative(Object coreObj, String sourcePath, String destPath) {
        try {
            Object r = XposedHelpers.callMethod(coreObj, "extractVideo",
                    sourcePath, destPath);
            if (r instanceof Integer) {
                return (Integer) r;
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": fallback call extractVideo failed: " + t);
        }
        try (FileOutputStream out = new FileOutputStream(destPath)) {
            ClassLoader cl = coreObj.getClass().getClassLoader();
            Class<?> decodeCls = XposedHelpers.findClass(
                    "com.motion.core.olive.decoder.OLiveDecode", cl);
            Object decoder = XposedHelpers.callStaticMethod(
                    decodeCls, "create", sourcePath);
            boolean live = (Boolean) XposedHelpers.callMethod(decoder, "isLivePhoto");
            if (!live) {
                return 3;
            }
            Object photo = XposedHelpers.callMethod(decoder, "decode");
            if (photo == null) {
                return 3;
            }
            boolean ok = (Boolean) XposedHelpers.callMethod(decoder, "exportVideo", out);
            return ok ? 0 : 3;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": fallback OLiveDecode failed: " + t);
            return 3;
        }
    }

    private static int parseInt(String s, int def) {
        try {
            return s == null ? def : Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static long parseCoverTimestampMs(String path) {
        try (RandomAccessFile raf = new RandomAccessFile(path, "r")) {
            int n = (int) Math.min(raf.length(), 384 * 1024);
            byte[] buf = new byte[n];
            raf.readFully(buf);
            String head = new String(buf, StandardCharsets.ISO_8859_1);
            return findUsageTimestampMs(head,
                    "OpCamera:MotionPhotoPrimaryPresentationTimestampUs=");
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static long findUsageTimestampMs(String s, String key) {
        int i = s.indexOf(key);
        if (i < 0) {
            return 0L;
        }
        int p = i + key.length();
        char quote = ' ';
        if (p < s.length() && (s.charAt(p) == '"' || s.charAt(p) == '\'')) {
            quote = s.charAt(p);
            p++;
        }
        int end = p;
        while (end < s.length() && Character.isDigit(s.charAt(end))) {
            end++;
        }
        if (end <= p) {
            return 0L;
        }
        try {
            long us = Long.parseLong(s.substring(p, end));
            return us / 1000L;
        } catch (Throwable t) {
            return 0L;
        }
    }
}
