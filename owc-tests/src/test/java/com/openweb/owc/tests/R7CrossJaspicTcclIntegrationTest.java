package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.security.Principal;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.security.auth.Subject;
import javax.security.auth.callback.Callback;
import javax.security.auth.callback.CallbackHandler;

import jakarta.security.auth.message.AuthException;
import jakarta.security.auth.message.AuthStatus;
import jakarta.security.auth.message.MessageInfo;
import jakarta.security.auth.message.MessagePolicy;
import jakarta.security.auth.message.callback.CallerPrincipalCallback;
import jakarta.security.auth.message.config.AuthConfigFactory;
import jakarta.security.auth.message.module.ServerAuthModule;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.ServletRegistration;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.core.lifecycle.LifecycleState;

/**
 * SR-7 横切（TCCL）：JASPIC 的 {@code ServerAuthModule.validateRequest/secureResponse} 是应用代码，
 * 必须运行在 webapp ClassLoader 下。{@code SecurityValve} 位于 Wrapper 的 {@code invokeWrapper} 之前
 * （后者才设置 webapp TCCL），因此 SecurityValve 自身必须设置/恢复 TCCL。
 */
class R7CrossJaspicTcclIntegrationTest {

    @TempDir
    Path tempDir;

    private static final ClassLoader MARKER = new MarkerClassLoader(R7CrossJaspicTcclIntegrationTest.class.getClassLoader());

    private static volatile ClassLoader validateTccl;
    private static volatile ClassLoader secureTccl;
    private static volatile CountDownLatch validateLatch;
    private static volatile CountDownLatch secureLatch;

    private OwcServer server;
    private HttpClient http;

    static final class MarkerClassLoader extends ClassLoader {
        MarkerClassLoader(ClassLoader parent) {
            super(parent);
        }
    }

    /** 最小 SAM：记录 validateRequest/secureResponse 执行时的 TCCL。 */
    public static final class RecordingSam implements ServerAuthModule {
        private CallbackHandler handler;

        @Override
        public void initialize(MessagePolicy requestPolicy, MessagePolicy responsePolicy, CallbackHandler handler,
                               Map<String, Object> options) throws AuthException {
            if (handler == null) {
                throw new AuthException("CallbackHandler must be non-null");
            }
            this.handler = handler;
        }

        @Override
        public AuthStatus validateRequest(MessageInfo messageInfo, Subject clientSubject, Subject serviceSubject)
                throws AuthException {
            validateTccl = Thread.currentThread().getContextClassLoader();
            validateLatch.countDown();
            try {
                handler.handle(new Callback[] { new CallerPrincipalCallback(clientSubject, (Principal) null) });
            } catch (Exception e) {
                throw (AuthException) new AuthException("callback failed: " + e).initCause(e);
            }
            return AuthStatus.SUCCESS;
        }

        @Override
        public AuthStatus secureResponse(MessageInfo messageInfo, Subject serviceSubject) throws AuthException {
            secureTccl = Thread.currentThread().getContextClassLoader();
            secureLatch.countDown();
            return AuthStatus.SEND_SUCCESS;
        }

        @Override
        public void cleanSubject(MessageInfo messageInfo, Subject subject) {
        }

        @Override
        public Class<?>[] getSupportedMessageTypes() {
            return new Class<?>[] { HttpServletRequest.class, HttpServletResponse.class };
        }
    }

    /** 在 contextInitialized 注册 SAM（对齐 JaspicSamListener 的编程式注册路径）。 */
    public static final class RecordingListener implements ServletContextListener {
        @Override
        public void contextInitialized(ServletContextEvent sce) {
            AuthConfigFactory.getFactory().registerServerAuthModule(new RecordingSam(), sce.getServletContext());
        }
    }

    public static final class OkServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setContentType("text/plain;charset=UTF-8");
            resp.getWriter().write("ok");
        }
    }

    @BeforeEach
    void reset() {
        validateTccl = null;
        secureTccl = null;
        validateLatch = new CountDownLatch(1);
        secureLatch = new CountDownLatch(1);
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
            server = null;
        }
    }

    @Test
    void jaspicSamCallbacksRunWithWebappClassLoader() throws Exception {
        server = OwcServerBuilder.create().baseDir(tempDir).port(0)
                .webapp(app -> {
                    app.setClassLoader(MARKER);
                    app.addListener(new RecordingListener());
                    ServletRegistration.Dynamic d = app.addServlet("ok", OkServlet.class);
                    d.addMapping("/probe");
                })
                .start();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + server.port() + "/probe"))
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(validateLatch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(validateTccl)
                .as("ServerAuthModule.validateRequest must run with the webapp ClassLoader as TCCL")
                .isSameAs(MARKER);
        assertThat(secureLatch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(secureTccl)
                .as("ServerAuthModule.secureResponse must run with the webapp ClassLoader as TCCL")
                .isSameAs(MARKER);
    }
}
