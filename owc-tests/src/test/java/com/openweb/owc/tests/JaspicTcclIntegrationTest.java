package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import owctest.web.jaspic.TcclRecordingSam;

/**
 * 回归：SAM 生命周期（initialize/validateRequest/secureResponse/cleanSubject）必须以 WebappClassLoader
 * 为 TCCL 执行（与 Servlet 处理一致；SAM 经 TCCL 加载类/资源/ServiceLoader）。此前只有 invokeWrapper 设置
 * TCCL，JaspicSupport.prepare（SecurityValve）与 secureResponse 使用 connector 线程的 AppClassLoader。
 */
class JaspicTcclIntegrationTest extends JaspicTestBase {

    @BeforeEach
    void deployApp() throws Exception {
        TcclRecordingSam.reset();
        deploy("jaspic-tccl", "owctest.web.jaspic.TcclRecordingListener", "");
    }

    @Test
    void samLifecycleRunsWithWebappClassLoaderAsTccl() throws Exception {
        HttpResponse<String> r = get("/public/servlet?doLogin=1&doLogout=1");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(TcclRecordingSam.webappTccl).isNotNull();
        assertThat(TcclRecordingSam.initializeTccl).as("initialize TCCL").isEqualTo(TcclRecordingSam.webappTccl);
        assertThat(TcclRecordingSam.validateTccl).as("validateRequest TCCL").isEqualTo(TcclRecordingSam.webappTccl);
        assertThat(TcclRecordingSam.secureTccl).as("secureResponse TCCL").isEqualTo(TcclRecordingSam.webappTccl);
        assertThat(TcclRecordingSam.cleanTccl).as("cleanSubject TCCL").isEqualTo(TcclRecordingSam.webappTccl);
    }
}
