package com.openweb.owc.jsp.el;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * R7 SR-1 回归：{@code JspImportHandler} 负缓存的 configKey 必须保留 import 顺序。
 *
 * <p>{@code ImportHandler.resolveClass} 按 {@code importPackage} 顺序扫描包（同名时先命中者生效），
 * 同名类 {@code importClass} 以最后一次为准。若 configKey 排序后只保留集合，两个 import 集合相同但
 * 顺序不同的页面会共用负缓存：顺序 A 下未解析（如先命中接口抛 ELException）留下的否定结果，会让顺序 B
 * （本应解析到 public 具体类）直接返回 null → EL 语义跨页污染。</p>
 */
class JspImportNegativeCacheOrderTest {

    @Test
    void negativeCacheKeyKeepsImportOrderForCollidingSimpleNames() {
        ClassLoader loader = getClass().getClassLoader();
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try {
            Thread.currentThread().setContextClassLoader(loader);

            // 顺序 a→b：先命中接口 owctest.dup.a.Thing → ELException 归一为未解析，写入负缓存。
            JspElContext.JspImportHandler ab = new JspElContext.JspImportHandler(loader);
            ab.importPackage("owctest.dup.a");
            ab.importPackage("owctest.dup.b");
            assertThat(ab.resolveClass("Thing")).isNull();

            // 相同 import 集合、相反顺序：应解析到具体类 owctest.dup.b.Thing（旧实现误用负缓存返回 null）。
            JspElContext.JspImportHandler ba = new JspElContext.JspImportHandler(loader);
            ba.importPackage("owctest.dup.b");
            ba.importPackage("owctest.dup.a");
            Class<?> resolved = ba.resolveClass("Thing");
            assertThat(resolved).isNotNull();
            assertThat(resolved.getName()).isEqualTo("owctest.dup.b.Thing");

            // 同顺序的新 handler 仍可安全复用负缓存（等价解析结果）。
            JspElContext.JspImportHandler ab2 = new JspElContext.JspImportHandler(loader);
            ab2.importPackage("owctest.dup.a");
            ab2.importPackage("owctest.dup.b");
            assertThat(ab2.resolveClass("Thing")).isNull();
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }
}
