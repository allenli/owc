/**
 * owc-deployer：应用部署模块。
 *
 * <p>安全强制：WarExtractor 校验 zip 炸弹与路径穿越；
 * WebXmlParser 使用 StAX 并禁用 DTD/外部实体（docs/security/threat-model.md 第 3 节）。</p>
 *
 * <p>实现状态：Phase 5 已交付（HostDeployer/WebXmlParser/WebXml/WarExtractor/AnnotationScanner/SciProcessor/热部署/回滚）。</p>
 */
package com.openweb.owc.deployer;
