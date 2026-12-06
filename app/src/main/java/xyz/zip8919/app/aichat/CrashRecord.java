package xyz.zip8919.app.aichat;

/**
 * 一条崩溃记录。
 *
 * <p>对应 {@link CrashCatcher} 写进 crash.log 的一个分段。字段是给人看的：
 * {@link #errorType} 与 {@link #location} 让用户能一句话说清「哪里崩了」，
 * 不需要懂堆栈；{@link #stack} 保留原始堆栈，上传与导出时原样带走。
 */
final class CrashRecord {

    /** 崩溃时刻，如 "2026-12-06 10:23:11"。解析不出来时为空。 */
    String time = "";

    /** 出问题的线程名，通常是 "main"。 */
    String thread = "";

    /** 机型，如 "Xiaomi Redmi"。 */
    String device = "";

    /** 系统版本，如 "4.4.2 (API 19)"。 */
    String os = "";

    /** CPU 架构，如 "armeabi-v7a"。 */
    String abi = "";

    /** 崩溃时的应用版本，如 "1.27.3 (1273)"。 */
    String appVersion = "";

    /** 异常全名，如 "java.lang.NullPointerException"。 */
    String errorType = "";

    /** 异常自带的信息，异常没带信息时为空。 */
    String message = "";

    /**
     * 崩溃位置，简短形式，如 "MainActivity.onCreate(MainActivity.java:123)"。
     *
     * <p>优先取本应用自己的那一帧：框架帧（android.os.Handler 之类）只说明
     * 崩在消息循环里，对定位没有帮助。
     */
    String location = "";

    /** 完整堆栈原文。 */
    String stack = "";

    /**
     * 这条记录是否已经上传过。
     *
     * <p>用来挡住重复上传：用户连点两次「上传崩溃日志」，或者从「关于 → 闪退记录」
     * 重新进一次，第二次就不该再把同一份日志发出去。
     */
    boolean uploaded;

    /**
     * 这条记录的内容指纹。
     *
     * <p>同一份日志在任何设备上算出来都一样，所以清掉应用数据重装之后
     * 也不会把同一条当成新的再传一遍。算法见 {@link CrashKit#fingerprint}。
     */
    String fingerprint() {
        return CrashKit.fingerprint(this);
    }

    /** 异常类型去掉包名后的简称，如 "NullPointerException"。界面上用这个。 */
    String errorTypeShort() {
        int dot = errorType.lastIndexOf('.');
        return dot >= 0 && dot < errorType.length() - 1 ? errorType.substring(dot + 1) : errorType;
    }
}
