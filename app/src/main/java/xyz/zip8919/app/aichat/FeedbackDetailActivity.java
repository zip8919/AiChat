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

    /** 补充页提交成功后回传，本页据此重新拉一次详情。 */
    private static final int REQ_SUPPLEMENT = 3001;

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
    private LinearLayout supplementsBox;
    private TextView supplementButton;

    private String feedbackId;
    /** 本机设备标识：详情接口带上它才会回答「这条是不是你提交的」。 */
    private String deviceId;

    /** 与聊天页同一个查看器：图片、文本的预览都复用它，不再维护第二套。 */
    private ViewerController viewer;

    /** 行尾转圈的标记；同一行只挂一个。 */
    private static final String OPENING_SPIN_TAG = "ac_opening_spin";
    /** 转圈最多挂多久：打开卡住时不能一直转，到点恢复，失败另有提示。 */
    private static final int OPENING_TIMEOUT_MS = 8000;
    /** 下载看门狗比兜底早一步：请求真卡住时先收，失败提示随后到。 */
    private static final int OPENING_WATCHDOG_MS = 6000;

    /**
     * 当前正在转圈的那一行。
     *
     * <p>一次只服务一个操作：点了别的行，旧圈先收、新行立刻挂上。留着两行同时转，
     * 两个查看器会叠在一起，先后顺序也说不清。
     */
    private LinearLayout openingRow;
    /** 这一行的三个计时器。换行或收圈按引用撤掉，不会把别人的定时留在队列里。 */
    private Runnable openingTimeout;
    private Runnable openingWatchdog;
    private Runnable openingSettle;
    /** 本页是否在最前面：定时兜底只在前台时收尾才有意义。 */
    private boolean resumed;

    /**
     * 本页起的其它页面（主题预览、系统打开附件）退出时，撤掉打开中的转圈。
     *
     * <p>转圈要一直挂到「对方真的接手」为止，不靠定时去猜：对方退出（看过预览
     * 回来、系统应用一进来就关掉）是唯一能确定的收尾信号。
     */
    private final android.app.Application.ActivityLifecycleCallbacks activityWatcher =
            new android.app.Application.ActivityLifecycleCallbacks() {
                public void onActivityCreated(android.app.Activity activity, Bundle saved) { }

                public void onActivityStarted(android.app.Activity activity) { }

                public void onActivityResumed(android.app.Activity activity) {
                    if (activity != null && activity != FeedbackDetailActivity.this) {
                        releaseOpeningOnReturn(activity);
                    }
                }

                public void onActivityPaused(android.app.Activity activity) { }

                public void onActivityStopped(android.app.Activity activity) {
                    if (activity == FeedbackDetailActivity.this) resumed = false;
                }

                public void onActivitySaveInstanceState(android.app.Activity activity, Bundle out) { }

                public void onActivityDestroyed(android.app.Activity activity) {
                    if (activity == null || activity == FeedbackDetailActivity.this) return;
                    // 系统应用一进去就关掉时不会有 ActivityResult，销毁这一个是最后的机会
                    releaseOpeningOnReturn(activity);
                }
            };

    /** 下载自身的看门狗：请求还没回来时转圈一直挂，真卡住了才由它收，见 {@link #markOpening}。 */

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
        supplementsBox = (LinearLayout) findViewById(R.id.detail_supplements);
        supplementButton = (TextView) findViewById(R.id.detail_supplement);

        findViewById(R.id.detail_back).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                finish();
            }
        });

        supplementButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Intent intent = new Intent(FeedbackDetailActivity.this, FeedbackSupplementActivity.class);
                intent.putExtra(EXTRA_ID, feedbackId);
                startActivityForResult(intent, REQ_SUPPLEMENT);
            }
        });

        feedbackId = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_ID);
        if (feedbackId == null || feedbackId.length() == 0) {
            showError(Strings.get(R.string.feedbackdetailactivity_012));
            return;
        }
        deviceId = DeviceId.get(this);
        load();
    }

    /** 补充提交成功：退回本页要把新补的内容显示出来，不能还停在旧快照上。 */
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_SUPPLEMENT && resultCode == RESULT_OK) load();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        getApplication().registerActivityLifecycleCallbacks(activityWatcher);
        // 返回时本页与预览页常被同一段生命周期回调先后叫醒：本页回到前台还挂着转圈，
        // 说明对方已经退出，收掉；预览页这边多半已经开好、只是还没 resume，由监听器收。
        releaseOpeningOnReturn(this);
    }

    /**
     * 本页看不见时把转圈收掉：回来看到的应该是一行原样的附件，不是一圈死的。
     * {@code isChangingConfigurations} 说明是主题 / 换肤重建，稍后整页重绘，不动。
     */
    @Override
    protected void onPause() {
        if (!isChangingConfigurations()) {
            resumed = false;
            restoreOpeningRow();
        }
        super.onPause();
    }

    private void load() {
        loadingView.setVisibility(View.VISIBLE);
        loadingView.setText(R.string.feedbackdetailactivity_009);
        contentView.setVisibility(View.GONE);

        FeedbackApi.detail(feedbackId, deviceId, new FeedbackApi.Callback() {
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

        renderAttachments(item.optJSONArray("attachments"), body);

        // 只有本机提交的反馈才给补充入口：别人的反馈连按钮都不出现，
        // 比点了之后被服务端拒绝更清楚
        supplementButton.setVisibility(item.optBoolean("mine", false) ? View.VISIBLE : View.GONE);
        renderSupplements(item.optJSONArray("supplements"));
    }

    /**
     * 渲染补充记录：按时间排在附件之后，每条带序号与时间、正文、自己的附件。
     *
     * <p>补充的附件复用主附件的行渲染，预览、下载、主题包识别全部一致；
     * 预览的上下条只在这一次补充的附件里翻，不会串到主附件。
     */
    private void renderSupplements(JSONArray supplements) {
        supplementsBox.removeAllViews();
        int count = supplements == null ? 0 : supplements.length();
        if (count == 0) return;

        TextView label = new TextView(this);
        label.setTextSize(13);
        label.setTextColor(ThemeTokens.get(this, ThemeTokens.AC_TEXT));
        label.setTypeface(label.getTypeface(), android.graphics.Typeface.BOLD);
        label.setPadding(0, dp(16), 0, dp(4));
        label.setText(R.string.feedbackdetailactivity_031);
        supplementsBox.addView(label);

        for (int i = 0; i < count; i++) {
            JSONObject s = supplements.optJSONObject(i);
            if (s == null) continue;

            TextView head = new TextView(this);
            head.setTextSize(11);
            head.setTextColor(ThemeTokens.get(this, ThemeTokens.AC_TEXT_SECONDARY));
            head.setPadding(0, dp(10), 0, dp(4));
            head.setText(Strings.get(R.string.feedbackdetailactivity_032,
                    i + 1, s.optString("createdAt")));
            supplementsBox.addView(head);

            String text = s.optString("body");
            TextView body = new TextView(this);
            body.setTextSize(14);
            body.setTextColor(ThemeTokens.get(this, ThemeTokens.AC_TEXT));
            body.setLineSpacing(dp(3), 1f);
            // 动态建的视图赶不上 ThemeRecolor 的整树遍历，颜色一律按当前 token 现取，
            // 深色与自定义主题下才不会出现浅底白字
            android.graphics.drawable.GradientDrawable shape = new android.graphics.drawable.GradientDrawable();
            shape.setColor(ThemeTokens.get(this, ThemeTokens.AC_SURFACE));
            shape.setCornerRadius(dp(10));
            shape.setStroke(Math.max(dp(1), 1), ThemeTokens.get(this, ThemeTokens.AC_BORDER));
            body.setBackgroundDrawable(shape);
            body.setPadding(dp(12), dp(12), dp(12), dp(12));
            body.setText(text.length() == 0
                    ? Strings.get(R.string.feedbackdetailactivity_033) : text);
            supplementsBox.addView(body);

            JSONArray atts = s.optJSONArray("attachments");
            if (atts != null && atts.length() > 0) {
                LinearLayout box = new LinearLayout(this);
                box.setOrientation(LinearLayout.VERTICAL);
                supplementsBox.addView(box);
                addAttachmentRows(box, atts, text);
            }
        }
    }

    /**
     * @param feedbackBody 整条反馈的正文。附件里没带原文（老反馈、或接口只回地址）时，
     *                     正文里往往就是主题包的全文——那是用户从「复制主题」粘进来的。
     */
    private void renderAttachments(JSONArray attachments, String feedbackBody) {
        attachmentsBox.removeAllViews();
        int count = attachments == null ? 0 : attachments.length();

        if (count == 0) {
            attachmentsHint.setVisibility(View.VISIBLE);
            attachmentsHint.setText(R.string.feedbackdetailactivity_014);
            return;
        }

        addAttachmentRows(attachmentsBox, attachments, feedbackBody);
        attachmentsHint.setVisibility(View.VISIBLE);
        attachmentsHint.setText(R.string.feedbackdetailactivity_011);
    }

    /**
     * 把一组附件排进容器：图标、名称、大小、预览与下载。
     * 主附件与每次补充的附件共用这一套，行为一致。
     */
    private void addAttachmentRows(final LinearLayout box, JSONArray attachments, String feedbackBody) {
        final java.util.List<AttachmentViewer.Item> parsed = AttachmentViewer.parse(attachments);
        for (int i = 0; i < attachments.length(); i++) {
            JSONObject a = attachments.optJSONObject(i);
            if (a == null) continue;
            final String url = a.optString("url");
            String name = requireName(a.optString("name"), i);
            String sizeText = a.optString("sizeText");
            final AttachmentViewer.Item start = findItem(parsed, url);
            // 主题包在任何一步判定的口径都要一致：后缀认、内容认，且不看接口给的 kind
            final boolean themeFile = isThemeFile(start, name);
            if (start != null && themeFile) start.markTheme();
            // 主题包的内容可能就在附件字段、本机同名主题或反馈正文里，提前解析出来交给预览，
            // 免得再去网络取一遍（取回来往往还是空的）
            final Theme inlineTheme = themeFile ? themeOf(a, feedbackBody) : null;
            final boolean inApp = themeFile
                    ? true
                    : (start != null && canPreview(start));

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
            label.setText(TextKit.oneLine(name));
            textBox.addView(label);

            if (sizeText.length() > 0) {
                TextView size = new TextView(this);
                size.setTextSize(11);
                size.setTextColor(ThemeTokens.get(this, ThemeTokens.AC_TEXT_SECONDARY));
                size.setText(sizeText);
                textBox.addView(size);
            }

            // 主题包不是「一个文件」而是一套外观：只写文件名，谁也看不出它是什么。
            // 这里补上主题自己的名称、作者与简介。
            if (themeFile || inlineTheme != null) {
                addThemeMeta(textBox, inlineTheme);
            }

            TextView preview = new TextView(this);
            preview.setTextSize(13);
            preview.setTextColor(getResources().getColor(R.color.primary));
            preview.setPadding(dp(6), dp(6), dp(6), dp(6));
            preview.setText(inApp ? R.string.feedbackdetailactivity_020 : R.string.feedbackdetailactivity_021);
            // 类型认不出来（后缀陌生或没有后缀）的附件按纯文本打开：日志、配置这类文件
            // 往往没有标准后缀，直接丢给系统应用反而没人能打开。PDF 仍交给系统，
            // 按文本打开会是一屏乱码。主题包也不能当文本读——原始文件是二进制，
            // 走预览接口又拿回空字符串，那正是「点预览显示空文件」的由来
            final AttachmentViewer.Item asText =
                    (start != null && !inApp && !themeFile
                            && !AttachmentViewer.Kind.PDF.equals(start.kind))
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

            final LinearLayout thisRow = row;
            preview.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    // 这一行正在转圈：同一次打开还没回来，连点不再发一次，
                    // 否则两个查看器会先后叠上来
                    if (openingRow == thisRow) return;
                    AttachmentViewer.Item target = asText != null ? asText : start;
                    // 主题包按内容/后缀认出来的（start 为 null）也要能打开：先前只在这里
                    // 临时建一份，附件列表里没有它，点开什么都没发生。
                    if (target == null && themeFile) {
                        target = new AttachmentViewer.Item(name, sizeText, url,
                                AttachmentViewer.Kind.THEME);
                    }
                    // 图片要下载后再解码，主题包要解压校验，文字附件要等预览接口：
                    // 点下去到画面出现之间没有任何变化，先把这一行转起来
                    markOpening(thisRow);
                    if (target == null) {
                        // 地址在解析结果里没对上（类型信息缺失）：交系统打开，不在这里猜
                        if (!openUrl(url)) restoreOpeningRow(thisRow);
                        return;
                    }
                    AttachmentViewer.open(FeedbackDetailActivity.this, viewer, parsed, target,
                            inlineTheme,
                            new AttachmentViewer.Fallback() {
                                public void openWithSystem(String target) {
                                    // 交给系统后本页会被盖住，onPause 收圈；
                                    // 没有应用能接时当场收起，别让圈空转
                                    if (!openUrl(target)) restoreOpeningRow(thisRow);
                                }
                            },
                            new AttachmentViewer.Handoff() {
                                public void onDataReady() {
                                    armOpeningSettle(thisRow);
                                }
                            });
                }
            });
            download.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    // 下载同样要等：交给系统后由 onPause 收圈，接不住就当场收
                    markOpening(thisRow);
                    if (!openUrl(url)) restoreOpeningRow(thisRow);
                }
            });
            box.addView(row);
        }
    }

    /**
     * 主题附件补两行说明：主题名 + 作者，以及简介。
     *
     * <p>优先读附件里带的原文（{@code text} 字段）；没有就退回反馈正文里找——
     * 用户常把主题全文直接粘进正文。两处都拿不到就只留文件名，不硬造内容。
     */
    private void addThemeMeta(LinearLayout box, Theme t) {
        if (t == null) return;

        String name = t.name == null ? "" : t.name.trim();
        String author = t.author == null ? "" : t.author.trim();
        if (name.length() > 0 || author.length() > 0) {
            TextView head = new TextView(this);
            head.setTextSize(12);
            head.setTextColor(ThemeTokens.get(this, ThemeTokens.AC_TEXT_SECONDARY));
            if (name.length() > 0 && author.length() > 0) {
                head.setText(Strings.get(R.string.feedbackdetailactivity_028, name, author));
            } else if (name.length() > 0) {
                head.setText(name);
            } else {
                head.setText(Strings.get(R.string.feedbackdetailactivity_029, author));
            }
            box.addView(head);
        }

        String desc = t.description == null ? "" : t.description.trim();
        if (desc.length() > 0) {
            TextView intro = new TextView(this);
            intro.setTextSize(12);
            intro.setTextColor(ThemeTokens.get(this, ThemeTokens.AC_TEXT_SECONDARY));
            intro.setText(desc);
            // 简介最多两行，其余在主题预览里看
            intro.setMaxLines(2);
            intro.setEllipsize(TextUtils.TruncateAt.END);
            box.addView(intro);
        }
    }

    /** 后缀就是主题包（大小写都认）：这类附件一律按主题处理，不按普通文件。 */
    private static boolean isThemeFile(AttachmentViewer.Item item, String name) {
        if (item != null && item.isTheme()) return true;
        String n = (name == null ? "" : name).toLowerCase();
        return n.endsWith(AttachmentViewer.THEME_SUFFIX);
    }

    /**
     * 主题附件里能解析出的主题。
     *
     * <p>三级取值，任一命中就用它：附件自带的原文（有的接口会回全文）、
     * 本机同名主题（附件名就是主题 id）、反馈正文里粘的主题全文。
     * 都拿不到时返回 null，正文里用来辨认名字与说明的文字识别也交给它兜一次底。
     */
    private static Theme themeOf(JSONObject attachment, String feedbackBody) {
        if (attachment != null) {
            String text = attachment.optString("text");
            Theme t = ThemeRepository.getInstance().fromValidated(text);
            if (t == null) t = AttachmentViewer.themeFromText(text);
            if (t != null) return t;
            Theme local = localThemeOf(attachment.optString("name"));
            if (local != null) return local;
        }
        Theme t = AttachmentViewer.themeFromText(feedbackBody);
        if (t != null) return t;
        // 正文里没有主题全文时，退一步认文字里的名字与说明
        return AttachmentViewer.themeMetaFromText(feedbackBody);
    }

    /**
     * 附件名就是主题 id 时，直接读本机那份：文件名 {@code <id>.actheme} 与主题目录里的
     * 命名规则一致，自己反馈时附上的往往就是本机主题，名称与说明现成可读。
     */
    private static Theme localThemeOf(String fileName) {
        String n = fileName == null ? "" : fileName.trim();
        if (!n.toLowerCase().endsWith(AttachmentViewer.THEME_SUFFIX)) return null;
        String id = n.substring(0, n.length() - AttachmentViewer.THEME_SUFFIX.length());
        if (id.length() == 0) return null;
        Theme t = ThemeRepository.getInstance().find(id);
        return t == null ? null : t;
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
        // 主题包按后缀认，不看 kind：服务端只给得出 other / 老附件干脆没有这个字段
        if (item.isTheme()) return true;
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
        restoreOpeningRow();
        // 查看器持有 WebView 与对话框，页面退出时一并销毁，避免泄漏
        if (viewer != null) {
            viewer.destroy();
            viewer = null;
        }
        super.onDestroy();
    }

    /**
     * 交给系统应用打开。
     *
     * @return 是否真的交了出去。没交出去（地址为空、没有应用能接）时调用方要收掉转圈，
     *         否则这一行会转到兜底那 8 秒，看起来像「点了没反应还一直在转」。
     */
    private boolean openUrl(String url) {
        if (url == null || url.length() == 0) return false;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            return true;
        } catch (ActivityNotFoundException e) {
            LogUtil.w(TAG, "openUrl failed: %s", e.getMessage());
            AcToast.show(this, Strings.get(R.string.feedbackdetailactivity_013));
        } catch (Exception e) {
            LogUtil.w(TAG, "openUrl error: %s", e.getMessage());
            AcToast.show(this, Strings.get(R.string.feedbackdetailactivity_013));
        }
        return false;
    }

    /**
     * 附件行的「正在打开」状态：行尾补一个转圈。
     *
     * <p>反馈附件在服务端，点开要先下载；主题包还得解压、校验、落临时文件。
     * 这段时间页面上原本没有任何变化，用户会以为「预览」这个入口坏了。
     * 只在行尾追加一个转圈，不动文字与布局。
     *
     * <p>什么时候收（任何一条先到就收，收完不复发，且只收发起时的那一行）：
     * <ul>
     *   <li>内容到手、查看器要出画，由 {@link AttachmentViewer.Handoff#onDataReady()} 通知；</li>
     *   <li>对方退出（看过预览回来、系统应用一进来就关掉），由 {@link #activityWatcher} 收；</li>
     *   <li>本页被盖住；</li>
     *   <li>打开与下载都等不到接手，由看门狗或兜底收。</li>
     * </ul>
     *
     * <p>点了别的行时旧圈先收、新行立刻挂上，不能只收不挂：那会变成「点哪一行都没反应」。
     * 同一行再点只把计时器推后，圈不重建——先收再挂会闪一下，看起来像前一次失败。
     */
    private void markOpening(LinearLayout row) {
        if (row == null) return;
        if (openingRow == row) {
            // 这一行已经在转：只续命
            cancelOpeningTimers();
        } else {
            restoreOpeningRow();
            if (row.findViewWithTag(OPENING_SPIN_TAG) == null) {
                android.widget.ProgressBar pb = new android.widget.ProgressBar(this);
                pb.setTag(OPENING_SPIN_TAG);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(14), dp(14));
                lp.leftMargin = dp(6);
                lp.gravity = android.view.Gravity.CENTER_VERTICAL;
                row.addView(pb, lp);
            }
            openingRow = row;
        }
        armOpeningTimers(row);
    }

    /** 按这一行重建两个计时器：兜底只管前台，看门狗管打开卡在网络上。 */
    private void armOpeningTimers(final LinearLayout row) {
        cancelOpeningTimers();
        openingTimeout = new Runnable() {
            public void run() {
                if (row != openingRow) return;
                if (!resumed) return;
                restoreOpeningRow();
            }
        };
        openingWatchdog = new Runnable() {
            public void run() {
                if (row != openingRow) return;
                restoreOpeningRow();
            }
        };
        row.postDelayed(openingTimeout, OPENING_TIMEOUT_MS);
        row.postDelayed(openingWatchdog, OPENING_WATCHDOG_MS);
    }

    /** 撤掉当前行的三个计时器。换行与收圈都走这里，避免旧定时落到新行上。 */
    private void cancelOpeningTimers() {
        LinearLayout row = openingRow;
        if (row != null) {
            if (openingTimeout != null) row.removeCallbacks(openingTimeout);
            if (openingWatchdog != null) row.removeCallbacks(openingWatchdog);
            if (openingSettle != null) row.removeCallbacks(openingSettle);
        }
        openingTimeout = null;
        openingWatchdog = null;
        openingSettle = null;
    }

    /** 收掉当前行的转圈。重复调用无副作用。 */
    private void restoreOpeningRow() {
        LinearLayout row = openingRow;
        cancelOpeningTimers();
        openingRow = null;
        if (row == null) return;
        View spin = row.findViewWithTag(OPENING_SPIN_TAG);
        if (spin != null && spin.getParent() == row) row.removeView(spin);
    }

    /**
     * 只收指定行的圈。
     *
     * <p>打开是一条异步链，回来时用户可能已经点了别的行。迟到的这一路如果直接收，
     * 收掉的是别人刚挂上的圈——「点哪里都转不出来」就是这么来的。
     */
    private void restoreOpeningRow(LinearLayout row) {
        if (row != null && row == openingRow) restoreOpeningRow();
    }

    /**
     * 附件内容已经取到（或确认取不到）、查看器正要出画：下一帧就收。
     *
     * <p>{@link AttachmentViewer.Handoff#onDataReady()} 是在弹查看器之前叫的，
     * 当帧撤圈会让行先闪一下空白；让出一帧，弹窗已经盖上来，撤圈落在弹窗后面。
     */
    private void armOpeningSettle(final LinearLayout row) {
        if (row == null || row != openingRow) return;
        if (openingWatchdog != null) row.removeCallbacks(openingWatchdog);
        if (openingSettle != null) row.removeCallbacks(openingSettle);
        openingSettle = new Runnable() {
            public void run() {
                if (row != openingRow) return;
                restoreOpeningRow();
            }
        };
        row.post(openingSettle);
    }

    /**
     * 本页起的活动回来了（预览页看完退出、系统应用一进来就关掉）：转圈没有理由再挂。
     *
     * <p>只认本页起的活动，本页自己重绘不算；两边都是任务根时说明用户在往回退，
     * 这时行会随页面销毁，同样留不住。
     */
    private void releaseOpeningOnReturn(android.app.Activity activity) {
        if (openingRow == null || activity == null) return;
        if (isFinishing()) return;
        if (activity.isTaskRoot() && isTaskRoot()) return;
        restoreOpeningRow();
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }
}
