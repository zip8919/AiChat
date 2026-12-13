package xyz.zip8919.app.aichat;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Random;

/**
 * 设备唯一标识：卸载重装、升级覆盖之后保持不变，反馈中心靠它认领「自己提交的反馈」。
 *
 * <p>三份材料取哈希：系统给的应用无关 ID（4.4 上按设备固定）、机身序列号、公共存储里
 * 的一份随机串。任一份还在就能还原同一个值——重装不删公共目录，所以第三份最稳；
 * 前两份在极少数被清空的机器上兜底。
 *
 * <p>为什么不只用 ANDROID_ID：部分 4.4 定制 ROM 给它返回空值或 9774d56d682e549c
 * 这个通用值，单靠它会把很多台设备并成一个。也不只用公共目录文件：用户可能清理存储。
 * 三者一起，缺一两份也不影响结果一致。
 *
 * <p>标识本身是哈希后的 32 位十六进制，不含机型、账号等可读信息；它只用于反馈归属，
 * 不参与任何内容加密。
 */
final class DeviceId {

    private static final String TAG = "DeviceId";

    /** 偏好里的缓存键：算过一次就不再读外部存储，避免每次进反馈页都碰磁盘。 */
    private static final String PREF = "device_identity";
    private static final String KEY_ID = "device_id";
    /** 公共存储里的落点，卸载不删；文件名看不出用途，避免被当成用户文件清理掉。 */
    private static final String DIR = ".aichat_store";
    private static final String FILE = "dev.id";

    private static String cached;

    private DeviceId() {
    }

    /** 取设备标识，首次调用会读磁盘并缓存，之后走内存。 */
    static synchronized String get(Context context) {
        if (cached != null && cached.length() > 0) return cached;

        Context app = context.getApplicationContext();
        SharedPreferences pref = app.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String stored = pref.getString(KEY_ID, "");
        if (isValid(stored)) {
            cached = stored;
            return cached;
        }

        String id = build(app, pref);
        cached = id;
        return id;
    }

    private static String build(Context context, SharedPreferences pref) {
        String androidId = readAndroidId(context);
        String serial = readSerial();
        String salt = readOrCreateSalt(pref);

        String id = sha256(androidId + "|" + serial + "|" + salt);
        id = id.substring(0, 32);

        // 会话内已经算过一次，写进偏好只是下次启动少读一次磁盘；读不到不影响使用
        try {
            pref.edit().putString(KEY_ID, id).commit();
        } catch (Exception e) {
            LogUtil.w(TAG, "save device id failed: %s", e.getMessage());
        }
        LogUtil.d(TAG, "device id ready: androidId=%s serial=%s",
                androidId.length() > 0 ? "yes" : "no", serial.length() > 0 ? "yes" : "no");
        return id;
    }

    /** 系统给的应用无关 ID。空值与通用值都不可信，按没有处理。 */
    private static String readAndroidId(Context context) {
        try {
            String v = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ANDROID_ID);
            if (v == null) return "";
            v = v.trim().toLowerCase();
            if (v.length() == 0 || "9774d56d682e549c".equals(v)) return "";
            return v;
        } catch (Exception e) {
            LogUtil.w(TAG, "read android id failed: %s", e.getMessage());
            return "";
        }
    }

    /** 序列号：4.4 直接可读；高版本没有权限会抛异常，按没有处理，不影响最终一致性。 */
    private static String readSerial() {
        try {
            String v = Build.SERIAL;
            if (v == null) return "";
            v = v.trim().toLowerCase();
            if (v.length() == 0 || "unknown".equals(v)) return "";
            return v;
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 公共存储里的随机串：优先读已有文件，没有就生成一份写进去。
     * 读不到（没插卡、被清理）时退回偏好里的随机串，这次仍能得到稳定标识。
     */
    private static String readOrCreateSalt(SharedPreferences pref) {
        String fromFile = readSaltFile();
        if (isValidSalt(fromFile)) return fromFile;

        String fallback = pref.getString("device_salt", "");
        if (!isValidSalt(fallback)) {
            fallback = randomHex();
            try {
                pref.edit().putString("device_salt", fallback).commit();
            } catch (Exception ignored) {
            }
        }

        // 外部存储可写时把这份随机串落到公共目录，之后重装也读得到
        writeSaltFile(fallback);
        return fallback;
    }

    private static String readSaltFile() {
        InputStream in = null;
        try {
            if (!Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState())) return "";
            File f = saltFile();
            if (f == null || !f.isFile() || f.length() > 128) return "";
            in = new FileInputStream(f);
            byte[] buf = new byte[64];
            int n = in.read(buf);
            if (n <= 0) return "";
            return new String(buf, 0, n, "UTF-8").trim();
        } catch (Exception e) {
            LogUtil.w(TAG, "read salt failed: %s", e.getMessage());
            return "";
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static void writeSaltFile(String salt) {
        FileOutputStream out = null;
        try {
            if (!Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState())) return;
            File f = saltFile();
            if (f == null) return;
            File dir = f.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return;
            out = new FileOutputStream(f);
            out.write(salt.getBytes("UTF-8"));
            out.flush();
        } catch (Exception e) {
            LogUtil.w(TAG, "write salt failed: %s", e.getMessage());
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** 公共目录下的落点；取不到外部存储时返回 null，调用方按「没有」处理。 */
    @SuppressWarnings("deprecation")
    private static File saltFile() {
        try {
            File root = Environment.getExternalStorageDirectory();
            if (root == null) return null;
            return new File(new File(root, DIR), FILE);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isValid(String v) {
        if (v == null || v.length() != 32) return false;
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if ((c < '0' || c > '9') && (c < 'a' || c > 'f')) return false;
        }
        return true;
    }

    private static boolean isValidSalt(String v) {
        if (v == null || v.length() < 8 || v.length() > 64) return false;
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'))) return false;
        }
        return true;
    }

    /** 16 位十六进制随机串。只做盐，不用于安全场景，普通 Random 足够。 */
    private static String randomHex() {
        Random r = new Random();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 16; i++) sb.append(Integer.toHexString(r.nextInt(16)));
        return sb.toString();
    }

    private static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] out = md.digest(text.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < out.length; i++) {
                String h = Integer.toHexString(out[i] & 0xff);
                if (h.length() == 1) sb.append('0');
                sb.append(h);
            }
            return sb.toString();
        } catch (Exception e) {
            // 摘要算法缺失时退回随机值：宁可这次补不了，也不要抛到界面上
            LogUtil.w(TAG, "sha256 failed: %s", e.getMessage());
            return randomHex() + randomHex();
        }
    }
}
