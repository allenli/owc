package com.openweb.owc.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.core.Version;
import com.openweb.owc.security.Pbkdf2PasswordHash;

class CliMainTest {

    @TempDir
    Path tempDir;

    private record Run(int code, String out, String err) {
    }

    private Run run(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = CliMain.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Run(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void versionAndHelpAndUsageErrors() {
        Run version = run("version");
        assertThat(version.code()).isZero();
        assertThat(version.out()).contains("OpenWeb Container").contains(Version.VERSION);

        Run help = run("help");
        assertThat(help.code()).isZero();
        assertThat(help.out()).contains("status").contains("deploy").contains("check");

        Run none = run();
        assertThat(none.code()).isEqualTo(2);
        assertThat(none.err()).contains("Usage");

        Run unknown = run("frobnicate");
        assertThat(unknown.code()).isEqualTo(2);
        assertThat(unknown.err()).contains("unknown command");

        Run missingArg = run("deploy");
        assertThat(missingArg.code()).isEqualTo(2);
        assertThat(missingArg.err()).contains("deploy requires");
    }

    private Path prepareBase() throws Exception {
        Path base = tempDir.resolve("base");
        Path conf = base.resolve("conf");
        Files.createDirectories(conf);
        Files.setPosixFilePermissions(conf, EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
        Pbkdf2PasswordHash hasher = new Pbkdf2PasswordHash(1000);
        Path users = conf.resolve("mgmt-users");
        Files.writeString(users, "admin:admin:" + hasher.hash("admin-token") + "\n");
        Files.setPosixFilePermissions(users, EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE));
        Files.writeString(conf.resolve("server.json"), """
                {
                  "server": { "name": "OpenWeb Container", "showServerInfo": false, "development": false },
                  "connectors": [ { "name": "http", "port": 8080, "bind": "0.0.0.0", "protocol": "HTTP/1.1" } ],
                  "limits": { "maxConnections": 8192, "acceptCount": 100, "maxThreads": 200,
                              "connectionTimeoutMs": 60000, "headerTimeoutMs": 20000, "writeTimeoutMs": 60000,
                              "maxKeepAliveRequests": 100, "maxRequestLineSize": 8192, "maxHeaderSize": 16384,
                              "maxHeaderCount": 100, "maxRequestBodySize": 10485760 },
                  "session": { "cookieName": "JSESSIONID", "timeoutMin": 30, "httpOnly": true, "sameSite": "Lax" },
                  "management": { "bind": "127.0.0.1", "port": 9080, "auth": "token", "rateLimitPerSec": 10, "audit": true }
                }
                """);
        return base;
    }

    @Test
    void checkPassesOnSecureConfiguration() throws Exception {
        Path base = prepareBase();
        Run run = run("check", "--baseDir", base.toString());
        assertThat(run.code()).isZero();
        assertThat(run.out()).contains("[PASS]").contains("owc check:").contains("OK");
        assertThat(run.out()).contains("M-01").contains("H-08").contains("S-01");
        assertThat(run.err()).isEmpty();
    }

    @Test
    void checkReportsBlockingIssuesWithExitCode3() throws Exception {
        Path base = tempDir.resolve("badbase");
        Files.createDirectories(base.resolve("conf"));
        Files.writeString(base.resolve("conf").resolve("server.json"), """
                {
                  "server": { "development": true },
                  "management": { "bind": "0.0.0.0", "auth": "none", "audit": false },
                  "session": { "httpOnly": false }
                }
                """);
        Run run = run("check", "--baseDir", base.toString());
        assertThat(run.code()).isEqualTo(3);
        assertThat(run.out()).contains("[FAIL]").contains("M-01").contains("M-02").contains("M-05")
                .contains("S-01").contains("BLOCKED");
        // OWC-CONFIG2 D3：development=true 改为诊断模式（DEBUG 日志），H-08 从 ERROR 降为 WARN。
        assertThat(run.out()).contains("[WARN]").contains("M-04").contains("H-08");
    }

    @Test
    void checkSupportsExplicitConfigPath() throws Exception {
        Path base = prepareBase();
        Path custom = tempDir.resolve("custom-server.json");
        Files.copy(base.resolve("conf").resolve("server.json"), custom);
        Run run = run("check", "--config", custom.toString(), "--baseDir", base.toString());
        assertThat(run.code()).isZero();
        assertThat(run.out()).contains("owc check:");
    }
}
