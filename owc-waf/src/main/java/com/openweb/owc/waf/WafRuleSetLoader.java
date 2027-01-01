package com.openweb.owc.waf;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.openweb.owc.core.Version;

/**
 * 规则集加载器：内置 classpath 规则包（{@code owc-crs}，OWASP CRS 规则内容 + OWC 自研规则）
 * + {@code conf/waf/rulesets/<name>/}（若存在则覆盖内置） + {@code conf/waf/custom/*.conf}（永远追加）。
 *
 * <p>纯规则数据（{@code .conf}/{@code .data}）→ {@link SecRuleParser}；无外部引擎/代码依赖。</p>
 */
public final class WafRuleSetLoader {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CLASSPATH_BASE = "/com/openweb/owc/waf/rulesets/";

    private WafRuleSetLoader() {
    }

    /** 加载规则集；找不到规则包/读取失败抛 IOException（调用方决定 WAF 不启用）。 */
    public static WafRuleSet load(WafConfig cfg) throws IOException {
        String name = cfg.ruleset() == null || cfg.ruleset().isBlank() ? "owc-crs" : cfg.ruleset().trim();
        Path dir = cfg.rulesDir().resolve("rulesets").resolve(name);
        List<WafRule> rules = new ArrayList<>();
        List<SecRuleParser.Skipped> skipped = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<String> files = new ArrayList<>();
        String version = name;
        String source = "";
        String sourceSha = "";
        String engineMin = "";
        String license = "Apache-2.0 (OWASP CRS rules content)";
        boolean builtin;
        List<String> confFiles = new ArrayList<>();
        SecRuleParser.DataResolver resolver;

        if (Files.isDirectory(dir)) {
            builtin = false;
            Map<String, Object> manifest = readManifest(dir.resolve("manifest.json"));
            if (manifest != null) {
                version = str(manifest.get("version"), name);
                source = str(manifest.get("source"), "");
                sourceSha = str(manifest.get("sourceSha256"), "");
                engineMin = str(manifest.get("engineMin"), "");
                license = str(manifest.get("license"), license);
                Object fl = manifest.get("files");
                if (fl instanceof List<?> list) {
                    for (Object o : list) {
                        confFiles.add(String.valueOf(o));
                    }
                }
            }
            if (confFiles.isEmpty()) {
                try (Stream<Path> s = Files.list(dir)) {
                    s.filter(p -> p.getFileName().toString().endsWith(".conf"))
                            .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                            .forEach(p -> confFiles.add(p.getFileName().toString()));
                }
            }
            final Path base = dir;
            resolver = fileDataResolver(base);
        } else {
            builtin = true;
            String baseRes = CLASSPATH_BASE + name + "/";
            Map<String, Object> manifest = readClasspathManifest(baseRes + "manifest.json");
            if (manifest == null) {
                throw new IOException("WAF 规则包未找到: classpath " + baseRes + " 或目录 " + dir);
            }
            version = str(manifest.get("version"), name);
            source = str(manifest.get("source"), "");
            sourceSha = str(manifest.get("sourceSha256"), "");
            engineMin = str(manifest.get("engineMin"), "");
            license = str(manifest.get("license"), license);
            Object fl = manifest.get("files");
            if (!(fl instanceof List<?> list) || list.isEmpty()) {
                throw new IOException("WAF 规则包 manifest 缺少 files: " + baseRes);
            }
            for (Object o : list) {
                confFiles.add(String.valueOf(o));
            }
            resolver = classpathDataResolver(baseRes);
        }

        if (engineMin != null && !engineMin.isBlank() && !versionAtLeast(Version.VERSION, engineMin)) {
            throw new IOException("规则包 " + name + " 需要 engineMin=" + engineMin + "（当前 " + Version.VERSION + "）");
        }

        for (String f : confFiles) {
            String content;
            if (builtin) {
                content = readClasspathText(CLASSPATH_BASE + name + "/" + f);
            } else {
                content = readDirText(dir, f);
            }
            if (content == null) {
                warnings.add("规则文件缺失: " + f);
                continue;
            }
            files.add(f);
            SecRuleParser.Result r = SecRuleParser.parse(f, content, resolver);
            rules.addAll(r.rules);
            skipped.addAll(r.skipped);
            warnings.addAll(r.warnings);
        }

        // 自定义规则（永远追加；本地规则不会被更新覆盖）
        Path customDir = cfg.rulesDir().resolve("custom");
        if (Files.isDirectory(customDir)) {
            List<Path> custom;
            try (Stream<Path> s = Files.list(customDir)) {
                custom = s.filter(p -> p.getFileName().toString().endsWith(".conf"))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .toList();
            }
            for (Path cp : custom) {
                String content = Files.readString(cp, StandardCharsets.UTF_8);
                SecRuleParser.Result r = SecRuleParser.parse("custom/" + cp.getFileName(), content,
                        fileDataResolver(customDir));
                rules.addAll(r.rules);
                skipped.addAll(r.skipped);
                warnings.addAll(r.warnings);
                files.add("custom/" + cp.getFileName());
            }
        }

        return new WafRuleSet(name, version, source, sourceSha, engineMin, license, files, rules, skipped,
                warnings, System.currentTimeMillis(), builtin);
    }

    private static SecRuleParser.DataResolver fileDataResolver(Path dir) {
        return fileName -> {
            if (fileName == null || fileName.contains("..") || fileName.contains("/") || fileName.contains("\\")) {
                return null;
            }
            Path p = dir.resolve(fileName);
            if (!Files.isRegularFile(p)) {
                return null;
            }
            try {
                return dataLines(Files.readAllLines(p, StandardCharsets.UTF_8));
            } catch (IOException e) {
                return null;
            }
        };
    }

    private static SecRuleParser.DataResolver classpathDataResolver(String baseRes) {
        return fileName -> {
            if (fileName == null || fileName.contains("..") || fileName.contains("/") || fileName.contains("\\")) {
                return null;
            }
            String text = readClasspathText(baseRes + fileName);
            return text == null ? null : dataLines(text.lines().toList());
        };
    }

    private static List<String> dataLines(List<String> lines) {
        List<String> out = new ArrayList<>();
        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) {
                continue;
            }
            out.add(t);
        }
        return out;
    }

    private static String readClasspathText(String path) {
        try (InputStream in = WafRuleSetLoader.class.getResourceAsStream(path)) {
            if (in == null) {
                return null;
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    private static String readDirText(Path dir, String file) {
        try {
            Path p = dir.resolve(file).normalize();
            if (!p.startsWith(dir.normalize()) || !Files.isRegularFile(p)) {
                return null;
            }
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readManifest(Path file) {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return MAPPER.readValue(Files.readString(file, StandardCharsets.UTF_8), LinkedHashMap.class);
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readClasspathManifest(String path) {
        String text = readClasspathText(path);
        if (text == null) {
            return null;
        }
        try {
            return MAPPER.readValue(text, LinkedHashMap.class);
        } catch (Exception e) {
            return null;
        }
    }

    /** 版本比较（取 x.y.z 数字段；忽略后缀如 -SNAPSHOT）。 */
    static boolean versionAtLeast(String current, String min) {
        int[] a = nums(current);
        int[] b = nums(min);
        for (int i = 0; i < 3; i++) {
            if (a[i] != b[i]) {
                return a[i] > b[i];
            }
        }
        return true;
    }

    private static int[] nums(String v) {
        int[] out = new int[3];
        if (v == null) {
            return out;
        }
        String[] parts = v.split("[^0-9]+");
        int k = 0;
        for (String p : parts) {
            if (p.isEmpty() || k >= 3) {
                continue;
            }
            try {
                out[k++] = Integer.parseInt(p);
            } catch (NumberFormatException ignored) {
                // ignore
            }
        }
        return out;
    }

    private static String str(Object o, String def) {
        return o instanceof String s ? s : def;
    }
}
