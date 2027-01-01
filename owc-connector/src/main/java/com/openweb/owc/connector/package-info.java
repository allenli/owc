/**
 * owc-connector：连接器模块。
 *
 * <p>关键解耦点：本模块定义 {@code RequestAdapter} 接口（连接器↔容器唯一桥接），
 * 由 owc-container 提供实现、owc-bootstrap 装配——本模块<b>禁止依赖 owc-container</b>。</p>
 *
 * <p>实现状态：Phase 3 已交付 HTTP 部分（NioEndpoint/Http11Processor/NioConnection/RequestAdapter SPI），
 * Phase 6 交付 TLS 端点（TlsEndpoint）。</p>
 */
package com.openweb.owc.connector;
