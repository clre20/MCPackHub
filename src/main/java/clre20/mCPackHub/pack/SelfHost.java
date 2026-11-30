package clre20.mCPackHub.pack;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * 沒有 HttpHub 時用的內建 HTTP 伺服器：只從記憶體送出合併包，不讀任何檔案路徑。
 *
 * <p>每個連線用一條虛擬執行緒（不佔平台執行緒）。防止被拖垮：同一個 IP 最多同時 2 個下載、
 * 全部最多 32 個；下載連續 15 秒沒有進度就中斷連線。</p>
 */
final class SelfHost implements PackHost {

    private static final int MAX_PER_IP = 2;
    private static final int MAX_TOTAL = 32;
    private static final int CHUNK = 64 * 1024;
    private static final long STALL_SECONDS = 15;
    /** 網域名稱或 IPv4。 */
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9.-]{1,253}");
    /** IPv6。 */
    private static final Pattern HOST_V6 = Pattern.compile("[0-9A-Fa-f:.]{2,45}");

    private final Map<String, Integer> perIp = new ConcurrentHashMap<>();
    private final AtomicInteger total = new AtomicInteger();
    private final Set<Transfer> transfers = ConcurrentHashMap.newKeySet();
    private final String publicUrl;
    private final int port;
    private volatile byte[] current;
    private HttpServer server;
    private ExecutorService executor;
    private Thread watchdog;

    /**
     * @param publicUrl 自訂的網址根目錄；null 時用玩家連線時輸入的位址加上 port
     */
    SelfHost(String host, int port, String publicUrl) throws IOException {
        this.port = port;
        this.publicUrl = publicUrl;
        server = HttpServer.create(new InetSocketAddress(host, port), 32);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
        watchdog = Thread.ofVirtual().name("MCPackHub-HTTP-Watchdog").start(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    Thread.sleep(5000);
                    checkStalled();
                }
            } catch (InterruptedException ignored) {
                // 關閉
            }
        });
    }

    @Override
    public void publish(byte[] zip) {
        current = zip;
    }

    @Override
    public String url(Player player) {
        String base = publicUrl;
        if (base == null) {
            String host = connectHost(player);
            if (host == null) {
                return null;
            }
            base = "http://" + (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + ":" + port;
        }
        return base + "/mcpackhub.zip";
    }

    @Override
    public synchronized boolean running() {
        return server != null;
    }

    @Override
    public synchronized void close() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        if (watchdog != null) {
            watchdog.interrupt();
            watchdog = null;
        }
        perIp.clear();
        current = null;
    }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String method = ex.getRequestMethod();
            boolean get = "GET".equalsIgnoreCase(method);
            byte[] data = current;
            if (!(get || "HEAD".equalsIgnoreCase(method)) || data == null
                    || !ex.getRequestURI().getPath().equals("/mcpackhub.zip")) {
                ex.sendResponseHeaders(404, -1);
                return;
            }
            ex.getResponseHeaders().set("Content-Type", "application/zip");
            ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"MCPackHub.zip\"");
            if (!get) {
                ex.sendResponseHeaders(200, -1);
                return;
            }
            String ip = ex.getRemoteAddress() == null ? "?" : ex.getRemoteAddress().getAddress().getHostAddress();
            int all = total.incrementAndGet();
            int mine = perIp.merge(ip, 1, Integer::sum);
            if (all > MAX_TOTAL || mine > MAX_PER_IP) {
                release(ip);
                ex.sendResponseHeaders(429, -1);
                return;
            }
            // 分段送出並記錄進度；連續 STALL_SECONDS 秒送不出去（對方故意不讀）就中斷連線
            Transfer t = new Transfer(Thread.currentThread());
            transfers.add(t);
            try {
                ex.sendResponseHeaders(200, data.length);
                try (OutputStream out = ex.getResponseBody()) {
                    for (int off = 0; off < data.length; off += CHUNK) {
                        out.write(data, off, Math.min(CHUNK, data.length - off));
                        t.progress = System.nanoTime();
                    }
                }
            } finally {
                transfers.remove(t);
                Thread.interrupted();
                release(ip);
            }
        }
    }

    private void release(String ip) {
        total.decrementAndGet();
        perIp.computeIfPresent(ip, (k, v) -> v > 1 ? v - 1 : null);
    }

    private void checkStalled() {
        long limit = System.nanoTime() - TimeUnit.SECONDS.toNanos(STALL_SECONDS);
        for (Transfer t : transfers) {
            if (t.progress < limit) {
                t.worker.interrupt();
            }
        }
    }

    private static final class Transfer {
        final Thread worker;
        volatile long progress = System.nanoTime();

        Transfer(Thread worker) {
            this.worker = worker;
        }
    }

    /**
     * 玩家連線時輸入的位址（握手封包裡的主機名稱）。
     * 只接受網域名稱、IPv4、IPv6 的字元，其他內容（例如 Forge 附加的標記）一律不用。
     */
    static String connectHost(Player player) {
        InetSocketAddress vh;
        try {
            vh = player.getVirtualHost();
        } catch (Throwable t) {
            return null;
        }
        if (vh == null || vh.getHostString() == null) {
            return null;
        }
        String host = vh.getHostString();
        int nul = host.indexOf('\0');
        if (nul >= 0) {
            host = host.substring(0, nul);
        }
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        if (HOST.matcher(host).matches() || (host.indexOf(':') >= 0 && HOST_V6.matcher(host).matches())) {
            return host;
        }
        return null;
    }
}
