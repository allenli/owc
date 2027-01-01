package com.openweb.owc.classloader;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * 测试辅助：运行时用 JDK 编译器编译小型 Java 源（用于构造 webapp 类加载夹具）。
 */
final class TestCompiler {

    private TestCompiler() {
    }

    static void compile(Path outDir, Map<String, String> sources) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("JDK compiler is not available (need JDK, not JRE)");
        }
        Path srcDir = outDir.resolveSibling(outDir.getFileName() + "-src");
        Files.createDirectories(srcDir);
        Files.createDirectories(outDir);
        List<String> args = new ArrayList<>();
        args.add("-d");
        args.add(outDir.toString());
        args.add("-classpath");
        args.add(System.getProperty("java.class.path"));
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            Path sourceFile = srcDir.resolve(entry.getKey());
            Files.createDirectories(sourceFile.getParent());
            Files.writeString(sourceFile, entry.getValue(), StandardCharsets.UTF_8);
            args.add(sourceFile.toString());
        }
        int result = compiler.run(null, null, null, args.toArray(new String[0]));
        if (result != 0) {
            throw new IllegalStateException("Test compilation failed with exit code " + result);
        }
    }

    static Path compileSingle(Path webappClassesDir, String relativePath, String source) throws IOException {
        compile(webappClassesDir, Map.of(relativePath, source));
        return webappClassesDir;
    }

    static void jar(Path jarFile, Path classesDir, String... entries) throws IOException {
        Files.createDirectories(jarFile.getParent());
        try (var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(jarFile))) {
            for (String entry : entries) {
                Path file = classesDir.resolve(entry);
                if (!Files.isRegularFile(file)) {
                    continue;
                }
                out.putNextEntry(new java.util.zip.ZipEntry(entry));
                out.write(Files.readAllBytes(file));
                out.closeEntry();
            }
        }
    }

    static File fileOf(Path p) {
        return p.toFile();
    }
}
