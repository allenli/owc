package com.openweb.owc.deployer;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import jakarta.servlet.ServletContainerInitializer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openweb.owc.classloader.ClassMetadataReader;
import com.openweb.owc.classloader.WebappClassLoader;
import com.openweb.owc.servlet.ApplicationContextImpl;

/**
 * ServletContainerInitializer 处理器：经 {@code META-INF/services} 发现并调用 onStartup，
 * 支持 @HandlesTypes 的可选类集合匹配。
 */
public final class SciProcessor {

    private static final Logger LOG = LoggerFactory.getLogger(SciProcessor.class);
    private static final String SERVICE_FILE = "META-INF/services/jakarta.servlet.ServletContainerInitializer";
    private static final String HANDLES_TYPES = "Ljakarta/servlet/annotation/HandlesTypes;";

    /**
     * 在上下文 freeze 之前调用（SCI 可继续通过 ServletContext API 注册组件）。
     */
    public void process(ClassLoader webappClassLoader, ApplicationContextImpl servletContext,
                        List<String> allClassNames) throws DeployException {
        // 此刻 servletContext 上的监听器均来自 web.xml/web-fragment/@WebListener（声明式）；SCI 中
        // addListener 加入的监听器视为程序化监听器（其 contextInitialized 的配置 API 按 §4.4 抛 UOE）。
        servletContext.markDeclaredListeners();
        servletContext.enterSciStartup();
        try {
            List<String> providerNames = discoverProviders(webappClassLoader);
            for (String providerName : providerNames) {
                Class<?> providerClass;
                try {
                    providerClass = Class.forName(providerName, true, webappClassLoader);
                } catch (Throwable t) {
                    throw new DeployException("Cannot load ServletContainerInitializer [" + providerName + "]: " + t, t);
                }
                if (!ServletContainerInitializer.class.isAssignableFrom(providerClass)) {
                    throw new DeployException(providerName + " does not implement ServletContainerInitializer");
                }
                ServletContainerInitializer initializer;
                try {
                    initializer = (ServletContainerInitializer) providerClass.getDeclaredConstructor().newInstance();
                } catch (Throwable t) {
                    throw new DeployException("Cannot instantiate ServletContainerInitializer [" + providerName + "]: " + t, t);
                }
                Set<Class<?>> handled = handlesTypes(webappClassLoader, providerName, allClassNames);
                try {
                    initializer.onStartup(handled.isEmpty() ? null : handled, servletContext);
                } catch (Throwable t) {
                    throw new DeployException("ServletContainerInitializer [" + providerName + "] failed: " + t, t);
                }
                LOG.debug("ServletContainerInitializer {} invoked (handlesTypes={})", providerName, handled.size());
            }
        } catch (DeployException e) {
            throw e;
        } catch (Throwable t) {
            throw new DeployException("SCI processing failed: " + t, t);
        } finally {
            servletContext.exitSciStartup();
        }
    }

    private static List<String> discoverProviders(ClassLoader webappClassLoader) throws Exception {
        List<String> result = new ArrayList<>();
        // 仅发现 webapp 自带类路径上的 SCI（WEB-INF/classes、WEB-INF/lib/*.jar）；
        // 不得回退到父加载器（否则容器/公共 classpath 上的 SCI，如 logback 的 LogbackServletContextListener，会被误注册到每个应用）。
        Enumeration<URL> resources = webappClassLoader instanceof WebappClassLoader webapp
                ? webapp.getLocalResources(SERVICE_FILE)
                : webappClassLoader.getResources(SERVICE_FILE);
        while (resources.hasMoreElements()) {
            URL url = resources.nextElement();
            try (InputStream in = url.openStream();
                 BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    int hash = line.indexOf('#');
                    if (hash >= 0) {
                        line = line.substring(0, hash);
                    }
                    line = line.trim();
                    if (!line.isEmpty() && !result.contains(line)) {
                        result.add(line);
                    }
                }
            }
        }
        return result;
    }

    private Set<Class<?>> handlesTypes(ClassLoader cl, String scienceClassName, List<String> allClassNames) {
        Set<Class<?>> result = new LinkedHashSet<>();
        if (allClassNames == null || allClassNames.isEmpty()) {
            return result;
        }
        byte[] bytes;
        try (InputStream in = cl.getResourceAsStream(scienceClassName.replace('.', '/') + ".class")) {
            if (in == null) {
                return result;
            }
            bytes = in.readAllBytes();
        } catch (Exception e) {
            return result;
        }
        ClassMetadataReader.ClassInfo info = new ClassMetadataReader().read(bytes);
        ClassMetadataReader.AnnotationData data = info.annotation(HANDLES_TYPES);
        if (data == null) {
            return result;
        }
        Object raw = data.values().get("value");
        if (!(raw instanceof List<?> list)) {
            return result;
        }
        List<Class<?>> handleTypes = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof String descriptor) {
                String typeName = ClassMetadataReader.toClassName(descriptor);
                try {
                    handleTypes.add(Class.forName(typeName, false, cl));
                } catch (Throwable ignored) {
                    // 类型不可加载时跳过
                }
            }
        }
        if (handleTypes.isEmpty()) {
            return result;
        }
        for (String candidate : allClassNames) {
            try {
                Class<?> candidateClass = Class.forName(candidate, false, cl);
                for (Class<?> type : handleTypes) {
                    if (type.isAssignableFrom(candidateClass) && type != candidateClass) {
                        result.add(candidateClass);
                        break;
                    }
                }
            } catch (Throwable ignored) {
                // 个别类不可加载不影响整体扫描
            }
        }
        return result;
    }
}
