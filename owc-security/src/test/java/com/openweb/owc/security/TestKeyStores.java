package com.openweb.owc.security;

import java.nio.file.Path;

/**
 * 测试辅助：用 JDK keytool 生成自签名 PKCS12 keystore（仅测试）。
 */
final class TestKeyStores {

    private TestKeyStores() {
    }

    static Path generate(Path keystore, String password) throws Exception {
        return generate(keystore, password, "localhost");
    }

    /** 生成 CN/SAN=host 的自签名 keystore（SNI 多证书测试用）。 */
    static Path generate(Path keystore, String password, String host) throws Exception {
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        ProcessBuilder pb = new ProcessBuilder(
                keytool, "-genkeypair", "-alias", "owc", "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "365", "-dname", "CN=" + host,
                "-ext", "SAN=dns:" + host,
                "-keystore", keystore.toString(), "-storetype", "PKCS12",
                "-storepass", password, "-keypass", password, "-noprompt");
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes());
        int rc = process.waitFor();
        if (rc != 0) {
            throw new IllegalStateException("keytool failed (exit " + rc + "): " + output);
        }
        return keystore;
    }
}
