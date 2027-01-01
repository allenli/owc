package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.LoggingEvent;

import com.openweb.owc.bootstrap.logging.MaskingMessageConverter;
import com.openweb.owc.security.SensitiveDataMasker;

/**
 * R7-A4（R6 M12）回归：logback {@code %mask} converter。
 *
 * <ul>
 *   <li>{@link SensitiveDataMasker#maskMessage(String)}：password/token/api_key 等键值、JSON 引号键值、
 *       Authorization/Cookie 头、独立 Bearer token 脱敏；非敏感内容原样保留；幂等。</li>
 *   <li>{@link MaskingMessageConverter}：对 ILoggingEvent 的格式化消息应用脱敏。</li>
 *   <li>实际 classpath {@code logback.xml} 加载（conversionRule + FILE appender pattern {@code %mask}）后
 *       写日志文件，断言日志中敏感值已脱敏、非敏感内容保留、pattern 其他部分不变。</li>
 * </ul>
 */
class R7FixServletA4MaskTest {

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // 1) SensitiveDataMasker.maskMessage corpus
    // ------------------------------------------------------------------

    @Test
    void maskMessageMasksSensitiveFieldsAndKeepsNonSensitiveContent() {
        // query / form 键值（& 分隔）
        assertThat(SensitiveDataMasker.maskMessage(
                "login user=alice password=SuperSecret123&token=tok_ABC&api_key=KEY999 path=/index.html"))
                .isEqualTo("login user=alice password=***&token=***&api_key=*** path=/index.html");

        // 空格分隔键值 + 其他敏感键（secret / access_token / jsessionid）
        assertThat(SensitiveDataMasker.maskMessage("secret=s3cr3t access_token=AT-1 jsessionid=SID-1 count=42"))
                .isEqualTo("secret=*** access_token=*** jsessionid=*** count=42");

        // ; 分隔（query 允许 ;）
        assertThat(SensitiveDataMasker.maskMessage("password=pw;token=tk;theme=dark"))
                .isEqualTo("password=***;token=***;theme=dark");

        // JSON 引号键值：只掩敏感值，保留其他字段与结构
        assertThat(SensitiveDataMasker.maskMessage(
                "{\"user\":\"alice\",\"password\":\"s3cret\",\"token\":\"t0k\",\"page\":3}"))
                .isEqualTo("{\"user\":\"alice\",\"password\":\"***\",\"token\":\"***\",\"page\":3}");

        // 单引号 / 冒号空白形式
        assertThat(SensitiveDataMasker.maskMessage("password: hunter2, note='keep me'"))
                .isEqualTo("password: ***, note='keep me'");

        // Authorization：保留 scheme 前缀
        assertThat(SensitiveDataMasker.maskMessage("Authorization: Bearer abc.def.ghi"))
                .isEqualTo("Authorization: Bearer ***");
        assertThat(SensitiveDataMasker.maskMessage("Proxy-Authorization=Basic dXNlcjpwYXNz"))
                .isEqualTo("Proxy-Authorization=Basic ***");

        // Cookie / Set-Cookie：整值打码（含 ; 分隔的多个 cookie）
        assertThat(SensitiveDataMasker.maskMessage("Cookie: JSESSIONID=abc123; theme=dark"))
                .isEqualTo("Cookie: ***");
        assertThat(SensitiveDataMasker.maskMessage("Set-Cookie: JSESSIONID=abc; Path=/; HttpOnly"))
                .isEqualTo("Set-Cookie: ***");

        // 独立 Bearer token（无字段名上下文）
        assertThat(SensitiveDataMasker.maskMessage("upstream said Bearer abc.def.ghi then closed"))
                .isEqualTo("upstream said Bearer *** then closed");

        // 非敏感内容原样保留
        String plain = "request completed status=200 user=alice items=3 path=/api/orders/42 elapsedMs=12";
        assertThat(SensitiveDataMasker.maskMessage(plain)).isEqualTo(plain);
        assertThat(SensitiveDataMasker.maskMessage(null)).isNull();
        assertThat(SensitiveDataMasker.maskMessage("")).isEmpty();

        // 幂等：已脱敏消息再处理不变化、不产生重复 ***
        String masked = SensitiveDataMasker.maskMessage(
                "user=alice password=pw token=tk Authorization: Bearer abc.def Cookie: JSESSIONID=xyz");
        assertThat(SensitiveDataMasker.maskMessage(masked)).isEqualTo(masked);
    }

    // ------------------------------------------------------------------
    // 2) converter unit (ILoggingEvent)
    // ------------------------------------------------------------------

    private static String runConverter(String message) {
        LoggerContext ctx = new LoggerContext();
        Logger logger = ctx.getLogger("r7.a4.mask.unit");
        LoggingEvent event = new LoggingEvent(MaskingMessageConverter.class.getName(), logger, Level.INFO,
                message, null, null);
        MaskingMessageConverter converter = new MaskingMessageConverter();
        converter.setContext(ctx);
        converter.start();
        return converter.convert(event);
    }

    @Test
    void maskingMessageConverterMasksFormattedEventMessage() {
        assertThat(runConverter("GET /x?password=SuperSecret123&token=tok_ABC&api_key=KEY999 user=alice"))
                .isEqualTo("GET /x?password=***&token=***&api_key=*** user=alice");
        assertThat(runConverter("Authorization: Bearer abc.def.ghi"))
                .isEqualTo("Authorization: Bearer ***");
        assertThat(runConverter("plain non-sensitive message"))
                .isEqualTo("plain non-sensitive message");
    }

    // ------------------------------------------------------------------
    // 3) actual logback.xml: conversionRule + %mask in FILE appender pattern
    // ------------------------------------------------------------------

    @Test
    void classpathLogbackConfigAppliesMaskConversion() throws Exception {
        Path home = tempDir.resolve("owc-home");
        Files.createDirectories(home);
        String previousHome = System.getProperty("owc.home");
        LoggerContext ctx = new LoggerContext();
        // 独立 LoggerContext 不经 LoggerFactory 初始化 → 需显式安装 MDC adapter（否则 appender 因 mdcAdapter==null 抛 NPE）
        ctx.setMDCAdapter(new ch.qos.logback.classic.util.LogbackMDCAdapter());
        System.setProperty("owc.home", home.toString());
        try {
            JoranConfigurator configurator = new JoranConfigurator();
            configurator.setContext(ctx);
            try (InputStream in = R7FixServletA4MaskTest.class.getClassLoader().getResourceAsStream("logback.xml")) {
                assertThat(in).as("owc-bootstrap logback.xml on test classpath").isNotNull();
                configurator.doConfigure(in);
            }
            ctx.start();
            Logger logger = ctx.getLogger("r7.a4.mask.logback");
            logger.info("login user=alice password=SuperSecret123&token=tok_ABC&api_key=KEY999 path=/index.html");
            logger.info("Authorization: Bearer abc.def.ghi");
            logger.info("upstream Cookie: JSESSIONID=RAWSESSIONID; theme=dark");
            logger.info("plain informational message status=200");
            ctx.stop();
        } finally {
            if (previousHome == null) {
                System.clearProperty("owc.home");
            } else {
                System.setProperty("owc.home", previousHome);
            }
        }

        Path logFile = home.resolve("logs").resolve("owc.log");
        assertThat(logFile).as("logback FILE appender output under ${owc.home}/logs/owc.log").exists();
        String text = Files.readString(logFile, StandardCharsets.UTF_8);

        // 键值/query 脱敏 + 非敏感内容保留
        assertThat(text).contains("password=***&token=***&api_key=***")
                .contains("user=alice")
                .contains("path=/index.html");
        assertThat(text).doesNotContain("SuperSecret123").doesNotContain("tok_ABC").doesNotContain("KEY999");
        // Authorization 保留 scheme 前缀、Cookie 整值打码
        assertThat(text).contains("Authorization: Bearer ***").contains("Cookie: ***");
        assertThat(text).doesNotContain("abc.def.ghi").doesNotContain("RAWSESSIONID");
        // 非敏感日志完整保留
        assertThat(text).contains("plain informational message status=200");
        // 既有日志格式（时间/级别/线程/logger - message）保持不变；%mask 代替 %msg
        assertThat(text).containsPattern("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3} INFO  \\[.*?\\] r7\\.a4\\.mask\\.logback - login user=alice password=\\*\\*\\*");
    }
}
