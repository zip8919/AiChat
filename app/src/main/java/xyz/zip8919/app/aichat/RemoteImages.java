package xyz.zip8919.app.aichat;

import android.app.Activity;
import android.content.DialogInterface;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 图片搜索结果的操作入口：长按缩略图弹出菜单，提供「打开 / 复制图片链接 / 保存图片」。
 *
 * <p>聊天页与只读页共用这一份：两边拿到的都是同一份图片列表 JSON（每项含
 * {@code src} 远程地址、{@code alt} 标题）。列表里的图片按原顺序交给查看器，
 * 翻页时前后图都能直接切换。保存图片走 exports 目录，与查看器导出、代码块
 * 保存同一套存储位置，用户在「小工具 → 已保存的文件」里能找到。
 */
final class RemoteImages {

    private static final String TAG = "RemoteImages";

    interface OnOpen {
        void open(int index, String imagesJson);
    }

    private RemoteImages() {
    }

    /**
     * 弹出图片操作菜单。
     *
     * @param imagesJson 图片列表 JSON（与查看器用的格式一致，远程图带 remote:true）
     * @param index      当前长按的图在列表里的下标
     * @param open       「打开」的回调；由宿主按自己持有的查看器打开对应下标
     */
    static void showMenu(final Activity a, final String imagesJson, final int index,
                         final OnOpen open) {
        if (a == null || imagesJson == null) return;
        final String url = urlAt(imagesJson, index);
        String title = titleAt(imagesJson, index);
        if (url == null || url.length() == 0) return;
        AcDialog.builder(a)
                .setTitle(title != null && title.trim().length() > 0
                        ? title.trim() : Strings.get(R.string.remoteimages_003))
                .setItems(new String[] {
                        Strings.get(R.string.feedbackdetailactivity_015),
                        Strings.get(R.string.remoteimages_001),
                        Strings.get(R.string.remoteimages_002)
                }, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        if (which == 0) {
                            if (open != null) open.open(index, imagesJson);
                        } else if (which == 1) {
                            copyLink(a, url);
                        } else if (which == 2) {
                            saveImage(a, url);
                        }
                    }
                })
                .setNegativeButton(Strings.get(R.string.exporthelper_005), null)
                .show();
    }

    private static String urlAt(String imagesJson, int index) {
        JSONObject item = itemAt(imagesJson, index);
        if (item == null) return null;
        String src = item.optString("src", "");
        if (src.length() == 0) src = item.optString("url", "");
        return src;
    }

    private static String titleAt(String imagesJson, int index) {
        JSONObject item = itemAt(imagesJson, index);
        if (item == null) return "";
        String title = item.optString("alt", "");
        if (title.length() == 0) title = item.optString("title", "");
        return title;
    }

    private static JSONObject itemAt(String imagesJson, int index) {
        try {
            JSONArray arr = new JSONArray(imagesJson);
            if (index < 0 || index >= arr.length()) return null;
            return arr.optJSONObject(index);
        } catch (Exception e) {
            LogUtil.w(TAG, "parse images failed: %s", e.getMessage());
            return null;
        }
    }

    private static void copyLink(final Activity a, final String url) {
        if (ClipUtil.copyGuarded(a, url)) {
            AcToast.show(a, Strings.get(R.string.remoteimages_006));
        }
    }

    /** 下载原图并落到 exports 目录，成功后给出保存路径。 */
    private static void saveImage(final Activity a, final String url) {
        AcToast.show(a, Strings.get(R.string.remoteimages_004));
        final Handler ui = new Handler(Looper.getMainLooper());
        new Thread(new Runnable() {
            public void run() {
                String path = null;
                String err = null;
                try {
                    byte[] bytes = bytesOf(url);
                    if (bytes == null || bytes.length == 0) {
                        throw new Exception(Strings.get(R.string.attachmentfiles_004));
                    }
                    String ext = extOf(url, bytes);
                    String base = "image_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                            .format(new Date());
                    StorageManager sm = StorageManager.getInstance(a);
                    String name = base + ext;
                    int n = 2;
                    while (sm.exportExists(name)) {
                        name = base + "_" + n + ext;
                        n++;
                    }
                    path = sm.saveExportBytes(name, bytes);
                } catch (Exception e) {
                    err = e.getMessage();
                } catch (OutOfMemoryError e) {
                    err = Strings.get(R.string.mainactivity_090);
                }
                final String savedPath = path;
                final String savedErr = err;
                ui.post(new Runnable() {
                    public void run() {
                        if (a.isFinishing() || a.isDestroyed()) return;
                        if (savedPath == null) {
                            AcToast.showLong(a, savedErr == null || savedErr.length() == 0
                                    ? Strings.get(R.string.exporthelper_010)
                                    : Strings.get(R.string.remoteimages_005, savedErr));
                        } else {
                            AcToast.showLong(a, Strings.get(R.string.exporthelper_011, savedPath));
                        }
                    }
                });
            }
        }, "aichat-save-remote").start();
    }

    /** 远程图原始字节；data URI 直接解码，不联网。 */
    private static byte[] bytesOf(String url) throws Exception {
        if (url == null) return null;
        if (url.startsWith("data:image/")) {
            int comma = url.indexOf(',');
            if (comma < 0) return null;
            String meta = url.substring(0, comma);
            String data = url.substring(comma + 1);
            if (meta.indexOf(";base64") >= 0) {
                return Base64.decode(data, Base64.DEFAULT);
            }
            return Uri.decode(data).getBytes("UTF-8");
        }
        return AttachmentFiles.downloadRemoteImage(url);
    }

    /** 按地址后缀或内容魔数给保存文件挑扩展名。 */
    private static String extOf(String url, byte[] b) {
        String ext = extFromUrl(url);
        if (ext != null) return ext;
        if (b.length >= 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') {
            return ".png";
        }
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) return ".jpg";
        if (b.length >= 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F') return ".gif";
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return ".webp";
        if (b.length >= 2 && b[0] == 'B' && b[1] == 'M') return ".bmp";
        return ".jpg";
    }

    private static String extFromUrl(String url) {
        if (url == null) return null;
        String s = url;
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        int hash = s.indexOf('#');
        if (hash >= 0) s = s.substring(0, hash);
        int slash = s.lastIndexOf('/');
        String name = slash >= 0 ? s.substring(slash + 1) : s;
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return null;
        String ext = name.substring(dot + 1).toLowerCase(Locale.US);
        if ("jpg".equals(ext) || "jpeg".equals(ext)) return ".jpg";
        if ("png".equals(ext) || "gif".equals(ext) || "webp".equals(ext)
                || "bmp".equals(ext) || "svg".equals(ext)) {
            return "." + ext;
        }
        return null;
    }
}
