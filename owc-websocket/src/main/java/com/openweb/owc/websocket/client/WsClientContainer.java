package com.openweb.owc.websocket.client;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.websocket.ClientEndpoint;
import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.Decoder;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.Encoder;
import jakarta.websocket.Endpoint;
import jakarta.websocket.Extension;
import jakarta.websocket.Session;
import jakarta.websocket.WebSocketContainer;

import com.openweb.owc.websocket.WsClientCodecSupport;

/**
 * OWC WebSocket client container ({@link WebSocketContainer}): real RFC 6455 client with
 * {@code ws://} and {@code wss://} handshakes, annotated {@code @ClientEndpoint} and programmatic
 * {@link Endpoint} endpoints, Encoder/Decoder pipeline, client Session / RemoteEndpoint
 * (Basic + Async), subprotocol negotiation, close handshake and ping/pong.
 *
 * <p>All client sessions created by this container are tracked in a concurrent set and returned by
 * {@link Session#getOpenSessions()}. A single daemon async-send executor and a single daemon timer
 * thread are shared by the container; the per-connection reader thread is daemon and exits when the
 * socket closes, so no threads or sockets leak after a session terminates.</p>
 */
public final class WsClientContainer implements WebSocketContainer {

    private static final int READER_STACK_SIZE = 0; // platform default

    private final Set<WsClientSession> openSessions = ConcurrentHashMap.newKeySet();
    private final ExecutorService asyncExecutor = Executors.newSingleThreadExecutor(
            daemonFactory("owc-ws-client-async"));
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            daemonFactory("owc-ws-client-timer"));

    private volatile long defaultAsyncSendTimeout = 30_000L;
    private volatile long defaultMaxSessionIdleTimeout = 0L;
    private volatile int defaultMaxTextMessageBufferSize = 1024 * 1024;
    private volatile int defaultMaxBinaryMessageBufferSize = 1024 * 1024;

    public WsClientContainer() {
    }

    private static ThreadFactory daemonFactory(String name) {
        AtomicInteger counter = new AtomicInteger();
        // 共享 daemon 线程是容器级长生命周期资源（永不因单个 session 结束而退出）：不能继承
        // 首次调用 connectToServer 的线程的 TCCL（可能是 webapp ClassLoader）——否则一次
        // webapp 内客户端调用会把该 WebappClassLoader 永久 pin 在线程上，阻止热部署/卸载回收。
        // 固定为 WebSocket 客户端容器自身的 ClassLoader（与服务器共享、非 webapp 私有）。
        ClassLoader containerLoader = WsClientContainer.class.getClassLoader();
        return runnable -> {
            Thread thread = new Thread(runnable, name + "-" + counter.incrementAndGet());
            thread.setDaemon(true);
            thread.setContextClassLoader(containerLoader);
            return thread;
        };
    }

    // ------------------------------------------------------------------
    // Defaults
    // ------------------------------------------------------------------

    @Override
    public long getDefaultAsyncSendTimeout() {
        return defaultAsyncSendTimeout;
    }

    @Override
    public void setAsyncSendTimeout(long timeoutmillis) {
        this.defaultAsyncSendTimeout = timeoutmillis;
    }

    @Override
    public long getDefaultMaxSessionIdleTimeout() {
        return defaultMaxSessionIdleTimeout;
    }

    @Override
    public void setDefaultMaxSessionIdleTimeout(long defaultMaxSessionIdleTimeout) {
        this.defaultMaxSessionIdleTimeout = defaultMaxSessionIdleTimeout;
    }

    @Override
    public int getDefaultMaxBinaryMessageBufferSize() {
        return defaultMaxBinaryMessageBufferSize;
    }

    @Override
    public void setDefaultMaxBinaryMessageBufferSize(int defaultMaxBinaryMessageBufferSize) {
        this.defaultMaxBinaryMessageBufferSize = defaultMaxBinaryMessageBufferSize;
    }

    @Override
    public int getDefaultMaxTextMessageBufferSize() {
        return defaultMaxTextMessageBufferSize;
    }

    @Override
    public void setDefaultMaxTextMessageBufferSize(int defaultMaxTextMessageBufferSize) {
        this.defaultMaxTextMessageBufferSize = defaultMaxTextMessageBufferSize;
    }

    @Override
    public Set<Extension> getInstalledExtensions() {
        // The client offers no extension: permessage-deflate is server-only in OWC 0.8.x.
        return Set.of();
    }

    // ------------------------------------------------------------------
    // connectToServer overloads
    // ------------------------------------------------------------------

    @Override
    public Session connectToServer(Object annotatedEndpointInstance, URI path)
            throws DeploymentException, IOException {
        if (annotatedEndpointInstance == null) {
            throw new DeploymentException("annotatedEndpointInstance must not be null");
        }
        Class<?> endpointClass = annotatedEndpointInstance.getClass();
        ClientEndpoint annotation = findClientEndpoint(endpointClass);
        if (annotation == null) {
            throw new DeploymentException(endpointClass.getName() + " is not annotated with @ClientEndpoint");
        }
        ClientEndpointConfig config = configFromAnnotation(annotation);
        return connect0(endpointClass, annotatedEndpointInstance, true, config, path);
    }

    @Override
    public Session connectToServer(Class<?> annotatedEndpointClass, URI path)
            throws DeploymentException, IOException {
        if (annotatedEndpointClass == null) {
            throw new DeploymentException("annotatedEndpointClass must not be null");
        }
        ClientEndpoint annotation = findClientEndpoint(annotatedEndpointClass);
        if (annotation == null) {
            throw new DeploymentException(annotatedEndpointClass.getName()
                    + " is not annotated with @ClientEndpoint");
        }
        ClientEndpointConfig config = configFromAnnotation(annotation);
        Object instance = instantiate(annotatedEndpointClass);
        return connect0(annotatedEndpointClass, instance, true, config, path);
    }

    @Override
    public Session connectToServer(Endpoint endpointInstance, ClientEndpointConfig config, URI path)
            throws DeploymentException, IOException {
        if (endpointInstance == null) {
            throw new DeploymentException("endpointInstance must not be null");
        }
        return connect0(endpointInstance.getClass(), endpointInstance, false, config, path);
    }

    @Override
    public Session connectToServer(Class<? extends Endpoint> endpointClass, ClientEndpointConfig config,
                                   URI path) throws DeploymentException, IOException {
        if (endpointClass == null) {
            throw new DeploymentException("endpointClass must not be null");
        }
        if (!Endpoint.class.isAssignableFrom(endpointClass)) {
            throw new DeploymentException(endpointClass.getName() + " does not extend jakarta.websocket.Endpoint");
        }
        Object instance = instantiate(endpointClass);
        return connect0(endpointClass, instance, false, config, path);
    }

    private Session connect0(Class<?> endpointClass, Object instance, boolean annotated,
                             ClientEndpointConfig config, URI path) throws DeploymentException, IOException {
        if (path == null) {
            throw new DeploymentException("URI must not be null");
        }
        if (config == null) {
            config = ClientEndpointConfig.Builder.create().build();
        }
        List<Class<? extends Encoder>> encoders = config.getEncoders() == null ? List.of() : config.getEncoders();
        List<Class<? extends Decoder>> decoders = config.getDecoders() == null ? List.of() : config.getDecoders();
        WsClientCodecSupport codecs = WsClientCodecSupport.create(encoders, decoders, config);
        boolean handedToSession = false;
        try {
            WsClientEndpointDispatcher.Model model = null;
            if (annotated) {
                model = WsClientEndpointDispatcher.analyze(endpointClass, codecs);
            }
            WsClientHandshake.Result handshake = WsClientHandshake.connect(path, config);
            WsClientSession session = new WsClientSession(this, handshake, path, config, codecs, model, instance);
            handedToSession = true;
            session.start();
            return session;
        } finally {
            if (!handedToSession) {
                codecs.destroy();
            }
        }
    }

    /** Finds {@code @ClientEndpoint} on the class or any superclass (annotation inheritance). */
    private static ClientEndpoint findClientEndpoint(Class<?> endpointClass) {
        for (Class<?> current = endpointClass; current != null && current != Object.class;
             current = current.getSuperclass()) {
            ClientEndpoint annotation = current.getAnnotation(ClientEndpoint.class);
            if (annotation != null) {
                return annotation;
            }
        }
        return null;
    }

    /** Builds a {@link ClientEndpointConfig} from an {@code @ClientEndpoint} annotation. */
    private static ClientEndpointConfig configFromAnnotation(ClientEndpoint annotation) throws DeploymentException {
        ClientEndpointConfig.Configurator configurator = null;
        Class<? extends ClientEndpointConfig.Configurator> configuratorClass = annotation.configurator();
        if (configuratorClass != null && configuratorClass != ClientEndpointConfig.Configurator.class) {
            try {
                Constructor<? extends ClientEndpointConfig.Configurator> ctor =
                        configuratorClass.getDeclaredConstructor();
                ctor.setAccessible(true);
                configurator = ctor.newInstance();
            } catch (ReflectiveOperationException e) {
                throw new DeploymentException("Cannot instantiate client Configurator "
                        + configuratorClass.getName(), e);
            }
        }
        ClientEndpointConfig.Builder builder = ClientEndpointConfig.Builder.create()
                .preferredSubprotocols(List.copyOf(Arrays.asList(annotation.subprotocols())))
                .encoders(List.copyOf(Arrays.asList(annotation.encoders())))
                .decoders(List.copyOf(Arrays.asList(annotation.decoders())));
        if (configurator != null) {
            builder.configurator(configurator);
        }
        return builder.build();
    }

    private static Object instantiate(Class<?> endpointClass) throws DeploymentException {
        try {
            Constructor<?> ctor = endpointClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            return ctor.newInstance();
        } catch (ReflectiveOperationException e) {
            throw new DeploymentException("Cannot instantiate WebSocket endpoint " + endpointClass.getName()
                    + ": " + e, e);
        }
    }

    // ------------------------------------------------------------------
    // Session tracking / shared runtime resources (package-private)
    // ------------------------------------------------------------------

    void sessionOpened(WsClientSession session) {
        openSessions.add(session);
    }

    void sessionClosed(WsClientSession session) {
        openSessions.remove(session);
    }

    Set<Session> openSessions() {
        return Set.copyOf(openSessions);
    }

    ExecutorService asyncExecutor() {
        return asyncExecutor;
    }

    ScheduledExecutorService scheduler() {
        return scheduler;
    }

    long newAsyncSendTimeout() {
        return defaultAsyncSendTimeout;
    }

    long newMaxIdleTimeout() {
        return defaultMaxSessionIdleTimeout;
    }

    int newMaxTextMessageBufferSize() {
        return defaultMaxTextMessageBufferSize;
    }

    int newMaxBinaryMessageBufferSize() {
        return defaultMaxBinaryMessageBufferSize;
    }
}
