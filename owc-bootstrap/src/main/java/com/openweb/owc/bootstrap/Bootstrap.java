package com.openweb.owc.bootstrap;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CountDownLatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.core.Version;
import com.openweb.owc.core.lifecycle.LifecycleException;
import com.openweb.owc.core.runtime.OwcRuntime;

/**
 * OWC 启动入口（发行版主类）。
 *
 * <p>用法：{@code java -jar owc-server.jar [--baseDir DIR] [--config FILE] [--port N] [--debug] [--version]}</p>
 *
 * <p>行为：启动成功后前台挂起等待关闭信号（三平台一致）；
 * 启动失败将原因写入 {@code logs/startup-failure.log} 并以非零码退出。</p>
 */
public final class Bootstrap {

    /** 惰性获取日志器：--version/--help 路径不初始化 logback、不产生 logs/ 目录。 */
    private static Logger log() {
        return LoggerFactory.getLogger(Bootstrap.class);
    }

    private Bootstrap() {
    }

    public static void main(String[] args) {
        Options options = Options.parse(args);
        if (options.help()) {
            printUsage();
            System.exit(0);
        }
        if (options.version()) {
            System.out.println(Version.serverInfo());
            System.exit(0);
        }

        OwcServerBuilder builder = OwcServerBuilder.create();
        if (options.baseDir() != null) {
            builder.baseDir(options.baseDir());
        }
        if (options.configFile() != null) {
            builder.configFile(options.configFile());
        }
        if (options.port() != null) {
            builder.port(options.port());
        }
        builder.development(options.debug());
        // baseDir/apps 目录存在（可为空）即启用应用部署：空目录时也启用扫描，运行期放入 WAR/展开目录会自动部署
        // （发行包 apps/ 恒存在 → 默认开启自动部署）；无 apps 目录时保持 Echo 默认（兼容既有用法）。
        String owcHome = System.getProperty("owc.home");
        Path baseDir = options.baseDir() != null ? options.baseDir()
                : (owcHome != null && !owcHome.isBlank() ? Path.of(owcHome) : Path.of("."));
        if (hasAppsDirectory(baseDir)) {
            builder.deploy();
        }

        OwcServer server = builder.build();
        try {
            server.init();
            // 2026-12-26 第三轮：shutdown hook 在 init 成功后、start() 之前注册——start() 内 accept 线程一开即可
            // 被 SIGTERM drain（否则高负载下 hook 未注册的窗口会跳过 graceful drain）；init 失败不注册 hook
            // （避免对未初始化 server 调 stop/destroy）。
            Runtime.getRuntime().addShutdownHook(new ShutdownHook(server));
            server.start();
        } catch (LifecycleException e) {
            reportStartupFailure(server.baseDir(), e);
            System.err.println("OWC failed to start: " + e.getMessage()
                    + " (详见 logs/startup-failure.log)");
            System.exit(1);
        }

        OwcRuntime runtime = server.runtime();
        CountDownLatch latch = new CountDownLatch(1);
        if (runtime instanceof com.openweb.owc.core.runtime.DefaultOwcRuntime defaultRuntime) {
            defaultRuntime.setShutdownHandler(() -> {
                try {
                    server.stop();
                    server.destroy();
                } catch (LifecycleException e) {
                    log().error("Shutdown via runtime request failed: {}", e.getMessage(), e);
                } finally {
                    latch.countDown();
                }
            });
        } else {
            latch.countDown();
        }

        log().info("{} running (pid {}, press Ctrl+C / send SIGTERM to stop)",
                Version.serverInfo(), ProcessHandle.current().pid());
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        System.exit(exitCodeOf(runtime));
    }

    private static int exitCodeOf(OwcRuntime runtime) {
        if (runtime instanceof com.openweb.owc.core.runtime.DefaultOwcRuntime defaultRuntime) {
            return defaultRuntime.exitCode();
        }
        return 0;
    }

    /** baseDir/apps 目录是否存在（空目录也启用 deployer：运行期放入制品即可自动部署）。 */
    private static boolean hasAppsDirectory(Path baseDir) {
        try {
            return Files.isDirectory(baseDir.toAbsolutePath().normalize().resolve("apps"));
        } catch (Exception e) {
            return false;
        }
    }

    private static void reportStartupFailure(Path baseDir, Throwable failure) {
        try {
            Files.createDirectories(baseDir.resolve("logs"));
            Path report = baseDir.resolve("logs").resolve("startup-failure.log");
            String message = "[" + java.time.LocalDateTime.now() + "] " + failure + System.lineSeparator();
            Files.writeString(report, message, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            System.err.println("Failed to write startup-failure.log: " + e.getMessage());
        }
    }

    private static void printUsage() {
        System.out.println("""
                OpenWeb Container (OWC)
                Usage: java -jar owc-server.jar [options]
                  --baseDir DIR   运行基目录（默认当前目录）
                  --config FILE   配置文件（默认 conf/server.json）
                  --port N        HTTP 端口（默认 8080，0=随机）
                  --debug         开发/调试模式
                  --version       显示版本
                  --help          显示本帮助
                """);
    }

    /** 极简命令行选项解析（完整 CLI 由 owc-cli 提供，Phase 6）。 */
    private static final class Options {
        private Path baseDir;
        private Path configFile;
        private Integer port;
        private boolean debug;
        private boolean version;
        private boolean help;

        static Options parse(String[] args) {
            Options options = new Options();
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "--help", "-h" -> options.help = true;
                    case "--version", "-v" -> options.version = true;
                    case "--debug" -> options.debug = true;
                    case "--baseDir" -> options.baseDir = Path.of(requireValue(args, ++i, arg));
                    case "--config" -> options.configFile = Path.of(requireValue(args, ++i, arg));
                    case "--port" -> options.port = parsePort(requireValue(args, ++i, arg));
                    default -> {
                        if (arg.startsWith("--baseDir=")) {
                            options.baseDir = Path.of(arg.substring("--baseDir=".length()));
                        } else if (arg.startsWith("--config=")) {
                            options.configFile = Path.of(arg.substring("--config=".length()));
                        } else if (arg.startsWith("--port=")) {
                            options.port = parsePort(arg.substring("--port=".length()));
                        } else {
                            throw new IllegalArgumentException("Unknown argument: " + arg);
                        }
                    }
                }
            }
            return options;
        }

        private static String requireValue(String[] args, int index, String option) {
            if (index >= args.length) {
                throw new IllegalArgumentException("Missing value for " + option);
            }
            return args[index];
        }

        private static int parsePort(String value) {
            try {
                int port = Integer.parseInt(value);
                if (port < 0 || port > 65535) {
                    throw new IllegalArgumentException("port must be in [0, 65535]: " + value);
                }
                return port;
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Invalid port: " + value, e);
            }
        }

        private Path baseDir() {
            return baseDir;
        }

        private Path configFile() {
            return configFile;
        }

        private Integer port() {
            return port;
        }

        private boolean debug() {
            return debug;
        }

        private boolean version() {
            return version;
        }

        private boolean help() {
            return help;
        }
    }
}
