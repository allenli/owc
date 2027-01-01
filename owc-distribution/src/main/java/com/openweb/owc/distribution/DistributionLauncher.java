package com.openweb.owc.distribution;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * jpackage 应用镜像（app-image）的入口类。
 *
 * <p>jpackage 的 {@code --java-options -Dowc.home=$APPDIR} 不会在运行期展开（实测 JDK 21/macOS），
 * 因此由本入口从自身 jar 位置推导「发行 home」= {@code <home>/lib/owc-*.jar} 的上级（含 {@code conf/}），
 * 设置 {@code owc.home} 系统属性并补齐 {@code --baseDir <home>}，再委托
 * {@link com.openweb.owc.bootstrap.Bootstrap#main(String[])}。</p>
 *
 * <p>优先级：环境变量 {@code OWC_HOME} → 系统属性 {@code owc.home} → 自身 jar 位置推导 → 当前目录。
 * 若调用方已显式传 {@code --baseDir}，不再补充（以调用方为准）。</p>
 */
public final class DistributionLauncher {

    private DistributionLauncher() {
    }

    public static void main(String[] args) {
        List<String> argsList = new ArrayList<>(Arrays.asList(args));
        boolean hasBaseDir = argsList.stream()
                .anyMatch(a -> a.equals("--baseDir") || a.startsWith("--baseDir="));

        String home = System.getenv("OWC_HOME");
        if (home == null || home.isBlank()) {
            home = System.getProperty("owc.home");
        }
        if (home == null || home.isBlank()) {
            home = resolveFromOwnLocation();
        }
        if (home != null && !home.isBlank()) {
            System.setProperty("owc.home", home);
            if (!hasBaseDir) {
                argsList.add(0, home);
                argsList.add(0, "--baseDir");
            }
        }
        com.openweb.owc.bootstrap.Bootstrap.main(argsList.toArray(new String[0]));
    }

    private static String resolveFromOwnLocation() {
        try {
            Path code = Path.of(DistributionLauncher.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            Path lib = code.toAbsolutePath().getParent(); // <home>/lib
            if (lib != null && lib.getParent() != null && Files.isDirectory(lib.getParent().resolve("conf"))) {
                return lib.getParent().toString();
            }
        } catch (Exception ignored) {
            // fall through
        }
        return null;
    }
}
