package clre20.mCPackHub.config;

import clre20.mCPackHub.MCPackHub;
import org.bukkit.configuration.file.YamlConfiguration;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * config.yml。啟動與重載時自動補上缺少的設定，原本的值保留。
 * 所有讀取都有預設值與範圍限制，設定檔寫錯也不會出錯。
 */
public final class PluginConfig {

    private final MCPackHub plugin;
    private volatile YamlConfiguration yaml = new YamlConfiguration();
    private volatile List<String> priority = List.of("manual");
    private int lastFilled;

    public PluginConfig(MCPackHub plugin) {
        this.plugin = plugin;
    }

    public void load() {
        YamlFiles.Loaded loaded = YamlFiles.load(plugin, "config.yml", null,
                (file, reason) -> plugin.getLogger().warning("config.yml: " + reason));
        yaml = loaded.yaml();
        lastFilled = loaded.filled();

        List<String> p = new ArrayList<>();
        for (String s : yaml.getStringList("merge.priority")) {
            if (s != null && !s.isBlank()) {
                p.add(s.trim().toLowerCase(Locale.ROOT));
            }
        }
        priority = List.copyOf(p);
    }

    public int lastFilled() {
        return lastFilled;
    }

    public String prefix() {
        return yaml.getString("prefix", "&8[&bMCPackHub&8] &r");
    }

    // ───── 合併 ─────

    public int startupMaxWaitSeconds() {
        return clamp(yaml.getInt("merge.startup-max-wait-seconds", 120), 5, 3600);
    }

    public int delaySeconds() {
        return clamp(yaml.getInt("merge.delay-seconds", 60), 1, 3600);
    }

    /** 小寫的來源名稱，越前面越優先；manual 代表手動放的包。 */
    public List<String> priority() {
        return priority;
    }

    public long maxSourceBytes() {
        return clamp(yaml.getInt("merge.max-source-mb", 256), 1, 2048) * 1024L * 1024L;
    }

    public int logConflicts() {
        return clamp(yaml.getInt("merge.log-conflicts", 10), 0, 1000);
    }

    // ───── Java 版 ─────

    public boolean javaEnabled() {
        return yaml.getBoolean("java.enabled", true);
    }

    public long joinDelayTicks() {
        return clamp(yaml.getInt("java.join-delay-ticks", 20), 0, 1200);
    }

    public boolean resendOnUpdate() {
        return yaml.getBoolean("java.resend-on-update", true);
    }

    public int resendBatch() {
        return clamp(yaml.getInt("java.resend-batch", 4), 1, 100);
    }

    public long resendIntervalTicks() {
        return clamp(yaml.getInt("java.resend-interval-ticks", 20), 1, 1200);
    }

    public int maxRetries() {
        return clamp(yaml.getInt("java.max-retries", 3), 0, 10);
    }

    // ───── 基岩版 ─────

    public boolean bedrockEnabled() {
        return yaml.getBoolean("bedrock.enabled", true);
    }

    // ───── 下載 ─────

    public boolean useHttpHub() {
        return yaml.getBoolean("host.use-httphub", true);
    }

    public String selfHost() {
        String s = yaml.getString("host.self.host", "0.0.0.0");
        return s == null || s.isBlank() ? "0.0.0.0" : s.trim();
    }

    public int selfPort() {
        return clamp(yaml.getInt("host.self.port", 52015), 1, 65535);
    }

    /** 自訂的下載網址根目錄（結尾沒有 /）；auto 時回傳 null。 */
    public String selfPublicUrl() {
        String s = yaml.getString("host.self.public-url", "auto");
        if (s == null || s.isBlank() || s.trim().equalsIgnoreCase("auto")) {
            return null;
        }
        s = s.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    // ───── 檢查更新 ─────

    public boolean updateCheckOnStartup() {
        return yaml.getBoolean("update-checker.check-on-startup", true);
    }

    public boolean updateNotifyOnJoin() {
        return yaml.getBoolean("update-checker.notify-on-join", true);
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
