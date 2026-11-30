package clre20.mCPackHub.pack;

import clre20.mCPackHub.merge.Source;
import clre20.mCPackHub.merge.ZipFiles;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;

/**
 * 讀取手動放的材質包：packs/java/ 與 packs/bedrock/。
 * <ul>
 *   <li>.zip（基岩版另外接受 .mcpack）檔案，或含 pack.mcmeta／manifest.json 的資料夾，都算一個包。</li>
 *   <li>其他資料夾當作分類，會繼續往裡面找（例如 packs/java/ui/、packs/java/sounds/）。</li>
 *   <li>不跟隨符號連結，最多往下 8 層。</li>
 * </ul>
 * 在背景執行緒呼叫。
 */
final class ManualPacks {

    private static final int MAX_DEPTH = 8;

    private ManualPacks() {
    }

    /**
     * @param warn 讀不了的包：參數是相對路徑與原因代碼
     */
    static List<Source> scan(Path root, boolean bedrock, long maxBytes, BiConsumer<String, String> warn) {
        List<Source> out = new ArrayList<>();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return out;
        }
        walk(root, root, 0, bedrock, maxBytes, warn, out);
        out.sort((a, b) -> a.name().compareToIgnoreCase(b.name()));
        return out;
    }

    private static void walk(Path root, Path dir, int depth, boolean bedrock, long maxBytes,
                             BiConsumer<String, String> warn, List<Source> out) {
        String marker = bedrock ? "manifest.json" : "pack.mcmeta";
        List<Path> children = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) {
                children.add(p);
            }
        } catch (IOException e) {
            warn.accept(rel(root, dir), "unreadable");
            return;
        }
        for (Path p : children) {
            if (Files.isSymbolicLink(p)) {
                continue;
            }
            String name = rel(root, p);
            try {
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    if (Files.isRegularFile(p.resolve(marker), LinkOption.NOFOLLOW_LINKS)) {
                        out.add(new Source("manual:" + name, ZipFiles.readFolder(p, maxBytes)));
                    } else if (depth < MAX_DEPTH) {
                        walk(root, p, depth + 1, bedrock, maxBytes, warn, out);
                    }
                } else if (isArchive(p, bedrock)) {
                    byte[] zip = ZipFiles.readFile(p, maxBytes);
                    var files = ZipFiles.read(zip, maxBytes, marker);
                    if (!files.containsKey(marker)) {
                        warn.accept(name, "no-marker");
                        continue;
                    }
                    out.add(new Source("manual:" + name, files));
                }
            } catch (ZipFiles.PackException e) {
                warn.accept(name, e.getMessage());
            } catch (IOException | RuntimeException e) {
                warn.accept(name, "unreadable");
            }
        }
    }

    private static boolean isArchive(Path p, boolean bedrock) {
        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
        return n.endsWith(".zip") || (bedrock && n.endsWith(".mcpack"));
    }

    private static String rel(Path root, Path p) {
        return root.relativize(p).toString().replace('\\', '/');
    }
}
