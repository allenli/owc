/**
 * owc-websocket：WebSocket 扩展模块。
 *
 * <p>经 owc-connector 的 {@code UpgradeProtocol} SPI 接入（连接器不感知本模块）；
 * 协议实现边界（帧/掩码/UTF-8/关闭语义/限制）见 docs/protocol/websocket-protocol.md。</p>
 *
 * <p>实现状态：Phase 2 骨架；Phase 6 交付（RFC 6455 服务端 + jakarta.websocket 服务端）；
 * Phase 7 增强：RFC 7692 permessage-deflate（no_context_takeover）、服务端主动心跳 / maxIdleTimeout、
 * Encoder/Decoder、MessageHandler.Partial 与 @OnMessage partial。</p>
 */
package com.openweb.owc.websocket;
