/**
 * owc-jsp：JSP 扩展模块（独立自研编译与执行实现）。
 *
 * <p>编译管线：自研解析器 → Java 源码生成 → JDK {@code javax.tools.JavaCompiler}；
 * 不依赖 ECJ；EL 自研子集。实现边界见 docs/design/servlet-compatibility.md 第 3、4 节。</p>
 *
 * <p>实现状态：Phase 2 骨架；Phase 6 交付（JspCompiler/JspServlet/编译缓存/预编译/错误行号映射）。</p>
 */
package com.openweb.owc.jsp;
