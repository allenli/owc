package com.openweb.owc.waf;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code XML} 集合（§18.10）：XML 请求体的安全解析（禁 DTD/XXE）与 {@code XML:/*} / {@code XML://@*} 取值；
 * CRS 规则经 XML 变量命中；{@code tx.crs_xml_attr_inspect} 属性门控；畸形/非 XML/无 DOCTYPE 边界。
 */
class WafXmlVariableTest {

    @TempDir
    Path tempDir;

    private static final String SCRIPT = "<script>alert(1)</script>";
    private static final String SCRIPT_ESC = "&lt;script&gt;alert(1)&lt;/script&gt;";

    private static WafRequestContext xml(String body, String contentType) {
        Map<String, List<String>> h = new LinkedHashMap<>();
        h.put("Host", List.of("example.test"));
        h.put("Content-Type", List.of(contentType));
        return WafRequestContext.forTest("POST", "/api", null, body, h, "203.0.113.9");
    }

    private static WafRequestContext xml(String body) {
        return xml(body, "application/xml");
    }

    private static WafEngine engine() throws Exception {
        WafRuleSet rs = WafRuleSetLoader.load(WafConfig.defaults(null));
        return new WafEngine(rs, WafExclusions.empty(), 1, 5, 3000);
    }

    private static WafEngine engine(WafConfig.CrsOptions crs) throws Exception {
        WafRuleSet rs = WafRuleSetLoader.load(WafConfig.defaults(null));
        return new WafEngine(rs, WafExclusions.empty(), 1, 5, 3000, 1024, -1L, 2, crs);
    }

    private static WafEngine customEngine(String conf) {
        SecRuleParser.Result r = SecRuleParser.parse("custom.conf", conf, null);
        assertThat(r.skipped).as("custom rules should parse: %s", r.skipped).isEmpty();
        WafRuleSet rs = new WafRuleSet("custom", "1", "test", "", "", "test", List.of("custom.conf"),
                r.rules, r.skipped, r.warnings, System.currentTimeMillis(), false);
        return new WafEngine(rs, WafExclusions.empty(), 1, 5, 3000, 1024, -1L, 2);
    }

    private static boolean hasRule(WafVerdict v, int id) {
        return v.matches().stream().anyMatch(m -> m.ruleId() == id);
    }

    @Test
    void xmlElementTextValuesAreExposedAndInspectedByCrs() throws Exception {
        WafRequestContext ctx = xml("<root><msg>" + SCRIPT_ESC + "</msg></root>");
        List<WafRequestContext.Value> vals = ctx.xmlValues("/*");
        assertThat(vals).isNotEmpty();
        assertThat(vals.get(0).value()).isEqualTo(SCRIPT); // 根 textContent 已做 XML 实体解码
        assertThat(vals.get(0).name()).isEqualTo("/*");

        WafEngine e = engine();
        WafVerdict v = e.evaluate(ctx);
        assertThat(v.matched()).as("XSS payload in XML element text via XML:/*").isTrue();
        assertThat(hasRule(v, 941160)).isTrue();
        assertThat(v.matches()).anyMatch(m -> "XML:/*".equals(m.matchedVar()));
        // 含 XML 的 POST 不应被误判为表单参数（没有 ARGS 值）
        assertThat(ctx.allArgs()).isEmpty();
    }

    @Test
    void xmlAttributeValuesAreInspectedByDefaultAndCanBeGatedOff() throws Exception {
        // GHSA-6jp8-c2w2-x7wr 形态：payload 只在属性值里（元素文本为空）
        WafRequestContext ctx = xml("<root><a probe=\"" + SCRIPT_ESC + "\"/></root>");
        assertThat(ctx.xmlValues("/*")).isEmpty(); // 元素文本为空
        List<WafRequestContext.Value> attrs = ctx.xmlValues("//@*");
        assertThat(attrs).hasSize(1);
        assertThat(attrs.get(0).value()).isEqualTo(SCRIPT);

        // OWC 默认 crs.xmlAttrInspect=true → tx.crs_xml_attr_inspect=1 → 941160 命中属性中的 XSS
        WafEngine on = engine();
        assertThat(hasRule(on.evaluate(ctx), 941160)).as("XML://@* inspected by default").isTrue();

        // 关闭属性检查（等价 CRS LTS 的 crs_xml_attr_inspect=0 / 901181 ctl 移除目标）→ 属性不参与匹配
        WafEngine off = engine(new WafConfig.CrsOptions(255, 100, 400, 64_000, false, false));
        WafVerdict offV = off.evaluate(ctx);
        assertThat(hasRule(offV, 941160)).as("XML://@* gated off").isFalse();
        // 但元素文本仍照常检查
        assertThat(hasRule(off.evaluate(xml("<root><msg>" + SCRIPT_ESC + "</msg></root>")), 941160)).isTrue();
    }

    @Test
    void doctypeAndExternalEntitiesAreRejectedWithoutResolvingFiles() throws Exception {
        Path secret = tempDir.resolve("secret.txt");
        Files.writeString(secret, SCRIPT, StandardCharsets.UTF_8);
        // XXE：外部实体指向本地文件；若被解析，XML:/* 会包含 <script>alert(1)</script> 而命中 941160
        String xxe = "<?xml version=\"1.0\"?>\n"
                + "<!DOCTYPE root [<!ENTITY xxe SYSTEM \"" + secret.toUri() + "\">]>\n"
                + "<root><msg>&xxe;</msg></root>";
        WafRequestContext ctx = xml(xxe);
        // 安全解析拒绝 DOCTYPE；回退仅做字符串级去标签 + 标准实体解码：未知实体 &xxe; 原样保留，不读文件
        assertThat(ctx.xmlValues("/*")).as("XXE must not leak file content into XML values")
                .noneMatch(v -> v.value().contains("<script"));
        assertThat(ctx.xmlValues("//@*")).isEmpty();
        WafEngine e = engine();
        assertThat(hasRule(e.evaluate(ctx), 941160)).as("external entity content must not be inspected").isFalse();

        // 内部实体（billion laughs 的简化形态）同样不展开
        String internal = "<?xml version=\"1.0\"?><!DOCTYPE root [<!ENTITY x \"" + SCRIPT_ESC + "\">]>"
                + "<root><msg>&x;</msg></root>";
        assertThat(xml(internal).xmlValues("/*")).noneMatch(v -> v.value().contains("<script"));

        // 但「加 DOCTYPE」不能绕过检查：DOCTYPE 被拒后回退到文本/属性扫描，payload 仍被 941160 检出
        WafRequestContext dtdText = xml("<?xml version=\"1.0\"?><!DOCTYPE root><root><msg>" + SCRIPT_ESC
                + "</msg></root>");
        assertThat(hasRule(e.evaluate(dtdText), 941160)).as("DOCTYPE must not bypass XML text inspection").isTrue();
        WafRequestContext dtdAttr = xml("<?xml version=\"1.0\"?><!DOCTYPE root><root><a probe=\"" + SCRIPT_ESC
                + "\"/></root>");
        assertThat(dtdAttr.xmlValues("//@*")).anyMatch(v -> v.value().equals(SCRIPT));
        assertThat(hasRule(e.evaluate(dtdAttr), 941160)).as("DOCTYPE must not bypass XML attribute inspection").isTrue();
    }

    @Test
    void malformedXmlFallsBackToTextScanningAndNonXmlContentTypesYieldEmptyValues() throws Exception {
        // 畸形 XML：安全解析失败 → 回退到「去标签 + 标准实体解码」的文本扫描（不抛异常、不因此绕过）
        WafRequestContext broken = xml("<root><msg>" + SCRIPT_ESC);
        assertThat(broken.xmlValues("/*")).anyMatch(v -> v.value().contains(SCRIPT));
        WafEngine e = engine();
        assertThat(hasRule(e.evaluate(broken), 941160)).as("malformed XML fallback text inspection").isTrue();
        assertThat(broken.xmlValues("//@*")).isEmpty();
        // 畸形 XML 的属性回退：正则提取属性值 + 实体解码 → 仍可被 XML://@* 检查
        WafRequestContext brokenAttr = xml("<root><a probe=\"" + SCRIPT_ESC + "\">");
        assertThat(brokenAttr.xmlValues("//@*")).anyMatch(v -> v.value().equals(SCRIPT));
        assertThat(hasRule(e.evaluate(brokenAttr), 941160)).isTrue();

        // 非 XML 的 Content-Type 不解析 XML（即使 body 长得像 XML）
        WafRequestContext plain = xml("<root><msg>" + SCRIPT_ESC + "</msg></root>", "text/plain");
        assertThat(plain.xmlValues("/*")).isEmpty();
        WafRequestContext form = xml("<root><msg>" + SCRIPT_ESC + "</msg></root>",
                "application/x-www-form-urlencoded");
        assertThat(form.xmlValues("/*")).isEmpty();

        // text/xml / application/soap+xml / +xml 都按 XML 处理
        for (String ct : new String[] {"text/xml", "text/xml; charset=UTF-8", "application/soap+xml",
                "application/atom+xml;charset=utf-8", "APPLICATION/XML"}) {
            WafRequestContext c = xml("<root><msg>" + SCRIPT_ESC + "</msg></root>", ct);
            assertThat(c.xmlValues("/*")).as("content-type=%s", ct).isNotEmpty();
        }
    }

    @Test
    void xmlSelectorsAreBoundedAndSurviveNamespacedDocuments() {
        // 带命名空间前缀的 XML：/* 与 //@* 仍可求值
        WafRequestContext ns = xml("<s:root xmlns:s=\"urn:test\"><s:item s:attr=\"a\">hello</s:item></s:root>");
        assertThat(ns.xmlValues("/*")).anyMatch(v -> v.value().contains("hello"));
        assertThat(ns.xmlValues("//@*")).anyMatch(v -> v.value().equals("a"));
        // 不支持的 XPath / 空选择器不抛
        assertThat(ns.xmlValues("//*[bogus(")).isEmpty();
        assertThat(ns.xmlValues(null)).isNotEmpty();

        // 大量文本节点/属性：单选择器返回有界（XML_MAX_VALUES），不会无限膨胀
        StringBuilder sb = new StringBuilder("<root>");
        for (int i = 0; i < 400; i++) {
            sb.append("<a k").append(i).append("=\"v").append(i).append("\">t").append(i).append("</a>");
        }
        sb.append("</root>");
        WafRequestContext big = xml(sb.toString());
        assertThat(big.xmlValues("//@*")).hasSize(WafRequestContext.XML_MAX_VALUES);
        assertThat(big.xmlValues("/*")).hasSizeLessThanOrEqualTo(WafRequestContext.XML_MAX_VALUES);
    }

    @Test
    void payloadAfterLongRootTextIsStillCaughtViaPerTextNodeValues() throws Exception {
        // 根 textContent 超 1024 字符值上限时，单值会被截断；但叶子文本节点各自成值 → 尾部 payload 仍被检查
        String body = "<root><pad>" + "a".repeat(3000) + "</pad><msg>" + SCRIPT_ESC + "</msg></root>";
        WafRequestContext ctx = xml(body);
        assertThat(ctx.xmlValues("/*")).anyMatch(v -> v.value().equals(SCRIPT));
        WafEngine e = engine();
        assertThat(hasRule(e.evaluate(ctx), 941160)).as("payload beyond root-text value cap still scanned").isTrue();
    }

    // ================================================================== §18.11 XPath 完整度 / xmlns

    @Test
    void xpathPredicatesAttributesTextUnionAndScalarSemantics() {
        String body = "<root id=\"root-1\"><item id=\"1\" kind=\"a\">first</item>"
                + "<item id=\"2\" kind=\"b\">second-payload</item>"
                + "<other>third-payload</other></root>";
        WafRequestContext ctx = xml(body);
        // 属性选择：XML:/*/@attr（根元素属性）与 //item/@attr（任意深度元素属性）
        assertThat(ctx.xmlValues("/*/@id")).extracting(WafRequestContext.Value::value)
                .containsExactly("root-1");
        assertThat(ctx.xmlValues("//item/@id")).extracting(WafRequestContext.Value::value)
                .containsExactly("1", "2");
        // 谓词 / 属性谓词 / text() / 位置函数 / local-name()
        assertThat(ctx.xmlValues("//item[@id='2']")).extracting(WafRequestContext.Value::value)
                .containsExactly("second-payload");
        assertThat(ctx.xmlValues("//item[@kind='b']/text()")).extracting(WafRequestContext.Value::value)
                .containsExactly("second-payload");
        assertThat(ctx.xmlValues("//item[last()]")).extracting(WafRequestContext.Value::value)
                .containsExactly("second-payload");
        assertThat(ctx.xmlValues("//item[position()=1]")).extracting(WafRequestContext.Value::value)
                .containsExactly("first");
        // /*[1] 走通用 XPath（非精确 "/*" 快路径）：根元素 textContent
        assertThat(ctx.xmlValues("/*[1]")).anyMatch(v -> v.value().equals("firstsecond-payloadthird-payload"));
        // 默认命名空间文档：XPath 1.0 下用 local-name() 选取（无前缀绑定也能工作）
        WafRequestContext defNs = xml("<root xmlns=\"urn:default\"><item>ns-text-payload</item></root>");
        assertThat(defNs.xmlValues("//*[local-name()='item']")).extracting(WafRequestContext.Value::value)
                .containsExactly("ns-text-payload");
        // 仅节点集结果（ModSecurity v2 语义）：count() 等标量表达式不产生值；非法表达式不抛
        assertThat(ctx.xmlValues("count(//item)")).isEmpty();
        assertThat(ctx.xmlValues("//item[")).isEmpty();

        // 规则端到端：XPath union 用 \| 转义；多 XML 变量用未转义 | 分隔；属性谓词/属性选择
        WafEngine e = customEngine("""
                SecRule XML://item\\|//other "@rx third-payload" "id:990301,phase:2,block,msg:'xpath union'"
                SecRule XML://item "@streq second-payload" "id:990302,phase:2,block,msg:'xpath predicate'"
                SecRule XML://item[@id='2']|XML://other "@streq third-payload" "id:990303,phase:2,block,msg:'multi XML targets'"
                SecRule XML:/*/@id "@streq root-1" "id:990304,phase:2,block,msg:'attribute selector'"
                """);
        WafVerdict v = e.evaluate(ctx);
        assertThat(hasRule(v, 990301)).as("XPath union via escaped pipe: %s", v.matches()).isTrue();
        assertThat(hasRule(v, 990302)).as("XPath predicate selector").isTrue();
        assertThat(hasRule(v, 990303)).as("multiple XML targets in variable list").isTrue();
        assertThat(hasRule(v, 990304)).as("XML:/*/@id attribute values").isTrue();
        // 属性谓词 + 属性轴组合：XML://item[@id='2']/@kind
        WafEngine e2 = customEngine("""
                SecRule XML://item[@id='2']/@kind "@streq b" "id:990305,phase:2,block,msg:'attr predicate value'"
                """);
        assertThat(hasRule(e2.evaluate(ctx), 990305)).isTrue();
    }

    @Test
    void xmlnsActionBindsXPathNamespacesPerRule() {
        String body = "<xq:employees xmlns:xq=\"http://www.example.com/employees\">"
                + "<employee><name>Fred Jones</name></employee></xq:employees>";
        WafRequestContext ctx = xml(body);
        // 无 xmlns 绑定：前缀未解析 → 空（不抛）
        assertThat(ctx.xmlValues("/xq:employees/employee/name/text()")).isEmpty();
        // 显式绑定（与 ModSecurity xmlns 动作一致）→ 正常求值
        Map<String, String> ns = Map.of("xq", "http://www.example.com/employees");
        assertThat(ctx.xmlValues("/xq:employees/employee/name/text()", ns))
                .extracting(WafRequestContext.Value::value).containsExactly("Fred Jones");
        // 错误 URI → 不匹配
        assertThat(ctx.xmlValues("/xq:employees/employee/name/text()", Map.of("xq", "http://other.example/ns")))
                .isEmpty();

        // 规则：同一 selector 三条规则（无绑定 / 错误绑定 / 正确绑定）→ 只有正确绑定命中；
        // 同时验证 XML 值缓存按 xmlns 绑定区分（否则先求值的空结果会污染后一条规则）。
        WafEngine e = customEngine("""
                SecRule XML:/xq:employees/employee/name/text() "@rx Fred" "id:990311,phase:2,block,msg:'no xmlns binding'"
                SecRule XML:/xq:employees/employee/name/text() "@rx Fred" "id:990312,phase:2,block,msg:'wrong xmlns binding',xmlns:xq=http://other.example/ns"
                SecRule XML:/xq:employees/employee/name/text() "@rx Fred" "id:990313,phase:2,block,msg:'bound xmlns',xmlns:xq=http://www.example.com/employees"
                """);
        WafVerdict v = e.evaluate(ctx);
        assertThat(hasRule(v, 990311)).as("no xmlns → prefix unresolved").isFalse();
        assertThat(hasRule(v, 990312)).as("wrong xmlns URI → no match").isFalse();
        assertThat(hasRule(v, 990313)).as("xmlns:prefix=uri binds XPath prefix: %s", v.matches()).isTrue();
        // 绑定只作用于带 xmlns 的规则：把 name 换成不含 Fred 时全部不命中
        WafVerdict benign = e.evaluate(xml("<xq:employees xmlns:xq=\"http://www.example.com/employees\">"
                + "<employee><name>Alice</name></employee></xq:employees>"));
        assertThat(benign.matched()).isFalse();
    }

    @Test
    void billionLaughsAndExternalDtdAreRejectedWithBoundedNoExpansion() throws Exception {
        Path secret = tempDir.resolve("dtd-secret.txt");
        Files.writeString(secret, SCRIPT, StandardCharsets.UTF_8);
        // 外部 DTD（SYSTEM）：实体声明在外部 .dtd —— DOCTYPE 被拒、外部 DTD 不加载 → 不读文件、不泄露
        Path dtd = tempDir.resolve("evil.dtd");
        Files.writeString(dtd, "<!ENTITY leak SYSTEM \"" + secret.toUri() + "\">", StandardCharsets.UTF_8);
        String externalDtd = "<?xml version=\"1.0\"?>\n<!DOCTYPE root SYSTEM \"" + dtd.toUri() + "\">\n"
                + "<root><msg>&leak;</msg></root>";
        WafRequestContext ext = xml(externalDtd);
        assertThat(ext.xmlValues("/*")).noneMatch(v -> v.value().contains("<script"));
        assertThat(hasRule(engine().evaluate(ext), 941160)).isFalse();

        // 参数实体（%pe;）：同样不展开/不读文件
        String paramEntity = "<?xml version=\"1.0\"?>\n<!DOCTYPE root [<!ENTITY % pe SYSTEM \""
                + secret.toUri() + "\"> %pe;]>\n<root><msg>hello</msg></root>";
        WafRequestContext pe = xml(paramEntity);
        assertThat(pe.xmlValues("/*")).noneMatch(v -> v.value().contains("<script"));

        // billion laughs（10 层 × 每层 10 次引用；若展开约 10^10 字符）：
        // 安全解析拒绝 DOCTYPE → 回退只做字符串级处理；必须快速完成、值有界、绝不展开实体。
        StringBuilder sb = new StringBuilder("<?xml version=\"1.0\"?>\n<!DOCTYPE lolz [<!ENTITY lol \"lol\">");
        for (int i = 2; i <= 10; i++) {
            sb.append("<!ENTITY lol").append(i).append(" \"");
            sb.append(("&lol" + (i == 2 ? "" : String.valueOf(i - 1)) + ";").repeat(10)).append("\">");
        }
        sb.append("]>\n<lolz>&lol10;</lolz>");
        String bomb = sb.toString();
        long t0 = System.nanoTime();
        WafRequestContext bc = xml(bomb);
        List<WafRequestContext.Value> vals = bc.xmlValues("/*");
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(ms).as("billion laughs must be rejected fast without expansion (took %dms)", ms)
                .isLessThan(2000);
        assertThat(vals).isNotEmpty();
        assertThat(vals).allMatch(v -> v.value().length() < 10_000);
        assertThat(vals).noneMatch(v -> v.value().contains("lollol"));
        // 回退只保留未展开的实体引用文本（&lol10;），不包含实体声明值
        assertThat(vals).anyMatch(v -> v.value().contains("&lol10;"));
        // 后面再放真实 payload（不在实体里）仍会被回退扫描检出 → DOCTYPE 不能用来绕过
        String bombWithPayload = bomb.replace("&lol10;", SCRIPT_ESC + "&lol10;");
        assertThat(hasRule(engine().evaluate(xml(bombWithPayload)), 941160))
                .as("payload after DOCTYPE still scanned").isTrue();
    }
}
