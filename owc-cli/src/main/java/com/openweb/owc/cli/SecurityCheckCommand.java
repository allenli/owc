package com.openweb.owc.cli;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;

import com.openweb.owc.core.config.ConfigNode;
import com.openweb.owc.core.config.JsonConfigManager;
import com.openweb.owc.security.CheckResult;
import com.openweb.owc.security.SecurityChecklist;
import com.openweb.owc.security.Severity;

/**
 * {@code owc check}：按 docs/security/security-checklist.md 评估配置并输出结果。
 *
 * <p>退出码：0 = 全部通过（允许 WARN）；3 = 存在 ERROR 级阻断项；2 = 用法/配置错误。</p>
 */
final class SecurityCheckCommand {

    static final int EXIT_OK = 0;
    static final int EXIT_BLOCKED = 3;
    static final int EXIT_USAGE = 2;

    private SecurityCheckCommand() {
    }

    static int run(CliOptions options, PrintStream out, PrintStream err) {
        Path baseDir = Path.of(options.option("baseDir", ".")).toAbsolutePath().normalize();
        Path configFile;
        if (options.has("config")) {
            configFile = Path.of(options.option("config")).toAbsolutePath().normalize();
        } else {
            configFile = baseDir.resolve("conf").resolve("server.json");
        }
        ConfigNode root;
        try {
            root = JsonConfigManager.create(configFile).root();
        } catch (Exception e) {
            err.println("owc check: cannot load config [" + configFile + "]: " + e.getMessage());
            return EXIT_USAGE;
        }
        List<CheckResult> results;
        try {
            results = SecurityChecklist.evaluate(root, baseDir);
        } catch (Exception e) {
            err.println("owc check: evaluation failed: " + e.getMessage());
            return EXIT_USAGE;
        }
        int failed = 0;
        int warnings = 0;
        for (CheckResult r : results) {
            String tag;
            if (r.passed()) {
                tag = "PASS";
            } else if (r.severity() == Severity.ERROR) {
                tag = "FAIL";
                failed++;
            } else {
                tag = "WARN";
                warnings++;
            }
            out.printf("[%-4s] %-4s %s — %s%n", tag, r.id(), r.title(), r.detail());
        }
        out.printf("owc check: %d checks, %d failed (ERROR), %d warnings — %s%n",
                results.size(), failed, warnings, failed > 0 ? "BLOCKED" : "OK");
        return failed > 0 ? EXIT_BLOCKED : EXIT_OK;
    }
}
