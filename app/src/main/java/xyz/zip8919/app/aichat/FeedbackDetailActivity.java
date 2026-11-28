package xyz.zip8919.app.aichat;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 反馈详情。数据来自反馈中心的公开详情接口，只有标题、类型、状态、摘要、正文、
 * 版本与附件——联系方式、批注、备注属于管理员信息，客户端拿不到也不需要拿到。
 *
 * <p>附件是签名链接（30 天有效）。点「预览」交给应用已有的查看器
 * （{@link ViewerController}）：图片带缩放/旋转/背景/导出与上下条，文本按后缀高亮、
 * 可切渲染；PDF 等查看器渲染不了的，点「下载」交系统应用打开。
 */
public class FeedbackDetailActivity extends ThemedActivity {

    private static final String TAG = "FeedbackDetailActivity";

    /** 反馈编号。列表页与提交成功弹窗都通过它启动本页。 */
    static final String EXTRA_ID = "feedback_id";

    private TextView loadingView;
    private View contentView;
    private TextView titleView;
    private TextView typeView;
    private TextView statusView;
    private TextView metaView;
    private TextView summaryLabel;
    private TextView summaryView;
    private TextView bodyView;
    private TextView remarkLabel;
    private TextView remarkView;
    private LinearLayout attachmentsBox;
    private TextView attachmentsHint;

    private String feedbackId;

    /** 与聊天页同一个查看器：图片、文本的预览都复用它，不再维护第二套。 */
    private ViewerController viewer;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_feedback_detail);
        viewer = new ViewerController(this);

        loadingView = (TextView) findViewById(R.id.detail_loading);
        contentView = findViewById(R.id.detail_content);
        titleView = (TextView) findViewById(R.id.detail_title);
        typeView = (TextView) findViewById(R.id.detail_type);
        statusView = (TextView) findViewById(R.id.detail_status);
        metaView = (TextView) findViewById(R.id.detail_meta);
        summaryLabel = (TextView) findViewById(R.id.detail_summary_label);
        summaryView = (TextView) findViewById(R.id.detail_summary);
        bodyView = (TextView) findViewById(R.id.detail_body);
        remarkLabel = (TextView) findViewById(R.id.detail_remark_label);
        remarkView = (TextView) findViewById(R.id.detail_remark);
        attachmentsBox = (LinearLayout) findViewById(R.id.detail_attachments);
        attachmentsHint = (TextView) findViewById(R.id.detail_attachments_hint);

        findViewById(R.id.detail_back).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                finish();
            }
        });

        feedbackId = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_ID);
        if (feedbackId == null || feedbackId.length() == 0) {
            showError(Strings.get(R.string.feedbackdetailactivity_012));
            return;
        }
        load();
    }

    private void load() {
        loadingView.setVisibility(View.VISIBLE);
        loadingView.setText(R.string.feedbackdetailactivity_009);
        contentView.setVisibility(View.GONE);

        FeedbackApi.detail(feedbackId, new FeedbackApi.Callback() {
            public void onSuccess(JSONObject data) {
                JSONObject item = data.optJSONObject("item");
                if (item == null) {
                    showError(Strings.get(R.string.feedbackdetailactivity_012));
                    return;
                }
                render(item);
            }

            public void onError(String message) {
                showError(message);
            }
        });
    }

    private void showError(String message) {
        loadingView.setVisibility(View.VISIBLE);
        loadingView.setText(Strings.get(R.string.feedbackdetailactivity_010, message));
        contentView.setVisibility(View.GONE);
    }

    private void render(JSONObject item) {
        loadingView.setVisibility(View.GONE);
        contentView.setVisibility(View.VISIBLE);

        titleView.setText(item.optString("title"));

        String typeText = item.optString("typeText");
        typeView.setText(typeText);
        typeView.setVisibility(typeText.length() == 0 ? View.GONE : View.VISIBLE);

        String statusText = item.optString("reviewStatusText");
        statusView.setText(statusText);
        statusView.setTextColor(FeedbackUi.toneColor(this, item.optString("reviewTone")));
        statusView.setVisibility(statusText.length() == 0 ? View.GONE : View.VISIBLE);

        String id = item.optString("id");
        String time = item.optString("createdAt");
        String version = item.optString("appVersion");
        String nickname = item.optString("nicknameText");
        StringBuilder meta = new StringBuilder();
        meta.append(Strings.get(R.string.feedbackdetailactivity_016)).append(' ')
                .append(nickname.length() == 0
                        ? Strings.get(R.string.feedbackdetailactivity_017) : nickname);
        meta.append('\n').append(Strings.get(R.string.feedbackdetailactivity_003)).append(' ').append(id);
        meta.append('\n').append(Strings.get(R.string.feedbackdetailactivity_004)).append(' ')
                .append(time.length() == 0 ? Strings.get(R.string.feedbackdetailactivity_012) : time);
        if (version.length() > 0) {
            meta.append('\n').append(Strings.get(R.string.feedbackdetailactivity_005))
                    .append(' ').append(version);
        }
        metaView.setText(meta.toString());

        String body = item.optString("body");
        bodyView.setText(body.length() == 0
                ? Strings.get(R.string.feedbackdetailactivity_012) : body);

        // 摘要与正文重复时不再单列一块：AI 生成摘要失败会退回正文首段，重复展示只是噪音
        String summary = item.optString("summary");
        boolean hasSummary = summary.length() > 0 && !summary.equals(body);
        boolean pending = "pending".equals(item.optString("summaryState"));
        summaryLabel.setVisibility(hasSummary || pending ? View.VISIBLE : View.GONE);
        summaryView.setVisibility(hasSummary || pending ? View.VISIBLE : View.GONE);
        if (hasSummary) {
            summaryView.setText(summary);
        } else if (pending) {
            summaryView.setText(R.string.feedbackdetailactivity_019);
        }

        // 备注由管理员填写且对所有人可见，放在正文之后单独一块
        String remark = item.optString("remark");
        remarkLabel.setVisibility(remark.length() == 0 ? View.GONE : View.VISIBLE);
        remarkView.setVisibility(remark.length() == 0 ? View.GONE : View.VISIBLE);
        if (remark.length() > 0) remarkView.setText(remark);

        renderAttachments(item.optJSONArray("attachments"));
    }

    private void renderAttachments(JSONArray attachments) {
        attachmentsBox.removeAllViews();
        int count = attachments == null ? 0 : attachments.length();

        if (count == 0) {
            attachmentsHint.setVisibility(View.VISIBLE);
            attachmentsHint.setText(R.string.feedbackdetailactivity_014);
            return;
        }

        final java.util.List<AttachmentViewer.Item> parsed = AttachmentViewer.parse(attachments);
        for (int i = 0; i < count; i++) {
            JSONObject a = attachments.optJSONObject(i);
            if (a == null) continue;
            final String url = a.optString("url");
            String name = requireName(a.optString("name"), i);
            String sizeText = a.optString("sizeText");
            final AttachmentViewer.Item start = findItem(parsed, url);
            final boolean inApp = start != null && canPreview(start);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(8), 0, dp(8));
            row.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            ImageView icon = new ImageView(this);
            // 与选择器同一套图标，尺寸也取 FileIcons 的基准，反馈里看到的和勾选时一致
            icon.setImageDrawable(FileIcons.of(this, name));
            icon.setContentDescription(null);
            int iconPx = dp(FileIcons.SIZE_DP);
            row.addView(icon, new LinearLayout.LayoutParams(iconPx, iconPx));

            LinearLayout textBox = new LinearLayout(this);
            textBox.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams boxLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            boxLp.leftMargin = dp(8);
            row.addView(textBox, boxLp);

            TextView label = new TextView(this);
            label.setTextSize(13);
            // 资源色在深色主题下会被重着色成浅色；这里按 token 取色，深色下同样清楚
            label.setTextColor(ThemeTokens.get(this, ThemeTokens.AC_TEXT));
            label.setSingleLine(true);
            label.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            label.setText(name);
            textBox.addView(label);

            if (sizeText.length() > 0) {
                TextView size = new TextView(this);
                size.setTextSize(11);
                size.setTextColor(ThemeTokens.get(this, ThemeTokens.AC_TEXT_SECONDARY));
                size.setText(sizeText);
                textBox.addView(size);
            }

            TextView preview = new TextView(this);
            preview.setTextSize(13);
            preview.setTextColor(getResources().getColor(R.color.primary));
            preview.setPadding(dp(6), dp(6), dp(6), dp(6));
            preview.setText(inApp ? R.string.feedbackdetailactivity_020 : R.string.feedbackdetailactivity_021);
            // 类型认不出来（后缀陌生或没有后缀）的附件按纯文本打开：日志、配置这类文件
            // 往往没有标准后缀，直接丢给系统应用反而没人能打开。PDF 仍交给系统，
            // 按文本打开会是一屏乱码
            final AttachmentViewer.Item asText =
                    (start != null && !inApp && !AttachmentViewer.Kind.PDF.equals(start.kind))
                            ? asTextItem(start) : null;
            if (asText != null) preview.setText(R.string.feedbackdetailactivity_020);
            row.addView(preview);

            TextView download = new TextView(this);
            download.setTextSize(13);
            download.setTextColor(getResources().getColor(R.color.text_secondary));
            download.setPadding(dp(6), dp(6), 0, dp(6));
            download.setText(R.string.feedbackdetailactivity_021);
            // 能预览的才需要并排一个「下载」；不能预览时前面那个按钮就是「打开」
            download.setVisibility((inApp || asText != null) ? View.VISIBLE : View.GONE);
            row.addView(download);

            preview.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (start == null) {
                        openUrl(url);
                        return;
                    }
                    AttachmentViewer.Item target = asText != null ? asText : start;
                    AttachmentViewer.open(FeedbackDetailActivity.this, viewer, parsed, target,
                            new AttachmentViewer.Fallback() {
                                public void openWithSystem(String target) {
                                    openUrl(target);
                                }
                            });
                }
            });
            download.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    openUrl(url);
                }
            });
            attachmentsBox.addView(row);
        }

        attachmentsHint.setVisibility(View.VISIBLE);
        attachmentsHint.setText(R.string.feedbackdetailactivity_011);
    }

    /** 按地址在解析结果里定位：列表顺序变了也不会错位。 */
    private static AttachmentViewer.Item findItem(java.util.List<AttachmentViewer.Item> items,
                                                  String url) {
        if (items == null || url == null || url.length() == 0) return null;
        for (int i = 0; i < items.size(); i++) {
            if (url.equals(items.get(i).url)) return items.get(i);
        }
        return null;
    }

    /**
     * 这条附件能不能在应用内看。
     *
     * <p>老反馈里的附件可能没有 {@code kind}，接口也没给 sizeText；早期版本在这里
     * 直接拿 {@code kind} 判断，缺字段时一律被当成「看不了」，表现为「点了只能下载」。
     * 现在交给 {@link AttachmentViewer.Item} 按后缀补齐后再判断。
     */
    private static boolean canPreview(AttachmentViewer.Item item) {
        if (item == null) return false;
        String kind = item.kind;
        if (kind == null || kind.length() == 0) {
            kind = AttachmentViewer.guessKind(item.name);
        }
        return AttachmentViewer.canPreview(kind);
    }

    /** 附件名缺失时用序号兜底，避免整行只剩一个下载按钮。 */
    private static String requireName(String name, int index) {
        if (name != null && name.length() > 0) return name;
        return Strings.get(R.string.feedbackdetailactivity_026, index + 1);
    }

    /** 按纯文本打开时用的替身：名称与类型都改成文本，查看器不必再猜走哪条路。 */
    private static AttachmentViewer.Item asTextItem(AttachmentViewer.Item src) {
        return new AttachmentViewer.Item(src.name, src.sizeText, src.url,
                AttachmentViewer.Kind.TEXT);
    }

    @Override
    protected void onDestroy() {
        // 查看器持有 WebView 与对话框，页面退出时一并销毁，避免泄漏
        if (viewer != null) {
            viewer.destroy();
            viewer = null;
        }
        super.onDestroy();
    }

    private void openUrl(String url) {
        if (url == null || url.length() == 0) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException e) {
            LogUtil.w(TAG, "openUrl failed: %s", e.getMessage());
            AcToast.show(this, Strings.get(R.string.feedbackdetailactivity_013));
        } catch (Exception e) {
            LogUtil.w(TAG, "openUrl error: %s", e.getMessage());
            AcToast.show(this, Strings.get(R.string.feedbackdetailactivity_013));
        }
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }
}
