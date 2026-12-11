package xyz.zip8919.app.aichat;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 图片搜索结果的序号管理。
 *
 * <p><b>要解决的问题</b>：图片搜索返回 N 张图，模型回答里说「第一张是 B、第二张是 D」。
 * 错位的来源有两处，都在「序号」与「图」之间没有绑定：
 * <ul>
 *   <li>网页上的序号从 1 开始，数组下标从 0 开始，模型按看到的顺序数，用户按点开的顺序对；</li>
 *   <li>更多模态注入最多只带前几张图，其余只留链接，模型仍按「全部结果」计数。</li>
 * </ul>
 * 所以这里给每张图发一个固定的 <b>P编号</b>（P1、P2…），同一轮里增补下载也不会重排，
 * 工具结果、发给模型的图片说明、界面卡片三处用的是同一个号。
 *
 * <p><b>为什么单独成类</b>：只处理字符串与 {@code org.json}，不碰 Android 运行时，
 * 能在本地 JVM 里直接断言（见 AGENTS.md §11.5）。
 */
final class ImageNumerals {

    /** 工具结果里给模型的点名规则，越短越好：这段会进每一次续聊的上下文。 */
    static String refRule() {
        return Strings.get(R.string.toolexecutor_005);
    }

    /** 发给模型的图片说明：哪张图对应哪个编号。 */
    static String injectOrder() {
        return Strings.get(R.string.toolexecutor_004);
    }

    private ImageNumerals() {
    }

    /** 编号：从 1 开始的 P 号。越界按 1 处理，不让脏数据把卡片变成 P0。 */
    static String ref(int ordinal) {
        return "P" + (ordinal < 1 ? 1 : ordinal);
    }

    /**
     * 给一条工具结果补上编号与说明，原样保留其余字段。
     *
     * <p>已经在结果里的 {@code ref} 优先（同一轮增补时编号不变），缺的按位置补。
     * 单次结果的第一张永远是 P1；同一轮继续搜索时 {@link #collect} 接着往后编号。
     * 返回新串；解析不了就原样返回，不拿异常去打断一次工具调用。
     */
    static String stamp(String toolResult, String toolName) {
        if (toolResult == null || toolResult.length() < 2) return toolResult;
        if (!WebSearchTool.TOOL_IMAGE.equals(toolName)) return toolResult;
        try {
            JSONObject json = new JSONObject(toolResult);
            JSONArray images = json.optJSONArray("images");
            if (images == null || images.length() == 0) return toolResult;
            for (int i = 0; i < images.length(); i++) {
                JSONObject item = images.optJSONObject(i);
                if (item == null) continue;
                String existing = item.optString("ref", "").trim();
                if (existing.length() == 0) item.put("ref", ref(i + 1));
            }
            json.put("ref_rule", refRule());
            return json.toString();
        } catch (Exception e) {
            LogUtil.w("ImageNumerals", "stamp failed: %s", e.getMessage());
            return toolResult;
        }
    }

    /**
     * 把结果里的图片按 {@code ref} 去重拉平成有序列表，下标 0 对应编号 P 1。
     *
     * @param into 追加目标；同一轮第二次搜索时接着往后编号，不重排已有图片
     * @return 本次新增的条数
     */
    static int collect(JSONArray into, String toolResult) {
        if (into == null || toolResult == null || toolResult.length() < 2) return 0;
        JSONArray images;
        try {
            images = new JSONObject(toolResult).optJSONArray("images");
        } catch (Exception e) {
            return 0;
        }
        if (images == null) return 0;
        List<String> seen = new ArrayList<String>();
        for (int i = 0; i < into.length(); i++) {
            JSONObject o = into.optJSONObject(i);
            if (o != null) seen.add(o.optString("image_url", ""));
        }
        int added = 0;
        for (int i = 0; i < images.length(); i++) {
            JSONObject item = images.optJSONObject(i);
            if (item == null) continue;
            String url = item.optString("image_url", "");
            if (url.length() == 0 || seen.contains(url)) continue;
            seen.add(url);
            try {
                JSONObject row = new JSONObject();
                row.put("image_url", url);
                row.put("title", item.optString("title", ""));
                row.put("ref", ref(into.length() + 1));
                into.put(row);
                added++;
            } catch (Exception ignored) {
                // 单条写不进去不影响其余图片
            }
        }
        return added;
    }
}
