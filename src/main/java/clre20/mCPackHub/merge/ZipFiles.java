package clre20.mCPackHub.merge;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * 讀寫材質包檔案。讀取時限制檔案數與解壓後大小（防止壓縮炸彈），
 * 路徑一律正規化成 a/b/c 的形式，拒絕 ..、絕對路徑等不合法的名稱。
 */
public final class ZipFiles {

    /** 單一來源包最多幾個檔案。 */
    public static final int MAX_ENTRIES = 100_000;
    /** 固定的檔案時間，讓內容相同時產生的 zip 完全相同（雜湊不變就不用重新發送）。 */
    private static final long FIXED_TIME = 946_684_800_000L;

    private ZipFiles() {
    }

    /** 讀取超過上限或格式錯誤。 */
    public static final class PackException extends IOException {
        public PackException(String message) {
            super(message);
        }
    }

    /** 讀取 zip 的所有檔案（略過資料夾與系統垃圾檔）；整包包在單一資料夾裡時會自動拿掉那層資料夾。 */
    public static Map<String, byte[]> read(byte[] zip, long maxBytes, String marker) throws IOException {
        Map<String, byte[]> files = new HashMap<>();
        long total = 0;
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            byte[] buf = new byte[16 * 1024];
            while ((e = in.getNextEntry()) != null) {
                if (e.isDirectory()) {
                    continue;
                }
                String name = normalize(e.getName());
                if (name == null) {
                    continue;
                }
                if (files.size() >= MAX_ENTRIES) {
                    throw new PackException("too-many-files");
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(Math.max(e.getSize(), 0), 1 << 20));
                int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > maxBytes) {
                        throw new PackException("too-large");
                    }
                    out.write(buf, 0, n);
                }
                files.put(name, out.toByteArray());
            }
        } catch (IllegalArgumentException ex) {
            throw new PackException("bad-zip");
        }
        return unwrap(files, marker);
    }

    /** 讀取資料夾形式的材質包（不跟隨符號連結，只讀資料夾裡的一般檔案）。 */
    public static Map<String, byte[]> readFolder(Path root, long maxBytes) throws IOException {
        Map<String, byte[]> files = new HashMap<>();
        long[] total = {0};
        Path base = root.toRealPath();
        Files.walkFileTree(base, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!attrs.isRegularFile() || Files.isSymbolicLink(file)) {
                    return FileVisitResult.CONTINUE;
                }
                String name = normalize(base.relativize(file).toString());
                if (name == null) {
                    return FileVisitResult.CONTINUE;
                }
                if (files.size() >= MAX_ENTRIES) {
                    throw new PackException("too-many-files");
                }
                total[0] += attrs.size();
                if (total[0] > maxBytes) {
                    throw new PackException("too-large");
                }
                files.put(name, Files.readAllBytes(file));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                return Files.isSymbolicLink(dir) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }
        });
        return files;
    }

    /** 讀取一般檔案（不跟隨符號連結），超過上限時丟出例外。 */
    public static byte[] readFile(Path file, long maxBytes) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new PackException("not-a-file");
        }
        if (Files.size(file) > maxBytes) {
            throw new PackException("too-large");
        }
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            return in.readNBytes((int) Math.min(maxBytes, Integer.MAX_VALUE - 8));
        }
    }

    /** 依路徑排序、固定時間寫出 zip。 */
    public static byte[] write(Map<String, byte[]> files) throws IOException {
        long size = 0;
        for (byte[] b : files.values()) {
            size += b.length;
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream((int) Math.min(size / 2 + 1024, Integer.MAX_VALUE - 8));
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, byte[]> e : new TreeMap<>(files).entrySet()) {
                ZipEntry entry = new ZipEntry(e.getKey());
                entry.setTime(FIXED_TIME);
                zip.putNextEntry(entry);
                zip.write(e.getValue());
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    public static byte[] sha1(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-1").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String hex(byte[] hash) {
        return HexFormat.of().formatHex(hash);
    }

    /**
     * 正規化 zip 內的路徑；不合法或要略過的檔案回傳 null。
     */
    static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.replace('\\', '/');
        while (s.startsWith("./")) {
            s = s.substring(2);
        }
        if (s.isEmpty() || s.startsWith("/") || s.indexOf(':') >= 0 || s.indexOf('\0') >= 0 || s.length() > 512) {
            return null;
        }
        for (String part : s.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                return null;
            }
        }
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.startsWith("__macosx/") || lower.endsWith("/.ds_store") || lower.equals(".ds_store")
                || lower.endsWith("thumbs.db") || lower.endsWith("desktop.ini")) {
            return null;
        }
        return s;
    }

    /** 根目錄沒有 marker（pack.mcmeta / manifest.json），但只有一層資料夾裡有時，拿掉那層資料夾。 */
    static Map<String, byte[]> unwrap(Map<String, byte[]> files, String marker) {
        if (files.containsKey(marker)) {
            return files;
        }
        String prefix = null;
        for (String name : files.keySet()) {
            int slash = name.indexOf('/');
            if (slash < 0) {
                return files;
            }
            String top = name.substring(0, slash + 1);
            if (prefix == null) {
                prefix = top;
            } else if (!prefix.equals(top)) {
                return files;
            }
        }
        if (prefix == null || !files.containsKey(prefix + marker)) {
            return files;
        }
        Map<String, byte[]> out = new HashMap<>(files.size() * 2);
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            out.put(e.getKey().substring(prefix.length()), e.getValue());
        }
        return out;
    }
}
