package com.openweb.owc.connector;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.channels.SelectionKey;

import org.junit.jupiter.api.Test;

/**
 * R9 F-08 回归（100-continue 部分写 / TLS 待写密文）：{@code onParseNeedMore} 不得无条件只设 OP_READ 而覆盖
 * {@code sendContinue} 注册的 OP_WRITE；{@code onWritable} interim 分支必须检查 {@code flushPendingWrites()}
 * 返回值，TLS 密文未清空时保留 OP_WRITE 续写。真实 socket 的 100 Continue 仅 25 字节，几乎不可能触发部分写，
 * 故对 NioConnection 的 interestOps 决策函数做确定性单元测试（调用点见 NioConnection.onParseNeedMore/onWritable），
 * 正常 Expect: 100-continue 端到端由 Http11ConnectorTest 覆盖。
 */
class R9FixContinuePartialWriteTest {

    @Test
    void parseNeedMoreKeepsWriteInterestWhileInterimOrTlsPendingWritesRemain() {
        assertThat(NioConnection.parseNeedMoreInterestOps(true))
                .as("F-08: interim/TLS 待写未清空 → 保留 OP_WRITE | OP_READ（旧实现只设 OP_READ 丢掉 OP_WRITE）")
                .isEqualTo(SelectionKey.OP_READ | SelectionKey.OP_WRITE);
        assertThat(NioConnection.parseNeedMoreInterestOps(false))
                .as("F-08: pending 清空后仅等 OP_READ")
                .isEqualTo(SelectionKey.OP_READ);
    }

    @Test
    void interimCompletedRestoresInterestOpsByConnectionState() {
        assertThat(NioConnection.interimCompletedInterestOps(ConnectionState.READING))
                .as("interim + TLS 密文全部写完 → READING 只等 OP_READ")
                .isEqualTo(SelectionKey.OP_READ);
        assertThat(NioConnection.interimCompletedInterestOps(ConnectionState.WRITING))
                .as("WRITING 保留 OP_WRITE（响应尚未写完）")
                .isEqualTo(SelectionKey.OP_WRITE);
        assertThat(NioConnection.interimCompletedInterestOps(ConnectionState.PROCESSING))
                .as("PROCESSING/其它状态 → 0（与旧行为一致）")
                .isZero();
        assertThat(NioConnection.interimCompletedInterestOps(ConnectionState.KEEP_ALIVE)).isZero();
    }
}
