package com.openweb.owc.bootstrap.logging;

import ch.qos.logback.classic.pattern.MessageConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;

import com.openweb.owc.security.SensitiveDataMasker;

/**
 * Logback {@code %mask} conversion word（2026-12-26 R7-A4 / R6 M12）：对日志消息做敏感数据脱敏。
 *
 * <p>在 {@code owc-bootstrap/src/main/resources/logback.xml} 中通过
 * {@code <conversionRule conversionWord="mask" class="...MaskingMessageConverter"/>} 注册，并替代原
 * {@code %msg} 用于 CONSOLE / FILE 输出 pattern。脱敏规则见 {@link SensitiveDataMasker#maskMessage(String)}：
 * {@code password=...}/{@code token=...}/{@code api_key=...} 等键值、JSON 引号键值、{@code Authorization}
 * （保留 scheme 前缀）与 {@code Cookie}/{@code Set-Cookie} 整值打码；非敏感内容与日志格式保持不变。</p>
 *
 * <p>仅改消息体（{@code %msg} 的位置）；时间、级别、线程、logger 名等 pattern 其余部分不受影响。
 * 注意：这是日志输出的兜底防线——应用不应主动把敏感数据拼进日志；MDC/异常栈等未被 pattern 引用的字段
 * 不在本 converter 的作用域。</p>
 */
public class MaskingMessageConverter extends MessageConverter {

    @Override
    public String convert(ILoggingEvent event) {
        if (event == null) {
            return null;
        }
        String message = super.convert(event);
        return SensitiveDataMasker.maskMessage(message);
    }
}
