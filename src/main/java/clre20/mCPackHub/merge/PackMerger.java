package clre20.mCPackHub.merge;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.stream.JsonReader;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 把多份材質包合併成一份。來源清單越前面越優先：
 * <ul>
 *   <li>一般檔案：同路徑時保留優先的那份，內容不同時記成衝突。</li>
 *   <li>可以合併的 JSON（語言檔、sounds.json、圖集、字型、基岩版的貼圖對照表等）：把各來源的內容合在一起，
 *       同一個鍵以優先的為準。</li>
 *   <li>pack.mcmeta／manifest.json 重新產生；pack.png／pack_icon.png 用最優先的那份。</li>
 * </ul>
 * 純計算，不碰 Bukkit，在背景執行緒呼叫。
 */
public final class PackMerger {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    /** 合併方式：參數是各來源的內容（優先的在前）。 */
    private interface Fold extends Function<List<JsonElement>, JsonElement> {
    }

    // Java 版（也適用於 overlay 資料夾裡的同樣路徑）
    private static final Pattern J_LANG = Pattern.compile("(?:[^/]+/)?assets/[^/]+/lang/[^/]+\\.json");
    private static final Pattern J_SOUNDS = Pattern.compile("(?:[^/]+/)?assets/[^/]+/sounds\\.json");
    private static final Pattern J_ATLAS = Pattern.compile("(?:[^/]+/)?assets/[^/]+/atlases/[^/]+\\.json");
    private static final Pattern J_FONT = Pattern.compile("(?:[^/]+/)?assets/[^/]+/font/[^/]+\\.json");

    private PackMerger() {
    }

    // ───────── Java 版 ─────────

    public static Merged mergeJava(List<Source> ordered, String description) throws IOException {
        List<Merged.Conflict> conflicts = new ArrayList<>();
        Map<String, byte[]> out = combine(ordered, PackMerger::javaRule,
                p -> p.equals("pack.mcmeta") || p.equals("pack.png"), conflicts);
        out.put("pack.mcmeta", bytes(javaMeta(ordered, description)));
        byte[] icon = first(ordered, "pack.png");
        if (icon != null) {
            out.put("pack.png", icon);
        }
        return finish(out, conflicts);
    }

    private static Fold javaRule(String path) {
        if (J_LANG.matcher(path).matches() || J_SOUNDS.matcher(path).matches()) {
            return list -> mergeObject(list, null);
        }
        if (J_ATLAS.matcher(path).matches()) {
            return list -> concatArray(list, "sources");
        }
        if (J_FONT.matcher(path).matches()) {
            return list -> concatArray(list, "providers");
        }
        return null;
    }

    /** 產生 pack.mcmeta：格式範圍取所有來源的聯集，overlay、filter、自訂語言合在一起。 */
    static JsonObject javaMeta(List<Source> ordered, String description) {
        int[] min = null;
        int[] max = null;
        JsonArray overlays = new JsonArray();
        JsonArray filters = new JsonArray();
        JsonObject languages = new JsonObject();
        for (Source src : ordered) {
            JsonObject meta = object(parse(src.files().get("pack.mcmeta")));
            if (meta == null) {
                continue;
            }
            JsonObject pack = object(meta.get("pack"));
            if (pack != null) {
                int[][] range = formatRange(pack);
                if (range != null) {
                    min = min == null || compare(range[0], min) < 0 ? range[0] : min;
                    max = max == null || compare(range[1], max) > 0 ? range[1] : max;
                }
            }
            JsonObject ov = object(meta.get("overlays"));
            if (ov != null && ov.get("entries") instanceof JsonArray entries) {
                addAllNew(overlays, entries);
            }
            JsonObject filter = object(meta.get("filter"));
            if (filter != null && filter.get("block") instanceof JsonArray block) {
                addAllNew(filters, block);
            }
            JsonObject lang = object(meta.get("language"));
            if (lang != null) {
                for (Map.Entry<String, JsonElement> e : lang.entrySet()) {
                    if (!languages.has(e.getKey())) {
                        languages.add(e.getKey(), e.getValue());
                    }
                }
            }
        }
        if (min == null) {
            min = new int[]{46, 0};
        }
        if (max == null || compare(max, min) < 0) {
            max = new int[]{999, 0};
        }

        JsonObject pack = new JsonObject();
        pack.addProperty("description", description);
        // 舊版用戶端讀 pack_format／supported_formats，新版讀 min_format／max_format
        pack.addProperty("pack_format", min[0]);
        JsonArray supported = new JsonArray();
        supported.add(min[0]);
        supported.add(max[0]);
        pack.add("supported_formats", supported);
        pack.add("min_format", format(min));
        pack.add("max_format", format(max));
        JsonObject root = new JsonObject();
        root.add("pack", pack);
        if (!overlays.isEmpty()) {
            JsonObject ov = new JsonObject();
            ov.add("entries", overlays);
            root.add("overlays", ov);
        }
        if (!filters.isEmpty()) {
            JsonObject f = new JsonObject();
            f.add("block", filters);
            root.add("filter", f);
        }
        if (!languages.isEmpty()) {
            root.add("language", languages);
        }
        return root;
    }

    /** 這份 pack 區塊支援的格式範圍 {最低, 最高}；看不懂時回傳 null。 */
    private static int[][] formatRange(JsonObject pack) {
        int[] lo = version(pack.get("min_format"));
        int[] hi = version(pack.get("max_format"));
        JsonElement sup = pack.get("supported_formats");
        if (sup != null) {
            int[] sLo = null;
            int[] sHi = null;
            if (sup instanceof JsonPrimitive p && p.isNumber()) {
                sLo = sHi = new int[]{p.getAsInt(), 0};
            } else if (sup instanceof JsonArray a && a.size() >= 2) {
                sLo = version(a.get(0));
                sHi = version(a.get(1));
            } else if (sup instanceof JsonObject o) {
                sLo = version(o.get("min_inclusive"));
                sHi = version(o.get("max_inclusive"));
            }
            lo = lo == null ? sLo : lo;
            hi = hi == null ? sHi : hi;
        }
        int[] fmt = version(pack.get("pack_format"));
        lo = lo == null ? fmt : lo;
        hi = hi == null ? fmt : hi;
        if (lo == null || hi == null) {
            return null;
        }
        return new int[][]{lo, hi};
    }

    /** 26.x 的格式可以是 65 或 [65, 2]。 */
    private static int[] version(JsonElement e) {
        try {
            if (e instanceof JsonPrimitive p && p.isNumber()) {
                return new int[]{p.getAsInt(), 0};
            }
            if (e instanceof JsonArray a && !a.isEmpty()) {
                return new int[]{a.get(0).getAsInt(), a.size() > 1 ? a.get(1).getAsInt() : 0};
            }
        } catch (RuntimeException ignored) {
            // 格式錯誤就當作沒寫
        }
        return null;
    }

    private static JsonElement format(int[] v) {
        if (v[1] == 0) {
            return new JsonPrimitive(v[0]);
        }
        JsonArray a = new JsonArray();
        a.add(v[0]);
        a.add(v[1]);
        return a;
    }

    // ───────── 基岩版 ─────────

    private static final Map<String, Fold> BEDROCK_RULES = Map.ofEntries(
            Map.entry("textures/item_texture.json", list -> mergeObject(list, "texture_data")),
            Map.entry("textures/terrain_texture.json", list -> mergeObject(list, "texture_data")),
            Map.entry("textures/flipbook_textures.json", list -> concatArray(list, null)),
            Map.entry("textures/textures_list.json", list -> concatArray(list, null)),
            Map.entry("sounds/sound_definitions.json", PackMerger::mergeSoundDefinitions),
            Map.entry("sounds.json", PackMerger::deepMerge),
            Map.entry("blocks.json", list -> mergeObject(list, null)),
            Map.entry("biomes_client.json", PackMerger::deepMerge),
            Map.entry("ui/_ui_defs.json", list -> concatArray(list, "ui_defs")),
            Map.entry("ui/_global_variables.json", list -> mergeObject(list, null)),
            Map.entry("texts/languages.json", list -> concatArray(list, null)),
            Map.entry("texts/language_names.json", list -> concatArray(list, null)));

    /**
     * @param header 固定的包 UUID（同一台伺服器不變）
     * @param module 固定的模組 UUID
     */
    public static Merged mergeBedrock(List<Source> ordered, String name, String description,
                                      UUID header, UUID module) throws IOException {
        List<Merged.Conflict> conflicts = new ArrayList<>();
        Map<String, byte[]> out = combine(ordered, BEDROCK_RULES::get, PackMerger::bedrockSkip, conflicts);
        mergeLang(ordered, out);
        byte[] icon = first(ordered, "pack_icon.png");
        if (icon != null) {
            out.put("pack_icon.png", icon);
        }
        // 基岩版用戶端以 UUID + 版本快取材質包：版本號由內容雜湊決定，內容一變版本就變
        byte[] hash = ZipFiles.sha1(ZipFiles.write(out));
        int a = ((hash[0] & 0xff) << 8 | (hash[1] & 0xff)) + 1;
        int b = (hash[2] & 0xff) << 8 | (hash[3] & 0xff);
        out.put("manifest.json", bytes(bedrockManifest(ordered, name, description, header, module, a, b)));
        return finish(out, conflicts);
    }

    private static boolean bedrockSkip(String path) {
        String p = path.toLowerCase(Locale.ROOT);
        // 重新產生 manifest；contents.json、signatures.json 是原包的清單與簽章，合併後已不正確
        return p.equals("manifest.json") || p.equals("pack_manifest.json") || p.equals("contents.json")
                || p.equals("signatures.json") || p.equals("pack_icon.png")
                || (p.startsWith("texts/") && p.endsWith(".lang"));
    }

    private static JsonObject bedrockManifest(List<Source> ordered, String name, String description,
                                              UUID header, UUID module, int a, int b) {
        int[] engine = {1, 16, 0};
        for (Source src : ordered) {
            JsonObject m = object(parse(src.files().get("manifest.json")));
            JsonObject h = m == null ? null : object(m.get("header"));
            if (h != null && h.get("min_engine_version") instanceof JsonArray arr && arr.size() >= 3) {
                try {
                    int[] v = {arr.get(0).getAsInt(), arr.get(1).getAsInt(), arr.get(2).getAsInt()};
                    if (compare(v, engine) > 0) {
                        engine = v;
                    }
                } catch (RuntimeException ignored) {
                    // 格式錯誤就略過
                }
            }
        }
        JsonArray version = new JsonArray();
        version.add(1);
        version.add(a);
        version.add(b);
        JsonArray engineArr = new JsonArray();
        for (int v : engine) {
            engineArr.add(v);
        }
        JsonObject h = new JsonObject();
        h.addProperty("name", name);
        h.addProperty("description", description);
        h.addProperty("uuid", header.toString());
        h.add("version", version);
        h.add("min_engine_version", engineArr);
        JsonObject mod = new JsonObject();
        mod.addProperty("type", "resources");
        mod.addProperty("uuid", module.toString());
        mod.add("version", version.deepCopy());
        JsonArray modules = new JsonArray();
        modules.add(mod);
        JsonObject root = new JsonObject();
        root.addProperty("format_version", 2);
        root.add("header", h);
        root.add("modules", modules);
        return root;
    }

    /** 新版的 sound_definitions.json 把定義包在 sound_definitions 裡，舊版直接放在最外層。 */
    private static JsonElement mergeSoundDefinitions(List<JsonElement> list) {
        boolean wrapped = false;
        for (JsonElement e : list) {
            JsonObject o = object(e);
            if (o != null && o.get("sound_definitions") instanceof JsonObject) {
                wrapped = true;
                break;
            }
        }
        if (!wrapped) {
            return mergeObject(list, null);
        }
        JsonObject defs = new JsonObject();
        JsonElement formatVersion = null;
        for (JsonElement e : list) {
            JsonObject o = object(e);
            if (o == null) {
                continue;
            }
            if (formatVersion == null && o.has("format_version")) {
                formatVersion = o.get("format_version");
            }
            JsonObject inner = o.get("sound_definitions") instanceof JsonObject in ? in : o;
            for (Map.Entry<String, JsonElement> en : inner.entrySet()) {
                if (!en.getKey().equals("format_version") && !defs.has(en.getKey())) {
                    defs.add(en.getKey(), en.getValue());
                }
            }
        }
        JsonObject root = new JsonObject();
        root.add("format_version", formatVersion == null ? new JsonPrimitive("1.14.0") : formatVersion);
        root.add("sound_definitions", defs);
        return root;
    }

    /** texts/*.lang：每行 key=value，同一個 key 以優先的為準。 */
    private static void mergeLang(List<Source> ordered, Map<String, byte[]> out) {
        Map<String, LinkedHashMap<String, String>> langs = new LinkedHashMap<>();
        for (Source src : ordered) {
            for (Map.Entry<String, byte[]> e : src.files().entrySet()) {
                String path = e.getKey();
                String lower = path.toLowerCase(Locale.ROOT);
                if (!lower.startsWith("texts/") || !lower.endsWith(".lang")) {
                    continue;
                }
                LinkedHashMap<String, String> lines = langs.computeIfAbsent(path, k -> new LinkedHashMap<>());
                for (String line : text(e.getValue()).split("\r?\n")) {
                    int eq = line.indexOf('=');
                    String trimmed = line.strip();
                    if (eq <= 0 || trimmed.startsWith("##")) {
                        continue;
                    }
                    lines.putIfAbsent(line.substring(0, eq).strip(), line.strip());
                }
            }
        }
        for (Map.Entry<String, LinkedHashMap<String, String>> e : langs.entrySet()) {
            out.put(e.getKey(), (String.join("\n", e.getValue().values()) + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    // ───────── 共用 ─────────

    /**
     * 把所有來源的檔案合在一起。
     *
     * @param rules 可以合併的 JSON 路徑對應的合併方式；不能合併時回傳 null
     * @param skip  另外處理的路徑
     */
    private static Map<String, byte[]> combine(List<Source> ordered, Function<String, Fold> rules,
                                               java.util.function.Predicate<String> skip,
                                               List<Merged.Conflict> conflicts) {
        Map<String, byte[]> out = new HashMap<>();
        Map<String, String> owners = new HashMap<>();
        Map<String, List<JsonElement>> json = new LinkedHashMap<>();
        Map<String, byte[]> firstJson = new HashMap<>();
        for (Source src : ordered) {
            for (Map.Entry<String, byte[]> e : src.files().entrySet()) {
                String path = e.getKey();
                if (skip.test(path)) {
                    continue;
                }
                Fold fold = rules.apply(path);
                if (fold != null && !out.containsKey(path)) {
                    JsonElement el = parse(e.getValue());
                    if (el != null) {
                        json.computeIfAbsent(path, k -> new ArrayList<>()).add(el);
                        firstJson.putIfAbsent(path, e.getValue());
                        continue;
                    }
                }
                if (json.containsKey(path)) {
                    // 優先的來源是正常的 JSON，這份解析不了：捨棄
                    conflicts.add(new Merged.Conflict(path, "json", src.name()));
                    continue;
                }
                byte[] prev = out.get(path);
                if (prev == null) {
                    out.put(path, e.getValue());
                    owners.put(path, src.name());
                } else if (!Arrays.equals(prev, e.getValue())) {
                    conflicts.add(new Merged.Conflict(path, owners.get(path), src.name()));
                }
            }
        }
        for (Map.Entry<String, List<JsonElement>> e : json.entrySet()) {
            List<JsonElement> list = e.getValue();
            if (list.size() == 1) {
                out.put(e.getKey(), firstJson.get(e.getKey()));
            } else {
                out.put(e.getKey(), bytes(rules.apply(e.getKey()).apply(list)));
            }
        }
        return out;
    }

    private static Merged finish(Map<String, byte[]> out, List<Merged.Conflict> conflicts) throws IOException {
        byte[] zip = ZipFiles.write(out);
        return new Merged(zip, ZipFiles.sha1(zip), out.size(), List.copyOf(conflicts));
    }

    /** 物件合併（field 不為 null 時只合併那個欄位，其他欄位用優先的那份）；同一個鍵以優先的為準。 */
    private static JsonElement mergeObject(List<JsonElement> list, String field) {
        JsonObject base = null;
        for (JsonElement e : list) {
            if (e instanceof JsonObject o) {
                base = o.deepCopy();
                break;
            }
        }
        if (base == null) {
            return list.getFirst();
        }
        JsonObject target = base;
        if (field != null) {
            if (!(base.get(field) instanceof JsonObject)) {
                base.add(field, new JsonObject());
            }
            target = base.getAsJsonObject(field);
        }
        for (JsonElement e : list) {
            JsonObject o = object(e);
            if (o == null) {
                continue;
            }
            JsonObject src = field == null ? o : object(o.get(field));
            if (src == null) {
                continue;
            }
            for (Map.Entry<String, JsonElement> en : src.entrySet()) {
                if (!target.has(en.getKey())) {
                    target.add(en.getKey(), en.getValue().deepCopy());
                }
            }
        }
        return base;
    }

    /** 陣列串接（field 為 null 時整份就是陣列），優先的在前，重複的項目只留一個。 */
    private static JsonElement concatArray(List<JsonElement> list, String field) {
        JsonArray all = new JsonArray();
        JsonObject base = null;
        for (JsonElement e : list) {
            JsonElement arr = e;
            if (field != null) {
                JsonObject o = object(e);
                if (o == null) {
                    continue;
                }
                if (base == null) {
                    base = o.deepCopy();
                }
                arr = o.get(field);
            }
            if (arr instanceof JsonArray a) {
                addAllNew(all, a);
            }
        }
        if (field == null) {
            return all;
        }
        if (base == null) {
            return list.getFirst();
        }
        base.add(field, all);
        return base;
    }

    /** 遞迴合併物件，同一個位置以優先的為準。 */
    private static JsonElement deepMerge(List<JsonElement> list) {
        JsonElement result = null;
        for (JsonElement e : list) {
            result = result == null ? e.deepCopy() : deepMerge(result, e);
        }
        return result;
    }

    private static JsonElement deepMerge(JsonElement high, JsonElement low) {
        if (!(high instanceof JsonObject h) || !(low instanceof JsonObject l)) {
            return high;
        }
        for (Map.Entry<String, JsonElement> en : l.entrySet()) {
            JsonElement mine = h.get(en.getKey());
            if (mine == null) {
                h.add(en.getKey(), en.getValue().deepCopy());
            } else {
                h.add(en.getKey(), deepMerge(mine, en.getValue()));
            }
        }
        return h;
    }

    private static void addAllNew(JsonArray to, JsonArray from) {
        for (JsonElement el : from) {
            if (!to.contains(el)) {
                to.add(el.deepCopy());
            }
        }
    }

    private static byte[] first(List<Source> ordered, String path) {
        for (Source src : ordered) {
            byte[] b = src.files().get(path);
            if (b != null) {
                return b;
            }
        }
        return null;
    }

    /** 寬鬆解析 JSON（允許註解，基岩版的檔案常有）；不是 JSON 時回傳 null。 */
    static JsonElement parse(byte[] data) {
        if (data == null) {
            return null;
        }
        try {
            JsonReader reader = new JsonReader(new StringReader(text(data)));
            return JsonParser.parseReader(reader);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String text(byte[] data) {
        String s = new String(data, StandardCharsets.UTF_8);
        // 去掉 UTF-8 BOM
        return !s.isEmpty() && s.charAt(0) == 0xFEFF ? s.substring(1) : s;
    }

    private static JsonObject object(JsonElement e) {
        return e instanceof JsonObject o ? o : null;
    }

    private static byte[] bytes(JsonElement e) {
        return GSON.toJson(e).getBytes(StandardCharsets.UTF_8);
    }

    private static int compare(int[] a, int[] b) {
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            if (a[i] != b[i]) {
                return Integer.compare(a[i], b[i]);
            }
        }
        return Integer.compare(a.length, b.length);
    }
}
