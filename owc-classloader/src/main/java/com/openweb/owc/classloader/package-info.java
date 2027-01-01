/**
 * owc-classloader：类加载模块（应用隔离与卸载防泄漏）。
 *
 * <p>泄漏防护（LeakDetector）：ThreadLocal 清理、JDBC 驱动注销、
 * WeakReference 回收校验，纳入质量门禁（见 DEVELOPMENT.md）。</p>
 *
 * <p>实现状态：Phase 5 已交付（WebappClassLoader/ClassLoaderPolicy/ClassMetadataReader/JarScanner/LeakDetector）。</p>
 */
package com.openweb.owc.classloader;
