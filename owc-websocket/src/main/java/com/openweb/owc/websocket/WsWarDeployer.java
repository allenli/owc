package com.openweb.owc.websocket;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.websocket.DeploymentException;
import jakarta.websocket.Endpoint;
import jakarta.websocket.server.ServerApplicationConfig;
import jakarta.websocket.server.ServerEndpoint;
import jakarta.websocket.server.ServerEndpointConfig;

/**
 * Jakarta WebSocket 2.1 WAR 端点部署器（Servlet 容器部署期集成）。
 *
 * <p>由部署器在创建了 webapp 的 {@link WsServerContainer} 后调用，输入是 ASM 扫描出的类名
 * （{@code @ServerEndpoint} 类、{@code ServerApplicationConfig} 候选、webapp 全部类名）：</p>
 * <ol>
 *   <li>加载并校验 <b>全部</b> {@code @ServerEndpoint} 类（即使未被 {@code ServerApplicationConfig}
 *       选中）——合法端点集合外的非法端点注解同样必须让整个应用部署失败（WSC-4.3-1 / negdep）；</li>
 *   <li>无 {@code ServerApplicationConfig}：部署所有扫描到的注解端点；</li>
 *   <li>有 {@code ServerApplicationConfig}：调用每个实现的
 *       {@code getEndpointConfigs(Set<Class<? extends Endpoint>>)} 与
 *       {@code getAnnotatedEndpointClasses(Set<Class<?>>)}，只部署它们选中的端点；null 视为空集；</li>
 *   <li>所有注册都进入该 webapp 专属的 {@link WsServerContainer}（路径冲突/重复 → DeploymentException）。</li>
 * </ol>
 */
public final class WsWarDeployer {

    private static final Logger LOG = LoggerFactory.getLogger(WsWarDeployer.class);

    private WsWarDeployer() {
    }

    /**
     * 扫描/校验并注册 WAR 内 WebSocket 端点。任何非法端点、非法配置或重复路径均抛
     * {@link DeploymentException}，调用方（HostDeployer）据此把应用置为 FAILED 并移除全部端点。
     *
     * @param container                 该 webapp 专属的 WsServerContainer
     * @param classLoader               webapp 的 WebappClassLoader（部署期 TCCL）
     * @param annotatedEndpointClassNames 带 @ServerEndpoint 的类名（ASM 扫描）
     * @param applicationConfigCandidateClassNames 实现 ServerApplicationConfig 的候选类名
     * @param allClassNames             webapp 全部类名（用于 getEndpointConfigs 的 Endpoint 子类集合）
     */
    public static void deploy(WsServerContainer container, ClassLoader classLoader,
                              List<String> annotatedEndpointClassNames,
                              List<String> applicationConfigCandidateClassNames,
                              List<String> allClassNames) throws DeploymentException {
        if (container == null) {
            throw new DeploymentException("WsServerContainer must not be null");
        }
        List<String> endpointNames = annotatedEndpointClassNames == null
                ? List.of() : new ArrayList<>(annotatedEndpointClassNames);
        endpointNames.sort(Comparator.naturalOrder());
        List<String> configCandidates = applicationConfigCandidateClassNames == null
                ? List.of() : new ArrayList<>(applicationConfigCandidateClassNames);
        configCandidates.sort(Comparator.naturalOrder());

        // 1) 加载并校验全部扫描到的 @ServerEndpoint 类（非法即整体失败）。
        List<Class<?>> annotatedClasses = new ArrayList<>();
        for (String name : endpointNames) {
            Class<?> clazz = load(name, classLoader);
            if (!clazz.isAnnotationPresent(ServerEndpoint.class)) {
                throw new DeploymentException("Scanned @ServerEndpoint class is not annotated: " + name);
            }
            ServerEndpoint annotation = clazz.getAnnotation(ServerEndpoint.class);
            boolean customConfigurator = annotation.configurator() != null
                    && annotation.configurator() != ServerEndpointConfig.Configurator.class;
            WsEndpointValidator.validateAnnotated(clazz,
                    List.of(annotation.decoders()), customConfigurator);
            annotatedClasses.add(clazz);
        }

        // 2) 发现并实例化 ServerApplicationConfig 实现。
        List<ServerApplicationConfig> configs = new ArrayList<>();
        Set<String> configNames = new LinkedHashSet<>(configCandidates);
        // 间接实现（继承自实现类，或经由扩展 ServerApplicationConfig 的子接口）也必须被发现：
        // ASM 扫描（AnnotationScanner.collectWebSocket）只能看到类的直接接口，因此这里加载全部
        // 类名做 isAssignableFrom 检查（class 已加载过，initialize=false 不触发静态初始化）。
        // 不能仅在「已有候选」时才扫描：抽象基类 + 具体子类的常见写法下，候选列表里只有抽象基类。
        if (allClassNames != null) {
            for (String name : allClassNames) {
                if (configNames.contains(name)) {
                    continue;
                }
                Class<?> clazz = tryLoad(name, classLoader);
                if (clazz != null && ServerApplicationConfig.class.isAssignableFrom(clazz)
                        && !clazz.isInterface() && !Modifier.isAbstract(clazz.getModifiers())) {
                    configNames.add(name);
                }
            }
        }
        for (String name : configNames) {
            Class<?> clazz = load(name, classLoader);
            if (!ServerApplicationConfig.class.isAssignableFrom(clazz)) {
                throw new DeploymentException("Class does not implement ServerApplicationConfig: " + name);
            }
            if (clazz.isInterface() || Modifier.isAbstract(clazz.getModifiers())) {
                // 抽象基类/接口本身不是可实例化的 ServerApplicationConfig 实现（常见于
                // abstract BaseConfig implements ServerApplicationConfig + 具体子类）：跳过，
                // 不能因此让整个应用部署失败；具体子类经上面的 allClassNames 扫描纳入。
                continue;
            }
            try {
                Constructor<?> ctor = clazz.getConstructor();
                Object instance = ctor.newInstance();
                configs.add((ServerApplicationConfig) instance);
            } catch (ReflectiveOperationException | RuntimeException e) {
                throw new DeploymentException("Cannot instantiate ServerApplicationConfig " + name + ": " + e, e);
            }
        }

        List<ServerEndpointConfig> selectedConfigs = new ArrayList<>();
        Set<Class<?>> selectedAnnotated = new LinkedHashSet<>();

        if (configs.isEmpty()) {
            selectedAnnotated.addAll(annotatedClasses);
        } else {
            // 传给 getEndpointConfigs 的集合：webapp 中所有 Endpoint 子类（扫描集合）。
            Set<Class<? extends Endpoint>> scannedEndpoints = new LinkedHashSet<>();
            if (allClassNames != null) {
                for (String name : allClassNames) {
                    Class<?> clazz = tryLoad(name, classLoader);
                    if (clazz != null && Endpoint.class.isAssignableFrom(clazz) && clazz != Endpoint.class
                            && !clazz.isInterface()) {
                        @SuppressWarnings("unchecked")
                        Class<? extends Endpoint> endpointClass = (Class<? extends Endpoint>) clazz;
                        scannedEndpoints.add(endpointClass);
                    }
                }
            }
            Set<Class<?>> scannedAnnotated = new LinkedHashSet<>(annotatedClasses);
            for (ServerApplicationConfig config : configs) {
                Set<ServerEndpointConfig> endpointConfigs;
                Set<Class<?>> annotatedSelection;
                try {
                    endpointConfigs = config.getEndpointConfigs(new HashSet<>(scannedEndpoints));
                    annotatedSelection = config.getAnnotatedEndpointClasses(new HashSet<>(scannedAnnotated));
                } catch (RuntimeException e) {
                    throw new DeploymentException("ServerApplicationConfig " + config.getClass().getName()
                            + " failed: " + e, e);
                }
                if (endpointConfigs != null) {
                    for (ServerEndpointConfig endpointConfig : endpointConfigs) {
                        if (endpointConfig == null) {
                            throw new DeploymentException("ServerApplicationConfig " + config.getClass().getName()
                                    + " returned a null ServerEndpointConfig");
                        }
                        selectedConfigs.add(endpointConfig);
                    }
                }
                if (annotatedSelection != null) {
                    for (Class<?> endpointClass : annotatedSelection) {
                        if (endpointClass == null) {
                            throw new DeploymentException("ServerApplicationConfig " + config.getClass().getName()
                                    + " returned a null annotated endpoint class");
                        }
                        if (!endpointClass.isAnnotationPresent(ServerEndpoint.class)) {
                            throw new DeploymentException("ServerApplicationConfig " + config.getClass().getName()
                                    + " returned a class without @ServerEndpoint: " + endpointClass.getName());
                        }
                        selectedAnnotated.add(endpointClass);
                    }
                }
            }
        }

        // 3) 注册。校验统一由 WsServerContainer.addEndpoint -> WsEndpointValidator 完成
        //    （路径 + 端点类/注解方法/Decoder；任一失败 → DeploymentException，调用方回滚整个应用）。
        for (ServerEndpointConfig endpointConfig : selectedConfigs) {
            container.addEndpoint(endpointConfig);
        }
        for (Class<?> endpointClass : selectedAnnotated) {
            container.addEndpoint(endpointClass);
            LOG.debug("Deployed WebSocket endpoint [{}] from {}",
                    endpointClass.getAnnotation(ServerEndpoint.class).value(), endpointClass.getName());
        }
    }

    private static Class<?> load(String name, ClassLoader classLoader) throws DeploymentException {
        try {
            return Class.forName(name, false, classLoader);
        } catch (Throwable t) {
            throw new DeploymentException("Cannot load WebSocket endpoint/config class " + name + ": " + t, t);
        }
    }

    private static Class<?> tryLoad(String name, ClassLoader classLoader) {
        try {
            return Class.forName(name, false, classLoader);
        } catch (Throwable t) {
            return null;
        }
    }
}
