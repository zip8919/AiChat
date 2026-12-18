package xyz.zip8919.app.aichat;

import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 从「已保存文件」里挑一个当附件。
 *
 * <p>加号菜单原来是「文本文件 / 图片 / 拍照 / 图片链接」四条，全部落进系统文件
 * 选择器。但这里面有一类文件是本应用自己导出的（代码块、查看器截图、主题包），
 * 用户早就知道它在哪，却还要在选择器里从根目录一路点进去找。这一页直接列出来，
 * 点一下即添加；长按可以只查看内容或预览，不必先加进对话。查看与预览都走
 * {@link FileActions}，与「存储空间 → 已保存文件」是同一套实现。
 *
 * <p>只读，不做重命名和删除：那些操作在「存储空间 → 已保存文件」里，两处都能改
 * 会让「改完这页没刷新」变成常态。
 */
public class SavedFilePickerActivity extends ThemedActivity {

    private static final String TAG = "SavedFilePicker";

    /** 选中文件的绝对路径。调用方按扩展名决定走文本还是图片通道。 */
    public static final String EXTRA_PATH = "saved_file_path";

    private final List<File> files = new ArrayList<File>();
    private ListView list;
    private TextView empty;
    private FileAdapter adapter;
    /** HTML / SVG 预览器，与存储页、聊天页同一套实现。 */
    private ViewerController viewer;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_saved_file_picker);
        viewer = new ViewerController(this);

        list = (ListView) findViewById(R.id.picker_list);
        empty = (TextView) findViewById(R.id.picker_empty);
        adapter = new FileAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                if (pos < 0 || pos >= files.size()) return;
                File f = files.get(pos);
                LogUtil.i(TAG, "picked: %s (%d bytes)", f.getName(), f.length());
                Intent out = new Intent();
                out.putExtra(EXTRA_PATH, f.getAbsolutePath());
                setResult(RESULT_OK, out);
                finish();
            }
        });
        // 长按只查看：点按是「加进对话」这个主动作，查看不该抢走它，
        // 也不该让用户为了看一眼内容先往输入框里塞一个附件。
        list.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            public boolean onItemLongClick(AdapterView<?> p, View v, int pos, long id) {
                if (pos < 0 || pos >= files.size()) return false;
                showActions(files.get(pos));
                return true;
            }
        });
        reload();
    }

    @Override
    protected void onDestroy() {
        if (viewer != null) {
            viewer.destroy();
            viewer = null;
        }
        super.onDestroy();
    }

    /** 长按菜单：只给「看」，不给「改」——编辑、重命名、删除留在存储页。 */
    private void showActions(final File f) {
        String[] items = {
                Strings.get(R.string.storagefilesactivity_007),
                Strings.get(R.string.storagefilesactivity_008)
        };
        AcDialog.builder(this)
                .setTitle(f.getName())
                .setItems(items, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        LogUtil.i(TAG, "action %d on %s", which, f.getName());
                        if (which == 0) {
                            FileActions.viewText(SavedFilePickerActivity.this, f);
                        } else if (which == 1) {
                            FileActions.previewCode(SavedFilePickerActivity.this, viewer, f);
                        }
                    }
                })
                .setNegativeButton(Strings.get(R.string.storagefilesactivity_014), null)
                .show();
    }

    private File exportsDir() {
        String base = StorageManager.getInstance(getApplicationContext()).getBasePath();
        if (base == null) {
            // 存储还没初始化完：先指向内部目录，至少不 NPE
            return new File(getFilesDir(), "exports");
        }
        return new File(base, "exports");
    }

    private void reload() {
        files.clear();
        try {
            File[] all = exportsDir().listFiles();
            if (all != null) {
                for (int i = 0; i < all.length; i++) {
                    try {
                        if (all[i].isFile()) files.add(all[i]);
                    } catch (Throwable t) {
                        LogUtil.w(TAG, "skip file %d: %s", i, t.getMessage());
                    }
                }
            }
            // 最近改过的排前面：刚导出的那个通常就是这次要用的
            Collections.sort(files, new Comparator<File>() {
                public int compare(File a, File b) {
                    long x = a.lastModified();
                    long y = b.lastModified();
                    if (x == y) return a.getName().compareToIgnoreCase(b.getName());
                    return x > y ? -1 : 1;
                }
            });
        } catch (Throwable t) {
            // 目录读不了（权限、存储卸载）时退回空态，不能把整页带崩
            LogUtil.e(TAG, "reload scan failed", t);
            files.clear();
        }
        boolean none = files.isEmpty();
        // 空目录要把「怎么办」写出来，不能只留一片白
        empty.setVisibility(none ? View.VISIBLE : View.GONE);
        list.setVisibility(none ? View.GONE : View.VISIBLE);
        adapter.notifyDataSetChanged();
        LogUtil.d(TAG, "reload: %d files in %s", files.size(), exportsDir().getAbsolutePath());
    }

    private final class FileAdapter extends BaseAdapter {
        private final SimpleDateFormat fmt =
                new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault());

        public int getCount() {
            return files.size();
        }

        public Object getItem(int position) {
            if (position < 0 || position >= files.size()) return null;
            return files.get(position);
        }

        public long getItemId(int position) {
            return position;
        }

        public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView;
            // 整行渲染都包在 try 里：4.4 的 AbsListView 在数据变化后仍可能按旧行号
            // 要视图，inflate（走 Activity 的 Factory2，会现场刷主题）、主题着色、
            // 图标绑定任何一处抛异常都会沿 layoutChildren 冒到主线程杀进程。
            try {
                if (row == null) {
                    row = LayoutInflater.from(SavedFilePickerActivity.this)
                            .inflate(R.layout.item_storage_file, parent, false);
                }
                if (position < 0 || position >= files.size()) return row;
                File f = files.get(position);
                String name = f.getName();
                ((TextView) row.findViewById(R.id.file_name)).setText(TextKit.oneLine(name));
                String ext = "";
                int dot = name.lastIndexOf('.');
                if (dot > 0 && dot < name.length() - 1) {
                    ext = name.substring(dot + 1).toUpperCase(Locale.US) + " · ";
                }
                ((TextView) row.findViewById(R.id.file_cat)).setText(
                        ext + fmt.format(new Date(f.lastModified())));
                ((TextView) row.findViewById(R.id.file_size)).setText(StorageReport.size(f.length()));
                ThemeRecolor.applyTo(row);
                FileIconBinder.bind((ImageView) row.findViewById(R.id.file_icon), f);
                row.setBackgroundColor(ThemeRecolor.listBg(row.getContext()));
                return row;
            } catch (Throwable t) {
                LogUtil.e(TAG, "getView pos=" + position + " failed", t);
                return fallbackRow(row);
            }
        }

        /**
         * getView 彻底失败时的占位行。
         *
         * <p>返回 null 会让 AbsListView 自己 NPE，那比一行没内容严重得多。
         * 已有 convertView 就原样复用，否则临时造一个 TextView 并指定
         * AbsListView.LayoutParams，避免 ListView 在 setupChild 里做类型转换。
         */
        private View fallbackRow(View row) {
            if (row != null) return row;
            try {
                TextView tv = new TextView(SavedFilePickerActivity.this);
                tv.setTextSize(12);
                tv.setPadding(14, 12, 14, 12);
                tv.setText(Strings.get(R.string.savedpicker_006));
                tv.setLayoutParams(new AbsListView.LayoutParams(
                        AbsListView.LayoutParams.MATCH_PARENT,
                        AbsListView.LayoutParams.WRAP_CONTENT));
                return tv;
            } catch (Throwable t) {
                LogUtil.e(TAG, "fallbackRow failed", t);
                return new View(SavedFilePickerActivity.this);
            }
        }
    }
}
