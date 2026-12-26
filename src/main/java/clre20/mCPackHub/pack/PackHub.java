package clre20.mCPackHub.pack;

import clre20.mCPackHub.MCPackHub;
import clre20.mCPackHub.api.PackHubService;
import clre20.mCPackHub.merge.Merged;
import clre20.mCPackHub.merge.PackMerger;
import clre20.mCPackHub.merge.Source;
import clre20.mCPackHub.merge.ZipFiles;
import clre20.mCPackHub.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 收集各插件與手動放的材質包，合併後交給下載來源（HttpHub 或內建 HTTP 伺服器）與 Geyser。
 *
 * <ul>
 *   <li>開機：等伺服器啟動完成、手動包讀完、所有 expect 過的插件都提交後才合併（最多等 startup-max-wait-seconds）。</li>
 *   <li>之後的變動：第一個變動起算 delay-seconds 後合併一次，期間的其他變動一起處理。</li>
 *   <li>解壓、合併、寫檔都在 Bukkit 的非同步排程執行，同一時間只有一個合併；主執行緒只做狀態切換。</li>
 * </ul>
 */
public final class PackHub implements PackHubService, Listener {

    public static final UUID JAVA_PACK_ID = UUID.nameUUIDFromBytes("MCPackHub:merged-java".getBytes(StandardCharsets.UTF_8));
    private static final UUID BEDROCK_HEADER = UUID.nameUUIDFromBytes("MCPackHub:merged-bedrock".getBytes(StandardCharsets.UTF_8));
    private static final UUID BEDROCK_MODULE = UUID.nameUUIDFromBytes("MCPackHub:merged-bedrock-module".getBytes(StandardCharsets.UTF_8));

    /** 一個插件提交的內容（雜湊在背景算好）。 */
    record Submission(String owner, byte[] java, String javaSha, byte[] bedrock, String bedrockSha) {
    }

    /** 目前發送中的合併包。 */
    public record Published(byte[] zip, byte[] sha1, String sha1Hex, int files, int sources) {
    }

    /** 一次合併的結果（背景產生，主執行緒套用）。 */
    private record Outcome(Published java, String bedrockHex, Path bedrockFile, int bedrockFiles, int bedrockSources,
                           Map<String, String> includedJava, List<Merged.Conflict> conflicts,
                           List<String[]> warnings) {
    }

    private final MCPackHub plugin;
    private final PlayerPacks players;
    private final Map<String, Submission> submissions = new ConcurrentHashMap<>();
    private final Set<String> expected = ConcurrentHashMap.newKeySet();
    private final Set<String> arrived = ConcurrentHashMap.newKeySet();
    /** 每個插件最新一次提交的序號，避免背景算雜湊時新舊順序顛倒。 */
    private final Map<String, Long> latestSeq = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();

    private volatile List<Source> manualJava = List.of();
    private volatile List<Source> manualBedrock = List.of();

    // 以下只在主執行緒讀寫
    private boolean manualLoaded;
    private boolean serverStarted;
    private boolean ready;
    private boolean merging;
    private boolean mergeAgain;
    private BukkitTask pending;
    private long pendingAt;
    private BukkitTask startupTimeout;
    private PackHost host;
    private GeyserBridge geyser;
    private Map<String, String> includedJava = Map.of();
    private int lastConflicts;
    private long lastMergeAt;

    private volatile Published java;
    private volatile String bedrockHex;
    private int bedrockFiles;
    private int bedrockSources;

    public PackHub(MCPackHub plugin) {
        this.plugin = plugin;
        this.players = new PlayerPacks(plugin, this);
    }

    public PlayerPacks players() {
        return players;
    }

    // ───────── 啟動與關閉 ─────────

    /** onEnable 時呼叫：選擇下載來源、連接 Geyser、讀取手動包；伺服器啟動完成後開始等待各插件。 */
    public void start() {
        selectHost();
        connectGeyser();
        scanManual(false);
        // 排程的工作要等伺服器啟動完成（所有插件都 onEnable、世界載入完）才會執行
        Bukkit.getScheduler().runTask(plugin, () -> {
            serverStarted = true;
            startupTimeout = Bukkit.getScheduler().runTaskLater(plugin, this::startupTimedOut,
                    plugin.config().startupMaxWaitSeconds() * 20L);
            tryStartup();
        });
    }

    public void shutdown() {
        cancelPending();
        if (startupTimeout != null) {
            startupTimeout.cancel();
            startupTimeout = null;
        }
        closeHost();
        if (geyser != null) {
            geyser.close();
            geyser = null;
        }
        players.clear();
        submissions.clear();
        expected.clear();
        arrived.clear();
        latestSeq.clear();
        java = null;
    }

    /** /mph reload：重新選擇下載來源、重新讀取手動包，讀完後立刻合併。 */
    public void reload() {
        selectHost();
        if (geyser == null) {
            connectGeyser();
        }
        scanManual(true);
    }

    private void tryStartup() {
        if (ready || !serverStarted || !manualLoaded) {
            return;
        }
        if (!missing().isEmpty()) {
            return;
        }
        becomeReady();
    }

    private void startupTimedOut() {
        startupTimeout = null;
        if (ready) {
            return;
        }
        plugin.getLogger().warning(plugin.messages().console("startup-timeout",
                "seconds", plugin.config().startupMaxWaitSeconds(), "plugins", String.join(", ", missing())));
        becomeReady();
    }

    private void becomeReady() {
        ready = true;
        if (startupTimeout != null) {
            startupTimeout.cancel();
            startupTimeout = null;
        }
        mergeNow();
    }

    /** 還沒提交的插件（開機等待用）。 */
    public Set<String> missing() {
        Set<String> out = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String name : expected) {
            if (!arrived.contains(name)) {
                out.add(name);
            }
        }
        return out;
    }

    // ───────── PackHubService ─────────

    @Override
    public void expect(Plugin owner) {
        expected.add(Objects.requireNonNull(owner, "owner").getName());
    }

    @Override
    public void submit(Plugin owner, byte[] javaZip, byte[] bedrockZip) {
        String name = Objects.requireNonNull(owner, "owner").getName();
        long n = seq.incrementAndGet();
        latestSeq.put(name, n);
        // 算雜湊可能要一點時間，不在主執行緒做
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            Submission s = new Submission(name,
                    javaZip, javaZip == null ? null : ZipFiles.hex(ZipFiles.sha1(javaZip)),
                    bedrockZip, bedrockZip == null ? null : ZipFiles.hex(ZipFiles.sha1(bedrockZip)));
            runSync(() -> accept(n, s));
        });
    }

    @Override
    public void withdraw(Plugin owner) {
        String name = Objects.requireNonNull(owner, "owner").getName();
        long n = seq.incrementAndGet();
        latestSeq.put(name, n);
        runSync(() -> {
            if (!Objects.equals(latestSeq.get(name), n)) {
                return;
            }
            arrived.add(name);
            Submission old = submissions.remove(name);
            if (!ready) {
                tryStartup();
            } else if (old != null) {
                scheduleMerge();
            }
        });
    }

    private void accept(long n, Submission s) {
        if (!plugin.isEnabled() || !Objects.equals(latestSeq.get(s.owner()), n)) {
            return;
        }
        arrived.add(s.owner());
        Submission old = submissions.put(s.owner(), s);
        if (!ready) {
            tryStartup();
            return;
        }
        if (old != null && Objects.equals(old.javaSha(), s.javaSha()) && Objects.equals(old.bedrockSha(), s.bedrockSha())) {
            return;
        }
        scheduleMerge();
    }

    @Override
    public UUID javaPackId() {
        return JAVA_PACK_ID;
    }

    @Override
    public void resend(Player player) {
        players.send(player);
    }

    @Override
    public boolean isLoaded(Player player) {
        return players.isLoaded(player);
    }

    @Override
    public boolean isUpToDate(Plugin owner) {
        Submission s = submissions.get(owner.getName());
        if (s == null || s.javaSha() == null) {
            return true;
        }
        return s.javaSha().equals(includedJava.get(owner.getName()));
    }

    private void runSync(Runnable r) {
        if (!plugin.isEnabled()) {
            return;
        }
        if (Bukkit.isPrimaryThread()) {
            r.run();
        } else {
            Bukkit.getScheduler().runTask(plugin, r);
        }
    }

    // ───────── 合併排程 ─────────

    /** 變動後延遲合併：已經排了就不重排，期間的變動一起處理。 */
    private void scheduleMerge() {
        if (pending != null || !plugin.isEnabled()) {
            return;
        }
        long delay = plugin.config().delaySeconds();
        pendingAt = System.currentTimeMillis() + delay * 1000L;
        pending = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            pending = null;
            mergeNow();
        }, delay * 20L);
        plugin.getLogger().info(plugin.messages().console("merge-scheduled", "seconds", delay));
    }

    private void cancelPending() {
        if (pending != null) {
            pending.cancel();
            pending = null;
        }
    }

    /** 下次合併還有幾秒；沒有排程時回傳 -1。 */
    public long pendingSeconds() {
        return pending == null ? -1 : Math.max(0, (pendingAt - System.currentTimeMillis() + 999) / 1000);
    }

    /** 立刻合併（主執行緒）。開機等待中呼叫時直接結束等待。 */
    public void mergeNow() {
        cancelPending();
        if (!ready) {
            becomeReady();
            return;
        }
        if (merging) {
            mergeAgain = true;
            return;
        }
        merging = true;

        List<Submission> subs = new ArrayList<>(submissions.values());
        List<Source> mJava = manualJava;
        List<Source> mBedrock = manualBedrock;
        boolean javaOn = plugin.config().javaEnabled();
        boolean bedrockOn = plugin.config().bedrockEnabled() && geyser != null;
        long max = plugin.config().maxSourceBytes();
        List<String> priority = plugin.config().priority();
        String javaDesc = Text.legacySection(plugin.messages().get("pack.java-description"));
        String bedrockName = Text.plain(plugin.messages().get("pack.bedrock-name"));
        String bedrockDesc = Text.plain(plugin.messages().get("pack.bedrock-description"));
        File out = new File(plugin.getDataFolder(), "output");

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            Outcome done;
            try {
                done = build(subs, mJava, mBedrock, javaOn, bedrockOn, max, priority, javaDesc, bedrockName, bedrockDesc, out);
            } catch (Throwable t) {
                List<String[]> w = new ArrayList<>();
                w.add(new String[]{"merge-failed", "reason", String.valueOf(t)});
                Outcome failed = new Outcome(null, null, null, 0, 0, Map.of(), List.of(), w);
                runSync(() -> applyFailed(failed));
                return;
            }
            runSync(() -> apply(done));
        });
    }

    private static Outcome build(List<Submission> subs, List<Source> mJava, List<Source> mBedrock,
                                 boolean javaOn, boolean bedrockOn, long max, List<String> priority,
                                 String javaDesc, String bedrockName, String bedrockDesc, File out) throws IOException {
        List<String[]> warnings = new ArrayList<>();
        List<Merged.Conflict> conflicts = new ArrayList<>();
        Map<String, String> included = new HashMap<>();

        Published javaPub = null;
        if (javaOn) {
            List<Source> sources = new ArrayList<>(mJava);
            for (Submission s : subs) {
                if (s.java() == null) {
                    continue;
                }
                Source src = open(s.owner(), s.java(), max, "pack.mcmeta", warnings);
                if (src != null) {
                    sources.add(src);
                    included.put(s.owner(), s.javaSha());
                }
            }
            sort(sources, priority);
            if (!sources.isEmpty()) {
                Merged m = PackMerger.mergeJava(sources, javaDesc);
                conflicts.addAll(m.conflicts());
                javaPub = new Published(m.bytes(), m.sha1(), m.sha1Hex(), m.files(), sources.size());
                writeIfChanged(new File(out, "MCPackHub-java.zip").toPath(), m.bytes());
            }
        }

        String bedrockHex = null;
        Path bedrockFile = null;
        int bFiles = 0;
        int bSources = 0;
        if (bedrockOn) {
            List<Source> sources = new ArrayList<>(mBedrock);
            for (Submission s : subs) {
                if (s.bedrock() == null) {
                    continue;
                }
                Source src = open(s.owner(), s.bedrock(), max, "manifest.json", warnings);
                if (src != null) {
                    sources.add(src);
                }
            }
            sort(sources, priority);
            if (!sources.isEmpty()) {
                Merged m = PackMerger.mergeBedrock(sources, bedrockName, bedrockDesc, BEDROCK_HEADER, BEDROCK_MODULE);
                conflicts.addAll(m.conflicts());
                bedrockHex = m.sha1Hex();
                bedrockFile = writeBedrock(new File(out, "bedrock").toPath(), m);
                bFiles = m.files();
                bSources = sources.size();
            }
        }
        return new Outcome(javaPub, bedrockHex, bedrockFile, bFiles, bSources, included, conflicts, warnings);
    }

    private static Source open(String owner, byte[] zip, long max, String marker, List<String[]> warnings) {
        try {
            Map<String, byte[]> files = ZipFiles.read(zip, max, marker);
            if (!files.containsKey(marker)) {
                warnings.add(new String[]{"source-no-marker", "source", owner, "file", marker});
                return null;
            }
            return new Source(owner, files);
        } catch (ZipFiles.PackException e) {
            warnings.add(new String[]{"source-skipped", "source", owner, "reason", e.getMessage()});
            return null;
        } catch (IOException e) {
            warnings.add(new String[]{"source-skipped", "source", owner, "reason", "bad-zip"});
            return null;
        }
    }

    /** 依 config 的 merge.priority 排序：越前面越優先，沒列到的排在後面依名稱排序。 */
    static void sort(List<Source> sources, List<String> priority) {
        sources.sort(Comparator.comparingInt((Source s) -> rank(s, priority))
                .thenComparing(s -> s.name().toLowerCase(Locale.ROOT)));
    }

    private static int rank(Source s, List<String> priority) {
        String key = s.name().startsWith("manual:") ? "manual" : s.name().toLowerCase(Locale.ROOT);
        int i = priority.indexOf(key);
        return i < 0 ? Integer.MAX_VALUE : i;
    }

    /** 基岩版包用不同檔名存放（Geyser 可能正在傳送舊檔），只保留目前與上一份。 */
    private static Path writeBedrock(Path dir, Merged m) throws IOException {
        Files.createDirectories(dir);
        Path target = dir.resolve("MCPackHub-" + m.sha1Hex().substring(0, 12) + ".mcpack");
        writeIfChanged(target, m.bytes());
        File[] old = dir.toFile().listFiles((d, n) -> n.startsWith("MCPackHub-") && n.endsWith(".mcpack")
                && !n.equals(target.getFileName().toString()));
        if (old != null && old.length > 1) {
            Arrays.sort(old, Comparator.comparingLong(File::lastModified).reversed());
            for (int i = 1; i < old.length; i++) {
                Files.deleteIfExists(old[i].toPath());
            }
        }
        return target;
    }

    private static void writeIfChanged(Path file, byte[] data) throws IOException {
        if (Files.isRegularFile(file) && Files.size(file) == data.length
                && Arrays.equals(ZipFiles.sha1(Files.readAllBytes(file)), ZipFiles.sha1(data))) {
            return;
        }
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, data);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private void applyFailed(Outcome o) {
        for (String[] w : o.warnings()) {
            plugin.getLogger().severe(warning(w));
        }
        finishMerge();
    }

    private void apply(Outcome o) {
        if (!plugin.isEnabled()) {
            return;
        }
        for (String[] w : o.warnings()) {
            plugin.getLogger().warning(warning(w));
        }
        lastConflicts = o.conflicts().size();
        if (!o.conflicts().isEmpty()) {
            int show = Math.min(plugin.config().logConflicts(), o.conflicts().size());
            plugin.getLogger().warning(plugin.messages().console("conflicts", "count", o.conflicts().size()));
            for (int i = 0; i < show; i++) {
                Merged.Conflict c = o.conflicts().get(i);
                plugin.getLogger().warning(plugin.messages().console("conflict-line",
                        "path", c.path(), "winner", c.winner(), "loser", c.loser()));
            }
        }

        Published old = java;
        java = o.java();
        includedJava = Map.copyOf(o.includedJava());
        lastMergeAt = System.currentTimeMillis();
        if (host != null) {
            host.publish(o.java() == null ? null : o.java().zip());
        }
        boolean javaChanged = !Objects.equals(old == null ? null : old.sha1Hex(), o.java() == null ? null : o.java().sha1Hex());
        boolean bedrockChanged = !Objects.equals(bedrockHex, o.bedrockHex());
        bedrockHex = o.bedrockHex();
        bedrockFiles = o.bedrockFiles();
        bedrockSources = o.bedrockSources();
        if (geyser != null && bedrockChanged) {
            geyser.setPack(o.bedrockFile());
        }

        Published j = o.java();
        plugin.getLogger().info(plugin.messages().console("merged",
                "java", j == null ? "-" : plugin.messages().get("status.pack-line",
                        "sources", j.sources(), "files", j.files(), "size", size(j.zip().length), "hash", j.sha1Hex().substring(0, 12)),
                "bedrock", o.bedrockHex() == null ? "-" : plugin.messages().get("status.pack-line",
                        "sources", bedrockSources, "files", bedrockFiles, "size", size(fileSize(o.bedrockFile())),
                        "hash", o.bedrockHex().substring(0, 12))));
        if (host != null && j != null && !host.running()) {
            plugin.getLogger().warning(plugin.messages().console("host-not-running"));
        }
        if (javaChanged) {
            if (j == null) {
                players.removeFromAll();
            } else if (plugin.config().resendOnUpdate() || old == null) {
                players.pushAll();
            }
        }
        if (bedrockChanged && o.bedrockHex() != null && geyser != null) {
            plugin.getLogger().info(plugin.messages().console("bedrock-updated"));
        }
        finishMerge();
    }

    /** 後台訊息：{鍵, 變數名, 值, ...}；讀不了的包的原因代碼換成 messages.yml 的 reason.* 文字。 */
    private String warning(String[] w) {
        Object[] vars = Arrays.copyOfRange(w, 1, w.length);
        if (w[0].equals("source-skipped")) {
            for (int i = 0; i + 1 < vars.length; i += 2) {
                if ("reason".equals(vars[i])) {
                    vars[i + 1] = plugin.messages().get("reason." + vars[i + 1]);
                }
            }
        }
        return plugin.messages().console(w[0], vars);
    }

    private void finishMerge() {
        merging = false;
        if (mergeAgain && plugin.isEnabled()) {
            mergeAgain = false;
            mergeNow();
        }
    }

    private static long fileSize(Path p) {
        try {
            return p == null ? 0 : Files.size(p);
        } catch (IOException e) {
            return 0;
        }
    }

    public static String size(long bytes) {
        if (bytes >= 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0);
        }
        return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
    }

    // ───────── 手動包 ─────────

    /** 在背景重新讀取 packs/ 資料夾；mergeAfter 為 true 時讀完立刻合併。 */
    public void scanManual(boolean mergeAfter) {
        Path root = plugin.getDataFolder().toPath().resolve("packs");
        long max = plugin.config().maxSourceBytes();
        try {
            Files.createDirectories(root.resolve("java"));
            Files.createDirectories(root.resolve("bedrock"));
        } catch (IOException e) {
            plugin.getLogger().warning(plugin.messages().console("folder-failed", "path", root));
        }
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            List<String[]> warnings = new ArrayList<>();
            List<Source> j = ManualPacks.scan(root.resolve("java"), false, max,
                    (name, reason) -> warnings.add(new String[]{"java/" + name, reason}));
            List<Source> b = ManualPacks.scan(root.resolve("bedrock"), true, max,
                    (name, reason) -> warnings.add(new String[]{"bedrock/" + name, reason}));
            runSync(() -> {
                manualJava = j;
                manualBedrock = b;
                for (String[] w : warnings) {
                    plugin.getLogger().warning(plugin.messages().console("manual-skipped", "file", w[0],
                            "reason", plugin.messages().get("reason." + w[1])));
                }
                plugin.getLogger().info(plugin.messages().console("manual-loaded", "java", j.size(), "bedrock", b.size()));
                manualLoaded = true;
                if (!ready) {
                    tryStartup();
                } else if (mergeAfter) {
                    mergeNow();
                }
            });
        });
    }

    // ───────── 下載來源與 Geyser ─────────

    /** 選擇下載來源：config 允許且 HttpHub 已啟用時用 HttpHub，否則自己開 HTTP 伺服器。 */
    public void selectHost() {
        closeHost();
        PackHost next = null;
        if (plugin.config().useHttpHub() && Bukkit.getPluginManager().isPluginEnabled("HttpHub")) {
            try {
                next = HttpHubHost.create(plugin);
            } catch (LinkageError e) {
                next = null;
            }
            if (next != null) {
                plugin.getLogger().info(plugin.messages().console("host-httphub"));
            }
        }
        if (next == null) {
            String bind = plugin.config().selfHost();
            int port = plugin.config().selfPort();
            if (plugin.config().useHttpHub()) {
                // 設定要用 HttpHub 卻沒有可用的 HttpHub：改開自己的埠，但這個埠多半沒有對外開放，要讓管理員看到
                plugin.getLogger().warning(plugin.messages().console("host-httphub-missing", "port", port));
            }
            try {
                next = new SelfHost(bind, port, plugin.config().selfPublicUrl());
                String url = plugin.config().selfPublicUrl();
                plugin.getLogger().info(plugin.messages().console("host-self", "host", bind, "port", port,
                        "url", url != null ? url : plugin.messages().console("url-auto")));
            } catch (IOException | RuntimeException e) {
                plugin.getLogger().severe(plugin.messages().console("host-self-failed", "port", port,
                        "reason", String.valueOf(e.getMessage())));
            }
        }
        host = next;
        Published j = java;
        if (host != null && j != null) {
            host.publish(j.zip());
        }
    }

    private void closeHost() {
        PackHost h = host;
        host = null;
        if (h != null) {
            try {
                h.close();
            } catch (LinkageError | RuntimeException ignored) {
                // HttpHub 已先停用
            }
        }
    }

    public boolean usingHttpHub() {
        return host instanceof HttpHubHost;
    }

    public boolean hostRunning() {
        return host != null && host.running();
    }

    /** 這位玩家的下載網址（含版本參數）；沒有合併包或取不到位址時回傳 null。 */
    String url(Player player) {
        Published j = java;
        PackHost h = host;
        if (j == null || h == null) {
            return null;
        }
        String base = h.url(player);
        return base == null ? null : base + "?v=" + j.sha1Hex();
    }

    private void connectGeyser() {
        if (!plugin.config().bedrockEnabled() || Bukkit.getPluginManager().getPlugin("Geyser-Spigot") == null) {
            return;
        }
        try {
            geyser = new GeyserBridge(plugin, (key, reason) ->
                    plugin.getLogger().warning(plugin.messages().console(key, "reason", reason)));
            plugin.getLogger().info(plugin.messages().console("geyser-connected"));
        } catch (Throwable t) {
            geyser = null;
            plugin.getLogger().warning(plugin.messages().console("geyser-failed", "reason", String.valueOf(t.getMessage())));
        }
    }

    public boolean geyserConnected() {
        return geyser != null;
    }

    /**
     * 基岩版玩家：本機 Geyser 的連線，或 Floodgate 認得的玩家（例如從另一台 Geyser 連進來，本機 Geyser 查不到）。
     * 這些玩家的 Java 材質包會被 Geyser 自動拒絕，不送也不提示。
     */
    boolean isBedrock(Player player) {
        UUID id = player.getUniqueId();
        return (geyser != null && geyser.isBedrock(id)) || floodgatePlayer(id);
    }

    private static boolean floodgatePlayer(UUID id) {
        if (Bukkit.getPluginManager().getPlugin("floodgate") == null) {
            return false;
        }
        try {
            Class<?> api = Class.forName("org.geysermc.floodgate.api.FloodgateApi");
            Object instance = api.getMethod("getInstance").invoke(null);
            return (boolean) api.getMethod("isFloodgatePlayer", UUID.class).invoke(instance, id);
        } catch (Throwable t) {
            return false;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPluginEnable(PluginEnableEvent event) {
        if (event.getPlugin().getName().equals("HttpHub") && plugin.config().useHttpHub()) {
            Bukkit.getScheduler().runTask(plugin, this::selectHost);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPluginDisable(PluginDisableEvent event) {
        Plugin p = event.getPlugin();
        if (p == plugin) {
            return;
        }
        if (p.getName().equals("HttpHub") && usingHttpHub()) {
            host = null; // HttpHub 停用時會自動移除路徑
            plugin.getLogger().info(plugin.messages().console("httphub-lost"));
            Bukkit.getScheduler().runTask(plugin, this::selectHost);
            return;
        }
        String name = p.getName();
        boolean wasExpected = expected.remove(name);
        arrived.remove(name);
        latestSeq.remove(name);
        Submission removed = submissions.remove(name);
        if (Bukkit.isStopping()) {
            return;
        }
        if (!ready) {
            if (wasExpected) {
                tryStartup();
            }
        } else if (removed != null) {
            scheduleMerge();
        }
    }

    // ───────── 給指令顯示 ─────────

    public boolean ready() {
        return ready;
    }

    public boolean merging() {
        return merging;
    }

    public Published java() {
        return java;
    }

    public String bedrockHex() {
        return bedrockHex;
    }

    public int bedrockFiles() {
        return bedrockFiles;
    }

    public int bedrockSources() {
        return bedrockSources;
    }

    public int lastConflicts() {
        return lastConflicts;
    }

    public long lastMergeAt() {
        return lastMergeAt;
    }

    public List<String> manualNames(boolean bedrock) {
        List<String> out = new ArrayList<>();
        for (Source s : bedrock ? manualBedrock : manualJava) {
            out.add(s.name().substring("manual:".length()));
        }
        return out;
    }

    /** 各插件的提交狀態：名稱 → {Java 大小, 基岩版大小, 是否已合併}。 */
    public Map<String, long[]> submissionSummary() {
        Map<String, long[]> out = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Submission s : submissions.values()) {
            boolean upToDate = s.javaSha() == null || s.javaSha().equals(includedJava.get(s.owner()));
            out.put(s.owner(), new long[]{s.java() == null ? -1 : s.java().length,
                    s.bedrock() == null ? -1 : s.bedrock().length, upToDate ? 1 : 0});
        }
        return out;
    }
}
