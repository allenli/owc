/**
 * owc-container：容器核心模块（容器树与请求分发）。
 *
 * <p>实现 owc-connector 的 {@code RequestAdapter}（ContainerAdapter），
 * 由 owc-bootstrap 注入连接器，保持连接器对容器零依赖。</p>
 *
 * <p>实现状态：Phase 4 已交付（Container 树/Pipeline/Valve/Mapper/ContainerAdapter/ServletContainer/错误页/欢迎文件）。</p>
 */
package com.openweb.owc.container;
