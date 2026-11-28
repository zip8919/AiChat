package xyz.zip8919.app.aichat;

/**
 * 离线校验用的最小存储桩：{@link ConfigManager} 的文件读写全部走它，
 * 校验只关心内存里的解析与迁移，不需要真实文件。
 */
final class StorageManager {
    private static final StorageManager I = new StorageManager();

    static StorageManager getInstance() {
        return I;
    }

    String loadConfig() {
        return null;
    }

    String getConfigPath() {
        return "(memory)";
    }

    boolean saveConfig(String s) {
        return true;
    }
}
