/**
 * owc-security：安全模块。
 *
 * <p>原则：密码学仅使用 JDK JCA（TLS/PBKDF2/SecureRandom），
 * 不引入第三方密码学实现；全部组件在 Phase 6 交付、Phase 7 加固。</p>
 *
 * <p>实现状态：Phase 6 已交付部分：Pbkdf2PasswordHash/Role/ManagementUser/SecurityHeaders/
 * TlsConfig/TlsContextFactory/SecurityChecklist/SensitiveDataMasker（22 项测试）；
 * Realm/Authenticator/Authorizer/mTLS 属后续阶段。</p>
 */
package com.openweb.owc.security;
