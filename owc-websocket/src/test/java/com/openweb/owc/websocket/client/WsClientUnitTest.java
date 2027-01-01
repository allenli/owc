package com.openweb.owc.websocket.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.io.Reader;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.util.ServiceLoader;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.websocket.ClientEndpoint;
import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.ContainerProvider;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.OnClose;
import jakarta.websocket.OnError;
import jakarta.websocket.OnMessage;
import jakarta.websocket.OnOpen;
import jakarta.websocket.PongMessage;
import jakarta.websocket.Session;
import jakarta.websocket.WebSocketContainer;

import org.junit.jupiter.api.Test;

import com.openweb.owc.websocket.WsClientCodecSupport;
import com.openweb.owc.websocket.WsUpgradeProtocol;

/**
 * Client-side deployment validation and ContainerProvider discovery tests (no network).
 */
class WsClientUnitTest {

    private static void invalid(Class<?> endpointClass) {
        assertThatThrownBy(() -> WsClientEndpointDispatcher.analyze(endpointClass, WsClientCodecSupport.empty()))
                .isInstanceOf(DeploymentException.class);
    }

    private static void valid(Class<?> endpointClass) throws Exception {
        WsClientEndpointDispatcher.Model model =
                WsClientEndpointDispatcher.analyze(endpointClass, WsClientCodecSupport.empty());
        assertThat(model).isNotNull();
    }

    // ------------------------------------------------------------------
    // Provider discovery / container defaults
    // ------------------------------------------------------------------

    @Test
    void serviceLoaderFindsOwcContainerProviderAndSingleton() {
        boolean found = false;
        for (ContainerProvider provider : ServiceLoader.load(ContainerProvider.class)) {
            if (provider instanceof OwcContainerProvider) {
                found = true;
            }
        }
        assertThat(found).isTrue();
        WebSocketContainer first = ContainerProvider.getWebSocketContainer();
        WebSocketContainer second = ContainerProvider.getWebSocketContainer();
        assertThat(first).isInstanceOf(WsClientContainer.class);
        assertThat(first).isSameAs(second);
    }

    @Test
    void containerDefaultsRoundTrip() {
        WsClientContainer container = new WsClientContainer();
        container.setAsyncSendTimeout(1234L);
        assertThat(container.getDefaultAsyncSendTimeout()).isEqualTo(1234L);
        container.setDefaultMaxSessionIdleTimeout(4321L);
        assertThat(container.getDefaultMaxSessionIdleTimeout()).isEqualTo(4321L);
        container.setDefaultMaxTextMessageBufferSize(777);
        assertThat(container.getDefaultMaxTextMessageBufferSize()).isEqualTo(777);
        container.setDefaultMaxBinaryMessageBufferSize(888);
        assertThat(container.getDefaultMaxBinaryMessageBufferSize()).isEqualTo(888);
        assertThat(container.getInstalledExtensions()).isNotNull();
        assertThat(container.openSessions()).isEmpty();
    }

    @Test
    void acceptKeyMatchesRfc6455Example() {
        assertThat(WsUpgradeProtocol.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="))
                .isEqualTo("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=");
    }

    @Test
    void defaultClientEndpointConfigIsUsable() {
        ClientEndpointConfig config = ClientEndpointConfig.Builder.create().build();
        assertThat(config.getPreferredSubprotocols()).isNotNull();
        assertThat(config.getEncoders()).isNotNull();
        assertThat(config.getDecoders()).isNotNull();
        assertThat(config.getUserProperties()).isNotNull();
    }

    // ------------------------------------------------------------------
    // Invalid @ClientEndpoint annotations → DeploymentException
    // ------------------------------------------------------------------

    @ClientEndpoint
    static class DuplicateOpen {
        @OnOpen public void a(Session s) {}
        @OnOpen public void b(Session s) {}
    }

    @ClientEndpoint
    static class DuplicateClose {
        @OnClose public void a(Session s, jakarta.websocket.CloseReason r) {}
        @OnClose public void b(Session s, jakarta.websocket.CloseReason r) {}
    }

    @ClientEndpoint
    static class DuplicateError {
        @OnError public void a(Session s, Throwable t) {}
        @OnError public void b(Session s, Throwable t) {}
    }

    @ClientEndpoint
    static class OpenTooManyArgs {
        @OnOpen public void a(Session s, jakarta.websocket.EndpointConfig c, Throwable t) {}
    }

    @ClientEndpoint
    static class CloseTooManyArgs {
        @OnClose public void a(Session s, jakarta.websocket.CloseReason r, Throwable t) {}
    }

    @ClientEndpoint
    static class ErrorTooManyArgs {
        @OnError public void a(Session s, Throwable t, Object extra) {}
    }

    @ClientEndpoint
    static class DuplicateText {
        @OnMessage public void a(String s) {}
        @OnMessage public void b(String s) {}
    }

    @ClientEndpoint
    static class DuplicateTextCustomPartial {
        @OnMessage public void a(String s, boolean last) {}
        @OnMessage public void b(java.math.BigDecimal d) {}
    }

    @ClientEndpoint
    static class DuplicateBinary {
        @OnMessage public void a(ByteBuffer b) {}
        @OnMessage public void b(ByteBuffer b, boolean last) {}
    }

    @ClientEndpoint
    static class DuplicatePong {
        @OnMessage public void a(PongMessage p) {}
        @OnMessage public void b(PongMessage p, Session s) {}
    }

    @ClientEndpoint
    static class NoDecoder {
        @OnMessage public void a(java.math.BigDecimal d) {}
    }

    @ClientEndpoint
    static class ReaderPartial {
        @OnMessage public void a(Reader r, boolean last) {}
    }

    @ClientEndpoint
    static class StreamPartial {
        @OnMessage public void a(InputStream in, boolean last) {}
    }

    @ClientEndpoint
    static class PongPartial {
        @OnMessage public void a(PongMessage p, boolean last) {}
    }

    @ClientEndpoint
    static class ByteBufferInt {
        @OnMessage public void a(ByteBuffer b, int i) {}
    }

    @ClientEndpoint
    static class StringInt {
        @OnMessage public void a(String s, int i) {}
    }

    @ClientEndpoint
    static class TwoPayloads {
        @OnMessage public void a(String s, ByteBuffer b) {}
    }

    @Test
    void duplicateLifecycleAnnotationsFailDeployment() {
        invalid(DuplicateOpen.class);
        invalid(DuplicateClose.class);
        invalid(DuplicateError.class);
    }

    @Test
    void invalidLifecycleSignaturesFailDeployment() {
        invalid(OpenTooManyArgs.class);
        invalid(CloseTooManyArgs.class);
        invalid(ErrorTooManyArgs.class);
    }

    @Test
    void duplicateMessageHandlersFailDeployment() {
        invalid(DuplicateText.class);
        invalid(DuplicateTextCustomPartial.class);
        invalid(DuplicateBinary.class);
        invalid(DuplicatePong.class);
    }

    @Test
    void invalidOnMessageSignaturesFailDeployment() {
        invalid(NoDecoder.class);
        invalid(ReaderPartial.class);
        invalid(StreamPartial.class);
        invalid(PongPartial.class);
        invalid(ByteBufferInt.class);
        invalid(StringInt.class);
        invalid(TwoPayloads.class);
    }

    // ------------------------------------------------------------------
    // Annotation inheritance / override rules
    // ------------------------------------------------------------------

    static class BaseEndpoint {
        @OnOpen public void onOpen(Session s) {}
        @OnMessage public void onMessage(String s) {}
        @OnClose public void onClose(Session s, jakarta.websocket.CloseReason r) {}
        @OnError public void onError(Session s, Throwable t) {}
    }

    @ClientEndpoint
    static class InheritedEndpoint extends BaseEndpoint {
    }

    @ClientEndpoint
    static class OverriddenEndpoint extends BaseEndpoint {
        @Override @OnOpen public void onOpen(Session s) {}
        @Override @OnMessage public void onMessage(String s) {}
        @Override @OnClose public void onClose(Session s, jakarta.websocket.CloseReason r) {}
        @Override @OnError public void onError(Session s, Throwable t) {}
    }

    @ClientEndpoint
    static class DuplicateInheritedOpen extends BaseEndpoint {
        @OnOpen public void secondOpen(Session s) {}
    }

    @ClientEndpoint
    static class DuplicateInheritedMessage extends BaseEndpoint {
        @OnMessage public void secondMessage(String s) {}
    }

    @Test
    void annotationsAreInheritedAndOverriddenMethodsAreNotCountedTwice() throws Exception {
        valid(InheritedEndpoint.class);
        valid(OverriddenEndpoint.class);
        invalid(DuplicateInheritedOpen.class);
        invalid(DuplicateInheritedMessage.class);
    }

    @ClientEndpoint
    static class ValidMixedEndpoint {
        @OnOpen public void onOpen(Session s, jakarta.websocket.EndpointConfig c) {}
        @OnMessage public void onText(String s, Session session) {}
        @OnMessage public void onBinary(byte[] b, boolean last) {}
        @OnMessage public void onPong(PongMessage p) {}
        @OnClose public void onClose(jakarta.websocket.CloseReason r) {}
        @OnError public void onError(Throwable t) {}
    }

    @Test
    void validMethodFormsAreAccepted() throws Exception {
        valid(ValidMixedEndpoint.class);
    }

    // ------------------------------------------------------------------
    // R7 SR-2：共享 daemon 线程（async/timer）不得继承调用方 TCCL
    // ------------------------------------------------------------------

    @Test
    void sharedRuntimeThreadsDoNotPinCallerClassLoader() throws Exception {
        ClassLoader callerLoader = new URLClassLoader(new URL[0], null);
        WsClientContainer container = new WsClientContainer();
        AtomicReference<ClassLoader> timerTccl = new AtomicReference<>();
        CountDownLatch ran = new CountDownLatch(1);
        Thread caller = new Thread(() -> container.scheduler().schedule(() -> {
            timerTccl.set(Thread.currentThread().getContextClassLoader());
            ran.countDown();
        }, 1, TimeUnit.MILLISECONDS), "sr2-tccl-caller");
        caller.setContextClassLoader(callerLoader);
        caller.start();
        caller.join(5000);
        assertThat(ran.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(timerTccl.get()).isNotSameAs(callerLoader);
    }
}
