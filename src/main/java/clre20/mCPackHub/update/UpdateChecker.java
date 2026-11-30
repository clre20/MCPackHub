package clre20.mCPackHub.update;


import java.util.concurrent.CompletableFuture;

/**
 * 從 GitHub Releases 檢查新版本。
 * 結果快取 10 分鐘、不定時輪詢；同一時間只會有一個查詢在進行。
 * 網路請求只用一條背景執行緒。
 */
public final class UpdateChecker {

    public static final String REPO = "clre20/MCPackHub";
    public static final String PAGE = "https://github.com/" + REPO + "/releases";
    private static final long CACHE_MILLIS = 10 * 60 * 1000L;

    public enum Status { NEWER, LATEST, DEV, FAILED }

    /**
     * 檢查結果。FAILED 時 reasonKey 是 messages.yml 的 version.reason-* 鍵，reasonArg 是附帶的變數值。
     */
    public record Result(Status status, String current, String latest, String reasonKey, String reasonArg) {
    }

    private final String current;
    private CompletableFuture<Result> cached;
    private long cachedAt;

    public UpdateChecker(String current) {
        this.current = current;
    }

    /** 取得檢查結果（10 分鐘內重複呼叫會直接用快取）。 */
    public synchronized CompletableFuture<Result> check() {
        long now = System.currentTimeMillis();
        if (cached != null && (!cached.isDone() || now - cachedAt < CACHE_MILLIS)) {
            return cached;
        }
        cachedAt = now;
        cached = fetch();
        return cached;
    }

    /** 已經有的結果（沒查過或還在查時回傳 null），不會發出網路請求。 */
    public synchronized Result lastResult() {
        return cached != null && cached.isDone() ? cached.getNow(null) : null;
    }

    public void shutdown() {
        // 無常駐線程，不需關閉
    }

    /** 讀 github.com 的轉址取得最新版本（不走 API，不受每小時 60 次限制）；查詢時才用一條虛擬執行緒。 */
    private CompletableFuture<Result> fetch() {
        return UpdateLookup.latest(REPO, "MCPackHub/" + current).handle((latest, err) -> {
            if (err != null) {
                return failed("version.reason-offline", "");
            }
            if (latest == null) {
                return failed("version.reason-no-release", "");
            }
            int cmp = compare(latest, strip(current));
            Status status = cmp > 0 ? Status.NEWER : cmp < 0 ? Status.DEV : Status.LATEST;
            return new Result(status, current, latest, null, null);
        });
    }

    private Result failed(String key, String arg) {
        return new Result(Status.FAILED, current, null, key, arg);
    }

    /** 去掉標籤的 v 前綴。 */
    static String strip(String v) {
        String s = v.trim();
        if (s.startsWith("v") || s.startsWith("V")) {
            s = s.substring(1);
        }
        return s;
    }

    /** 比較 1.2.3 格式的版本號。 */
    static int compare(String a, String b) {
        String[] x = a.split("[.\\-+]");
        String[] y = b.split("[.\\-+]");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int xi = i < x.length ? num(x[i]) : 0;
            int yi = i < y.length ? num(y[i]) : 0;
            if (xi != yi) {
                return Integer.compare(xi, yi);
            }
        }
        return 0;
    }

    private static int num(String s) {
        try {
            return Integer.parseInt(s.replaceAll("[^0-9]", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
