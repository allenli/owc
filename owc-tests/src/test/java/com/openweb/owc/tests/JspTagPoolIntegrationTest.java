package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;
import com.openweb.owc.jsp.JspOptions;
import com.openweb.owc.jsp.JspServlet;
import owctest.tags.PoolTags;

/**
 * P2-7 JSP tag pool 端到端测试（classic Tag 实例按 (class, 属性集合) 复用）：
 * 跨调用/跨请求复用实例身份、循环/属性不串、异常实例不归还、嵌套/并发不共享实例；
 * SimpleTag 与 tag 文件处理器按规范不池化；JspServlet.destroy 清空池。
 */
class JspTagPoolIntegrationTest {

    @TempDir
    Path tempDir;

    private OwcServer server;
    private HttpClient http;
    private Path webappRoot;
    private Path workDir;
    private JspServlet jsp;

    private static final String POOL_TAGS_TLD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <taglib xmlns="https://jakarta.ee/xml/ns/jakartaee" version="3.0">
              <tlib-version>1.0</tlib-version>
              <short-name>pt</short-name>
              <uri>/pooltags</uri>
              <tag>
                <name>echo</name>
                <tag-class>owctest.tags.PoolTags$EchoTag</tag-class>
                <body-content>empty</body-content>
                <attribute><name>value</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
              </tag>
              <tag>
                <name>slow</name>
                <tag-class>owctest.tags.PoolTags$SlowEchoTag</tag-class>
                <body-content>empty</body-content>
                <attribute><name>value</name><required>true</required><rtexprvalue>true</rtexprvalue></attribute>
              </tag>
              <tag>
                <name>repeat</name>
                <tag-class>owctest.tags.PoolTags$RepeatTag</tag-class>
                <body-content>scriptless</body-content>
                <attribute><name>count</name><required>true</required><rtexprvalue>true</rtexprvalue><type>int</type></attribute>
              </tag>
              <tag>
                <name>attr</name>
                <tag-class>owctest.tags.PoolTags$AttrTag</tag-class>
                <body-content>empty</body-content>
                <attribute><name>value</name><required>false</required><rtexprvalue>true</rtexprvalue></attribute>
                <attribute><name>suffix</name><required>false</required><rtexprvalue>true</rtexprvalue></attribute>
              </tag>
              <tag>
                <name>fail</name>
                <tag-class>owctest.tags.PoolTags$FailTag</tag-class>
                <body-content>empty</body-content>
                <attribute><name>fail</name><required>false</required><rtexprvalue>true</rtexprvalue><type>boolean</type></attribute>
              </tag>
              <tag>
                <name>dyn</name>
                <tag-class>owctest.tags.PoolTags$DynTag</tag-class>
                <body-content>empty</body-content>
                <dynamic-attributes>true</dynamic-attributes>
              </tag>
              <tag>
                <name>nest</name>
                <tag-class>owctest.tags.PoolTags$NestTag</tag-class>
                <body-content>scriptless</body-content>
              </tag>
              <tag>
                <name>simple</name>
                <tag-class>owctest.tags.PoolTags$SimpleCountTag</tag-class>
                <body-content>empty</body-content>
                <attribute><name>value</name><required>false</required><rtexprvalue>true</rtexprvalue></attribute>
              </tag>
            </taglib>
            """;

    @BeforeEach
    void resetCounters() {
        PoolTags.EchoTag.reset();
        PoolTags.SlowEchoTag.reset();
        PoolTags.RepeatTag.reset();
        PoolTags.AttrTag.reset();
        PoolTags.FailTag.reset();
        PoolTags.NestTag.reset();
        PoolTags.DynTag.reset();
        PoolTags.SimpleCountTag.reset();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            if (server.getState() == LifecycleState.STARTED) {
                server.stop();
            }
            if (server.getState() != LifecycleState.DESTROYED) {
                server.destroy();
            }
        }
    }

    private void start(Map<String, String> files) throws Exception {
        webappRoot = tempDir.resolve("webapp");
        workDir = tempDir.resolve("work");
        Files.createDirectories(webappRoot);
        for (Map.Entry<String, String> entry : files.entrySet()) {
            Path file = webappRoot.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, entry.getValue(), StandardCharsets.UTF_8);
        }
        Path tld = webappRoot.resolve("WEB-INF/pooltags.tld");
        Files.createDirectories(tld.getParent());
        Files.writeString(tld, POOL_TAGS_TLD, StandardCharsets.UTF_8);
        JspOptions options = JspOptions.builder().development(true).taglibEnabled(true).build();
        jsp = new JspServlet(webappRoot, workDir, options);
        server = OwcServerBuilder.create()
                .baseDir(tempDir.resolve("base"))
                .port(0)
                .context(ctx -> ctx.addWelcomeFile("index.jsp"))
                .webapp(ctx -> ctx.addServlet("jsp", jsp).addMapping("*.jsp"))
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String page(String body) {
        return "<%@ page contentType=\"text/plain;charset=UTF-8\" %>"
                + "<%@ taglib prefix=\"pt\" uri=\"/pooltags\" %>" + body;
    }

    // ------------------------------------------------------------------

    @Test
    void classicTagInstanceIsReusedAcrossCallsAndRequestsWithReleasePerUse() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("echo.jsp", page("one=<pt:echo value=\"a\"/>|two=<pt:echo value=\"b\"/>"));
        start(files);

        HttpResponse<String> first = get("/echo.jsp");
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.body()).isEqualTo("one=[a#1]|two=[b#1]");
        assertThat(PoolTags.EchoTag.created()).isEqualTo(1);
        assertThat(PoolTags.EchoTag.starts()).isEqualTo(2);
        assertThat(PoolTags.EchoTag.ends()).isEqualTo(2);
        assertThat(PoolTags.EchoTag.releases()) // 每次调用仍恰好 release() 一次（语义不变）
                .isEqualTo(2);

        HttpResponse<String> second = get("/echo.jsp");
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(second.body()).as("跨请求复用同一实例（#1），属性值被重新 set").isEqualTo("one=[a#1]|two=[b#1]");
        assertThat(PoolTags.EchoTag.created()).as("未新建实例").isEqualTo(1);
        assertThat(PoolTags.EchoTag.starts()).isEqualTo(4);
        assertThat(PoolTags.EchoTag.ends()).isEqualTo(4);
        assertThat(PoolTags.EchoTag.releases()).isEqualTo(4);

        var stats = jsp.tagPoolStats();
        assertThat(stats.enabled()).isTrue();
        assertThat(stats.allocated()).isEqualTo(1);
        assertThat(stats.reused()).isEqualTo(3); // 第 2 次调用 + 第二次请求的 2 次调用
        assertThat(stats.recycled()).isEqualTo(4);
        assertThat(stats.discarded()).isZero();
        assertThat(stats.pooled()).isEqualTo(1);
        assertThat(stats.keys()).isEqualTo(1);
    }

    @Test
    void bodyTagLoopStateDoesNotLeakBetweenReusedCalls() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("repeat.jsp", page("<pt:repeat count=\"${param.n}\">R</pt:repeat>"));
        start(files);

        assertThat(get("/repeat.jsp?n=3").body()).isEqualTo("RRR|1:3|");
        assertThat(get("/repeat.jsp?n=2").body()).as("remaining 不残留：本次只重复 2 次").isEqualTo("RR|1:2|");
        assertThat(get("/repeat.jsp?n=0").body()).isEqualTo("|1:0|");
        assertThat(get("/repeat.jsp?n=4").body()).isEqualTo("RRRR|1:4|");

        assertThat(PoolTags.RepeatTag.created()).as("BodyTag 也池化复用").isEqualTo(1);
        assertThat(PoolTags.RepeatTag.releases()).isEqualTo(4);
        assertThat(jsp.tagPoolStats().allocated()).isEqualTo(1);
        assertThat(jsp.tagPoolStats().reused()).isEqualTo(3);
    }

    @Test
    void omittedOptionalAttributesDoNotLeakWhenAttributeSetDiffers() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("attr.jsp", page("<pt:attr value=\"A\" suffix=\"1\"/>|<pt:attr value=\"B\" suffix=\"2\"/>|"
                + "<pt:attr value=\"C\"/>|<pt:attr/>"));
        start(files);

        String expected = "attr=A1#1;|attr=B2#1;|attr=C#2;|attr=DEFAULT#3;";
        assertThat(get("/attr.jsp").body())
                .as("同属性集合复用；缺省可选属性回落到构造器默认值（不读上一次残留）")
                .isEqualTo(expected);
        assertThat(PoolTags.AttrTag.created()).isEqualTo(3);
        assertThat(get("/attr.jsp").body()).isEqualTo(expected);
        assertThat(PoolTags.AttrTag.created()).as("第二次请求三个 (class, 属性集合) 键均复用")
                .isEqualTo(3);
        assertThat(jsp.tagPoolStats().keys()).isEqualTo(3);
    }

    @Test
    void exceptionPathDoesNotReturnDirtyInstanceToPool() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("fail.jsp", page("<pt:fail fail=\"true\"/>"));
        files.put("ok.jsp", page("<pt:fail fail=\"false\"/>"));
        start(files);

        HttpResponse<String> failed = get("/fail.jsp");
        assertThat(failed.statusCode()).isEqualTo(500);
        assertThat(failed.body()).doesNotContain("planned tag failure").doesNotContain("Exception");
        assertThat(PoolTags.FailTag.created()).isEqualTo(1);
        assertThat(PoolTags.FailTag.starts()).isEqualTo(1);
        assertThat(PoolTags.FailTag.releases()).as("异常路径仍 release() 一次").isEqualTo(1);
        assertThat(jsp.tagPoolStats().pooled()).as("异常实例不归还").isZero();
        assertThat(jsp.tagPoolStats().discarded()).isEqualTo(1);

        HttpResponse<String> ok = get("/ok.jsp");
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(ok.body()).as("异常实例被丢弃，下一次拿到新实例 #2（不是脏实例 #1）").isEqualTo("ok#2");
        assertThat(PoolTags.FailTag.created()).isEqualTo(2);
        assertThat(PoolTags.FailTag.starts()).isEqualTo(2);
        assertThat(PoolTags.FailTag.releases()).isEqualTo(2);

        HttpResponse<String> okAgain = get("/ok.jsp");
        assertThat(okAgain.body()).isEqualTo("ok#2");
        assertThat(PoolTags.FailTag.created()).as("正常实例随后可复用").isEqualTo(2);
        assertThat(PoolTags.FailTag.starts()).isEqualTo(3);
        assertThat(PoolTags.FailTag.releases()).isEqualTo(3);
        assertThat(jsp.tagPoolStats().allocated()).isEqualTo(2);
        assertThat(jsp.tagPoolStats().reused()).isEqualTo(1);
    }

    @Test
    void nestedSameClassTagsUseDistinctInstancesSimultaneously() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("nest.jsp", page("<pt:nest>A<pt:nest>B</pt:nest>C</pt:nest>"));
        start(files);

        String expected = "<n1>A<n2>B</n2>C</n1>";
        assertThat(get("/nest.jsp").body()).as("外层/内层同时持有不同实例").isEqualTo(expected);
        assertThat(PoolTags.NestTag.created()).isEqualTo(2);
        assertThat(get("/nest.jsp").body()).isEqualTo(expected);
        assertThat(PoolTags.NestTag.created()).as("两次请求后仍只有 2 个实例").isEqualTo(2);
        assertThat(jsp.tagPoolStats().pooled()).isEqualTo(2);
        assertThat(jsp.tagPoolStats().reused()).isEqualTo(2);
    }

    @Test
    void dynamicAttributeUseIsNotReturnedToPoolSoAccumulatedStateNeverLeaks() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("dyn.jsp", page("<pt:dyn foo=\"a\" num=\"1\"/>|<pt:dyn foo=\"b\"/>"));
        start(files);

        assertThat(get("/dyn.jsp").body()).isEqualTo("dyn#1:foo=a;num=1;|dyn#2:foo=b;");
        assertThat(get("/dyn.jsp").body())
                .as("动态属性调用不归还池：每次都是全新实例（#3/#4），实现类自行累积的字段不跨调用/跨请求串状态")
                .isEqualTo("dyn#3:foo=a;num=1;|dyn#4:foo=b;");
        assertThat(PoolTags.DynTag.created()).isEqualTo(4);
        assertThat(PoolTags.DynTag.releases()).isEqualTo(4);
        assertThat(jsp.tagPoolStats().pooled()).isZero();
        assertThat(jsp.tagPoolStats().reused()).isZero();
        assertThat(jsp.tagPoolStats().discarded()).isEqualTo(4);
    }

    @Test
    void simpleTagsAndTagFileHandlersAreNotPooled() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("simple.jsp", page("<pt:simple value=\"a\"/><pt:simple value=\"b\"/>"));
        files.put("WEB-INF/tags/box.tag", "<%@ tag body-content=\"scriptless\" %>[<jsp:doBody/>]");
        files.put("tagfile.jsp", "<%@ page contentType=\"text/plain;charset=UTF-8\" %>"
                + "<%@ taglib prefix=\"tf\" tagdir=\"/WEB-INF/tags\" %><tf:box>X</tf:box><tf:box>Y</tf:box>");
        start(files);

        assertThat(get("/simple.jsp").body()).isEqualTo("simple[a#1]simple[b#2]");
        assertThat(get("/simple.jsp").body())
                .as("SimpleTag 不得缓存复用（Jakarta Pages 3.0 §7.1.5）：每次调用新建实例")
                .isEqualTo("simple[a#3]simple[b#4]");
        assertThat(PoolTags.SimpleCountTag.created()).isEqualTo(4);
        assertThat(PoolTags.SimpleCountTag.tags()).isEqualTo(4);
        assertThat(jsp.tagPoolStats().allocated()).as("SimpleTag 不经过池").isZero();
        assertThat(jsp.tagPoolStats().reused()).isZero();

        assertThat(get("/tagfile.jsp").body()).isEqualTo("[X][Y]");
        assertThat(get("/tagfile.jsp").body()).as("tag 文件（生成 SimpleTag 处理器）仍正常工作").isEqualTo("[X][Y]");
        assertThat(jsp.tagPoolStats().allocated()).as("tag 文件处理器不池化").isZero();
        assertThat(jsp.tagPoolStats().reused()).isZero();
    }

    @Test
    void concurrentRequestsNeverShareOneTagInstance() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("slow.jsp", page("<pt:slow value=\"${param.v}\"/>"));
        start(files);

        HttpResponse<String> warm = get("/slow.jsp?v=warm");
        assertThat(warm.statusCode()).isEqualTo(200);
        assertThat(warm.body()).isEqualTo("slow=[warm#1]");

        int n = 8;
        ExecutorService executor = Executors.newFixedThreadPool(n);
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < n; i++) {
                final String v = "t" + i;
                futures.add(executor.submit(() -> {
                    gate.await();
                    return get("/slow.jsp?v=" + v);
                }));
            }
            gate.countDown();
            for (int i = 0; i < n; i++) {
                HttpResponse<String> res = futures.get(i).get(20, TimeUnit.SECONDS);
                assertThat(res.statusCode()).isEqualTo(200);
                // 每个请求必须看到自己的 value：若并发共享实例，value 会被别的请求覆盖
                assertThat(res.body()).as("request %d", i).matches("slow=\\[t" + i + "#\\d+\\]");
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(PoolTags.SlowEchoTag.peak()).as("并发执行确有重叠（否则测试无意义）")
                .isGreaterThanOrEqualTo(2);
        assertThat(PoolTags.SlowEchoTag.created()).isGreaterThanOrEqualTo(2);
        assertThat(jsp.tagPoolStats().allocated()).isEqualTo(PoolTags.SlowEchoTag.created());

        // 并发结束后实例全部归还，后续串行请求继续复用
        int createdAfterBurst = PoolTags.SlowEchoTag.created();
        HttpResponse<String> after = get("/slow.jsp?v=after");
        assertThat(after.statusCode()).isEqualTo(200);
        Matcher m = Pattern.compile("slow=\\[after#(\\d+)\\]").matcher(after.body());
        assertThat(m.matches()).as("body=%s", after.body()).isTrue();
        assertThat(PoolTags.SlowEchoTag.created()).as("后续请求复用池中实例，不再新建")
                .isEqualTo(createdAfterBurst);
    }

    @Test
    void destroyClearsAndClosesTagPool() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("echo.jsp", page("<pt:echo value=\"a\"/>"));
        start(files);

        assertThat(get("/echo.jsp").body()).isEqualTo("[a#1]");
        assertThat(jsp.tagPoolStats().pooled()).isEqualTo(1);
        assertThat(jsp.tagPoolStats().closed()).isFalse();

        jsp.destroy();

        var stats = jsp.tagPoolStats();
        assertThat(stats.closed()).as("destroy 后池关闭").isTrue();
        assertThat(stats.pooled()).as("不再持有 tag 实例/Class 引用").isZero();
        assertThat(stats.keys()).isZero();
        assertThat(stats.cleared()).as("destroy 清掉的池化实例数").isEqualTo(1);
    }
}
