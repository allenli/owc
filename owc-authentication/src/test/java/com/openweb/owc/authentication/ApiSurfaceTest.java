package com.openweb.owc.authentication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import jakarta.security.auth.message.AuthStatus;

/**
 * Jakarta Authentication 3.0.0 API 面（P0 自建校验；TCK 没有 signature test）：
 * 36 个 class 文件清单、包名（只有 {@code jakarta.security.auth.message.*}，无 {@code jakarta.authentication}）、
 * JPMS module 描述（exports 4 包 / requires java.base）、以及 API 类来源必须是 API jar（不得由 OWC 复制）。
 */
class ApiSurfaceTest {

    /** API jar 3.0.0 的 36 个 .class 条目（含 module-info 与 inner/anonymous class）。 */
    private static final List<String> API_CLASS_ENTRIES = List.of(
            "jakarta/security/auth/message/AuthException.class",
            "jakarta/security/auth/message/AuthStatus.class",
            "jakarta/security/auth/message/ClientAuth.class",
            "jakarta/security/auth/message/MessageInfo.class",
            "jakarta/security/auth/message/MessagePolicy$ProtectionPolicy.class",
            "jakarta/security/auth/message/MessagePolicy$Target.class",
            "jakarta/security/auth/message/MessagePolicy$TargetPolicy.class",
            "jakarta/security/auth/message/MessagePolicy.class",
            "jakarta/security/auth/message/ServerAuth.class",
            "jakarta/security/auth/message/callback/CallerPrincipalCallback.class",
            "jakarta/security/auth/message/callback/CertStoreCallback.class",
            "jakarta/security/auth/message/callback/GroupPrincipalCallback.class",
            "jakarta/security/auth/message/callback/PasswordValidationCallback.class",
            "jakarta/security/auth/message/callback/PrivateKeyCallback$AliasRequest.class",
            "jakarta/security/auth/message/callback/PrivateKeyCallback$DigestRequest.class",
            "jakarta/security/auth/message/callback/PrivateKeyCallback$IssuerSerialNumRequest.class",
            "jakarta/security/auth/message/callback/PrivateKeyCallback$Request.class",
            "jakarta/security/auth/message/callback/PrivateKeyCallback$SubjectKeyIDRequest.class",
            "jakarta/security/auth/message/callback/PrivateKeyCallback.class",
            "jakarta/security/auth/message/callback/SecretKeyCallback$AliasRequest.class",
            "jakarta/security/auth/message/callback/SecretKeyCallback$Request.class",
            "jakarta/security/auth/message/callback/SecretKeyCallback.class",
            "jakarta/security/auth/message/callback/TrustStoreCallback.class",
            "jakarta/security/auth/message/config/AuthConfig.class",
            "jakarta/security/auth/message/config/AuthConfigFactory$1.class",
            "jakarta/security/auth/message/config/AuthConfigFactory$RegistrationContext.class",
            "jakarta/security/auth/message/config/AuthConfigFactory.class",
            "jakarta/security/auth/message/config/AuthConfigProvider.class",
            "jakarta/security/auth/message/config/ClientAuthConfig.class",
            "jakarta/security/auth/message/config/ClientAuthContext.class",
            "jakarta/security/auth/message/config/RegistrationListener.class",
            "jakarta/security/auth/message/config/ServerAuthConfig.class",
            "jakarta/security/auth/message/config/ServerAuthContext.class",
            "jakarta/security/auth/message/module/ClientAuthModule.class",
            "jakarta/security/auth/message/module/ServerAuthModule.class",
            "module-info.class");

    private static Path apiJar() throws Exception {
        return Path.of(AuthStatus.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    @Test
    void apiJarHasExactlyThe36ClassFiles() throws Exception {
        Path jar = apiJar();
        assertThat(jar.getFileName().toString()).isEqualTo("jakarta.authentication-api-3.0.0.jar");
        List<String> actual = new ArrayList<>();
        try (JarFile jf = new JarFile(jar.toFile())) {
            jf.stream().map(java.util.jar.JarEntry::getName)
                    .filter(n -> n.endsWith(".class")).forEach(actual::add);
        }
        assertThat(actual).hasSize(36);
        assertThat(new LinkedHashSet<>(actual)).containsExactlyInAnyOrderElementsOf(API_CLASS_ENTRIES);
    }

    @Test
    void allApiClassesLoadAndComeFromTheApiJar() throws Exception {
        Path apiJar = apiJar();
        int loaded = 0;
        for (String entry : API_CLASS_ENTRIES) {
            if (entry.equals("module-info.class")) {
                continue;
            }
            String className = entry.substring(0, entry.length() - ".class".length()).replace('/', '.');
            Class<?> type = Class.forName(className);
            assertThat(type.getPackageName()).startsWith("jakarta.security.auth.message");
            URI source = type.getProtectionDomain().getCodeSource() == null ? null
                    : type.getProtectionDomain().getCodeSource().getLocation().toURI();
            // API 类必须来自 API jar，而不是被 OWC 复制/重打包进自家模块。
            assertThat(source).isEqualTo(apiJar.toUri());
            loaded++;
        }
        assertThat(loaded).isEqualTo(35);
    }

    @Test
    void noWrongJakartaAuthenticationJavaPackageOrOwcCopy() throws Exception {
        // 3.0.0 API 只有 jakarta.security.auth.message.*；Java 包 jakarta.authentication 不存在。
        assertThatThrownBy(() -> Class.forName("jakarta.authentication.AuthStatus"))
                .isInstanceOf(ClassNotFoundException.class);
        assertThatThrownBy(() -> Class.forName("jakarta.authentication.MessageInfo"))
                .isInstanceOf(ClassNotFoundException.class);
        try (JarFile jf = new JarFile(apiJar().toFile())) {
            assertThat(jf.stream().map(java.util.jar.JarEntry::getName)
                    .filter(n -> n.startsWith("jakarta/authentication/"))).isEmpty();
        }
        // OWC 实现位于 com.openweb.owc.authentication，不实现/不复制 API 类型。
        assertThat(AuthConfigFactoryImpl.class.getPackageName()).isEqualTo("com.openweb.owc.authentication");
        assertThat(AuthConfigFactoryImpl.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .isNotEqualTo(apiJar().toUri());
    }

    @Test
    void jpmsDescriptorExportsFourPackagesAndRequiresOnlyJavaBase() throws Exception {
        Path jar = apiJar();
        assertThat(Files.isRegularFile(jar)).isTrue();
        Set<ModuleReference> found = ModuleFinder.of(jar).findAll();
        assertThat(found).hasSize(1);
        ModuleReference ref = found.iterator().next();
        ModuleDescriptor descriptor = ref.descriptor();
        assertThat(descriptor.name()).isEqualTo("jakarta.security.auth.message");
        assertThat(descriptor.exports()).extracting(ModuleDescriptor.Exports::source)
                .containsExactlyInAnyOrder("jakarta.security.auth.message", "jakarta.security.auth.message.callback",
                        "jakarta.security.auth.message.config", "jakarta.security.auth.message.module");
        assertThat(descriptor.requires()).extracting(ModuleDescriptor.Requires::name)
                .containsExactly("java.base");
    }

    @Test
    void serverAuthDefaultMethodsAreRealIn3_0() throws Exception {
        // 3.0 的 default 方法：ServerAuth.secureResponse/cleanSubject、ClientAuth.validateResponse/cleanSubject。
        assertThat(jakarta.security.auth.message.ServerAuth.class
                .getMethod("secureResponse", jakarta.security.auth.message.MessageInfo.class,
                        javax.security.auth.Subject.class).isDefault()).isTrue();
        assertThat(jakarta.security.auth.message.ServerAuth.class
                .getMethod("cleanSubject", jakarta.security.auth.message.MessageInfo.class,
                        javax.security.auth.Subject.class).isDefault()).isTrue();
        // MessagePolicy 只有 (TargetPolicy[], boolean) 构造器，没有静态 getMandatoryPolicy()。
        assertThatThrownBy(() -> jakarta.security.auth.message.MessagePolicy.class
                .getMethod("getMandatoryPolicy")).isInstanceOf(NoSuchMethodException.class);
        // Target 是接口（不是 class）。
        assertThat(jakarta.security.auth.message.MessagePolicy.Target.class.isInterface()).isTrue();
    }
}
