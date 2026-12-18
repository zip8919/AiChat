## v1.29.3

### 修复
- **点加号 → 已保存文件闪退**：按真机堆栈定位到 Android 4.4 的 `StaticLayout.calculateEllipsis` 越界（`ellipsize="middle"` 的单行 TextView 遇到含换行的文本时读取 `widths[-1]`）。所有单行省略的文件名、会话标题、附件名、查看器标题在绑定时统一单行化，列表行不再因测量阶段崩溃而退出。
- **反馈中心的兼容页、文档页**：`/compat`、`/compat-admin`、`/compat-docs`、`/api-docs` 不再被浏览器当成文件下载，直接渲染页面。

### 说明
- 升级覆盖安装不丢会话与设置。
