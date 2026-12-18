package xyz.zip8919.app.aichat;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 补充说明：给已经提交过的反馈追加内容与附件。
 *
 * <p>只出现在自己的反馈上（详情接口回 {@code mine}），标题、昵称、联系方式都不再填——
 * 那些在首提时已经定了，这里再改就等于偷偷改历史。提交走同一个反馈中心的补充接口，
 * 服务端按设备标识校验归属。
 *
 * <p>成功后 {@code setResult(RESULT_OK)} 并退出，详情页据此重新拉一次，补上的内容立刻可见。
 */
public class FeedbackSupplementActivity extends ThemedActivity {

    private static final String TAG = "FeedbackSupplementActivity";

    private static final int REQ_PICK = 2101;
    private static final int REQ_PICK_APP = 2102;

    private EditText bodyView;
    private Button pickButton;
    private Button pickAppButton;
    private Button submitButton;
    private LinearLayout filesBox;
    private TextView footnoteView;
    private TextView noticeView;

    private final List<FeedbackApi.UploadFile> files = new ArrayList<FeedbackApi.UploadFile>();
    private boolean busy = false;
    private String feedbackId;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_feedback_supplement);

        bodyView = (EditText) findViewById(R.id.supplement_body);
        pickButton = (Button) findViewById(R.id.supplement_pick);
        pickAppButton = (Button) findViewById(R.id.supplement_pick_app);
        submitButton = (Button) findViewById(R.id.supplement_submit);
        filesBox = (LinearLayout) findViewById(R.id.supplement_files);
        footnoteView = (TextView) findViewById(R.id.supplement_footnote);
        noticeView = (TextView) findViewById(R.id.supplement_notice);

        feedbackId = getIntent() == null ? null : getIntent().getStringExtra(FeedbackDetailActivity.EXTRA_ID);
        if (feedbackId == null || feedbackId.length() == 0) {
            AcToast.show(this, Strings.get(R.string.feedbackdetailactivity_012));
            finish();
            return;
        }

        findViewById(R.id.supplement_back).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (busy) {
                    AcToast.show(FeedbackSupplementActivity.this,
                            Strings.get(R.string.feedbacksupplementactivity_021));
                    return;
                }
                finish();
            }
        });
        pickButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!busy) pickFiles();
            }
        });
        pickAppButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!busy) pickAppFiles();
            }
        });
        submitButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (busy) {
                    AcToast.show(FeedbackSupplementActivity.this,
                            Strings.get(R.string.feedbacksupplementactivity_021));
                    return;
                }
                submit();
            }
        });

        refreshFiles();
    }

    // ------------------------------------------------------------ 选文件

    private void pickFiles() {
        if (files.size() >= FeedbackApi.MAX_FILES) {
            AcToast.show(this, Strings.get(R.string.feedbacksupplementactivity_015));
            return;
        }
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.setType("*/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(Intent.createChooser(intent,
                    Strings.get(R.string.feedbacksupplementactivity_008)), REQ_PICK);
        } catch (Exception e) {
            LogUtil.w(TAG, "pickFiles failed: %s", e.getMessage());
            AcToast.show(this, Strings.get(R.string.feedbacksupplementactivity_022));
        }
    }

    private void pickAppFiles() {
        if (files.size() >= FeedbackApi.MAX_FILES) {
            AcToast.show(this, Strings.get(R.string.feedbacksupplementactivity_015));
            return;
        }
        Intent intent = new Intent(this, FeedbackFilePickerActivity.class);
        intent.putExtra(FeedbackFilePickerActivity.EXTRA_SELECTED_COUNT, files.size());
        try {
            startActivityForResult(intent, REQ_PICK_APP);
        } catch (Exception e) {
            LogUtil.w(TAG, "pickAppFiles failed: %s", e.getMessage());
            AcToast.show(this, Strings.get(R.string.feedbacksupplementactivity_022));
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != Activity.RESULT_OK || data == null) return;
        if (requestCode == REQ_PICK) {
            addPickedUris(data);
        } else if (requestCode == REQ_PICK_APP) {
            addPickedAppFiles(data);
        }
    }

    private void addPickedUris(Intent data) {
        List<Uri> picked = new ArrayList<Uri>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri uri = clip.getItemAt(i).getUri();
                if (uri != null) picked.add(uri);
            }
        } else if (data.getData() != null) {
            picked.add(data.getData());
        }

        for (int i = 0; i < picked.size(); i++) {
            if (files.size() >= FeedbackApi.MAX_FILES) {
                AcToast.show(this, Strings.get(R.string.feedbacksupplementactivity_015));
                break;
            }
            Uri uri = picked.get(i);
            String name = displayName(uri);
            long size = displaySize(uri);
            if (size > FeedbackApi.MAX_FILE_BYTES) {
                AcToast.show(this, Strings.get(R.string.feedbacksupplementactivity_016, name));
                continue;
            }
            String mime = null;
            try {
                mime = getContentResolver().getType(uri);
            } catch (Exception e) {
                LogUtil.w(TAG, "getType failed: %s", e.getMessage());
            }
            files.add(new FeedbackApi.UploadFile(uri, name, size, mime));
        }
        refreshFiles();
    }

    private void addPickedAppFiles(Intent data) {
        ArrayList<String> paths = data.getStringArrayListExtra(FeedbackFilePickerActivity.EXTRA_PATHS);
        ArrayList<String> names = data.getStringArrayListExtra(FeedbackFilePickerActivity.EXTRA_NAMES);
        boolean[] masked = data.getBooleanArrayExtra(FeedbackFilePickerActivity.EXTRA_MASKED);
        if (paths == null) return;

        for (int i = 0; i < paths.size(); i++) {
            if (files.size() >= FeedbackApi.MAX_FILES) {
                AcToast.show(this, Strings.get(R.string.feedbacksupplementactivity_015));
                break;
            }
            File f = new File(paths.get(i));
            if (!f.isFile()) {
                AcToast.show(this, Strings.get(R.string.feedbacksupplementactivity_017));
                continue;
            }
            if (alreadyAttached(f)) continue;
            String name = names != null && i < names.size() ? names.get(i) : f.getName();
            long size = f.length();
            if (size > FeedbackApi.MAX_FILE_BYTES) {
                AcToast.show(this, Strings.get(R.string.feedbacksupplementactivity_016, name));
                deleteMaskedCopy(f);
                continue;
            }
            boolean isMasked = masked != null && i < masked.length && masked[i];
            files.add(new FeedbackApi.UploadFile(Uri.fromFile(f), name, size, null, isMasked));
        }
        refreshFiles();
    }

    private boolean alreadyAttached(File f) {
        Uri uri = Uri.fromFile(f);
        for (int i = 0; i < files.size(); i++) {
            if (uri.equals(files.get(i).uri)) return true;
        }
        return false;
    }

    /** 打码副本只服务这一次上传，移除或提交完就删掉，缓存里不留敏感文件的影子。 */
    private static void deleteMaskedCopy(File f) {
        if (f == null) return;
        String marker = File.separator + FeedbackFileSource.MASK_DIR + File.separator;
        if (f.getAbsolutePath().indexOf(marker) < 0) return;
        try {
            f.delete();
            File dir = f.getParentFile();
            if (dir != null) dir.delete();
        } catch (Exception ignored) {
        }
    }

    private void deleteMaskedCopies() {
        for (int i = 0; i < files.size(); i++) {
            if (files.get(i).masked) deleteMaskedCopy(new File(files.get(i).uri.getPath()));
        }
    }

    private String displayName(Uri uri) {
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String n = c.getString(idx);
                    if (n != null && n.length() > 0) return n;
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Exception ignored) {
                }
            }
        }
        String seg = uri.getLastPathSegment();
        return seg == null || seg.length() == 0 ? "file" : seg;
    }

    private long displaySize(Uri uri) {
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, new String[]{OpenableColumns.SIZE},
                    null, null, null);
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Exception ignored) {
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Exception ignored) {
                }
            }
        }
        return -1;
    }

    private void refreshFiles() {
        filesBox.removeAllViews();
        for (int i = 0; i < files.size(); i++) {
            filesBox.addView(buildFileRow(files.get(i), i));
        }
        footnoteView.setText(files.isEmpty()
                ? Strings.get(R.string.feedbacksupplementactivity_009)
                : Strings.get(R.string.feedbacksupplementactivity_020, files.size()));
    }

    private View buildFileRow(final FeedbackApi.UploadFile file, final int index) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));
        row.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView name = new TextView(this);
        name.setTextSize(13);
        name.setTextColor(ThemeTokens.get(this, ThemeTokens.AC_TEXT));
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        String size = file.size >= 0 ? Formatter.formatShortFileSize(this, file.size) : "";
        name.setText(TextKit.oneLine(size.length() == 0 ? file.name : file.name + "  " + size));
        row.addView(name, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 选了配置文件拿到的是打码副本，这里必须说清楚，别让人以为传的是原文
        if (file.masked) {
            TextView badge = new TextView(this);
            badge.setTextSize(10);
            badge.setTextColor(getResources().getColor(R.color.accent));
            badge.setPadding(dp(8), 0, 0, 0);
            badge.setText(R.string.feedbacksupplementactivity_018);
            row.addView(badge);
        }

        TextView remove = new TextView(this);
        remove.setTextSize(13);
        remove.setTextColor(getResources().getColor(R.color.primary));
        remove.setPadding(dp(10), dp(4), 0, dp(4));
        remove.setText(R.string.feedbacksupplementactivity_019);
        remove.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (busy) return;
                if (index >= 0 && index < files.size()) {
                    FeedbackApi.UploadFile removed = files.remove(index);
                    deleteMaskedCopy(new File(removed.uri.getPath()));
                    refreshFiles();
                }
            }
        });
        row.addView(remove);
        return row;
    }

    // ------------------------------------------------------------ 提交

    private void submit() {
        String body = bodyView.getText().toString().trim();
        if (body.length() == 0 && files.isEmpty()) {
            AcToast.show(this, Strings.get(R.string.feedbacksupplementactivity_014));
            bodyView.requestFocus();
            return;
        }

        setBusy(true);
        FeedbackApi.supplement(this, feedbackId, DeviceId.get(this), body,
                new ArrayList<FeedbackApi.UploadFile>(files), new FeedbackApi.Callback() {
                    public void onSuccess(JSONObject data) {
                        setBusy(false);
                        deleteMaskedCopies();
                        setResult(Activity.RESULT_OK);
                        AcToast.show(FeedbackSupplementActivity.this,
                                Strings.get(R.string.feedbacksupplementactivity_012));
                        finish();
                    }

                    public void onError(String message) {
                        setBusy(false);
                        AcToast.show(FeedbackSupplementActivity.this,
                                Strings.get(R.string.feedbacksupplementactivity_013, message));
                    }
                });
    }

    private void setBusy(boolean value) {
        busy = value;
        submitButton.setEnabled(!value);
        pickButton.setEnabled(!value);
        pickAppButton.setEnabled(!value);
        submitButton.setText(value
                ? R.string.feedbacksupplementactivity_011
                : R.string.feedbacksupplementactivity_010);
        noticeView.setVisibility(value ? View.VISIBLE : View.GONE);
        if (value) noticeView.setText(R.string.feedbacksupplementactivity_021);
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }
}
