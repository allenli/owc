package com.openweb.owc.classloader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Method;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WebappClassLoaderTest {

    @TempDir
    Path tempDir;

    private Path webapp(String name, Map<String, String> sources) throws Exception {
        Path webapp = tempDir.resolve(name);
        Path classes = webapp.resolve("WEB-INF").resolve("classes");
        TestCompiler.compile(classes, sources);
        return webapp;
    }

    @Test
    void loadsWebappClassChildFirst() throws Exception {
        Path webapp = webapp("app1", Map.of(
                "fixture/Value.java",
                "package fixture; public class Value { public static String get() { return \"A\"; } }"));

        try (WebappClassLoader cl = new WebappClassLoader(webapp, getClass().getClassLoader())) {
            Class<?> value = cl.loadClass("fixture.Value");
            assertThat(cl.isLoadedByWebapp(value)).isTrue();
            assertThat(value.getMethod("get").invoke(null)).isEqualTo("A");
        }
    }

    @Test
    void sharedApiClassesAreParentFirst() throws Exception {
        // 在 webapp 内放一个与容器共享 API 同名的类：应仍由父加载器加载（共享 API 不被覆盖）
        Path webapp = webapp("parentfirst", Map.of(
                "com/openweb/owc/core/Version.java",
                "package com.openweb.owc.core; public class Version { public static String get() { return \"SHADOW\"; } }"));

        try (WebappClassLoader cl = new WebappClassLoader(webapp, getClass().getClassLoader())) {
            Class<?> version = cl.loadClass("com.openweb.owc.core.Version");
            assertThat(cl.isLoadedByWebapp(version)).isFalse();
            assertThat(version.getClassLoader()).isNotSameAs(cl);
            assertThatThrownBy(() -> version.getMethod("get")).isInstanceOf(NoSuchMethodException.class);
        }
    }

    @Test
    void resourcesAreLoadedWebappFirstThenParent() throws Exception {
        Path webapp = webapp("resources", Map.of(
                "fixture/Marker.java",
                "package fixture; public class Marker { }"));
        Path local = webapp.resolve("WEB-INF").resolve("classes").resolve("META-INF").resolve("local.txt");
        Files.createDirectories(local.getParent());
        Files.writeString(local, "local-resource", StandardCharsets.UTF_8);

        try (WebappClassLoader cl = new WebappClassLoader(webapp, getClass().getClassLoader())) {
            URL url = cl.getResource("META-INF/local.txt");
            assertThat(url).isNotNull();
            assertThat(url.getPath()).contains("resources");
            assertThat(new String(url.openStream().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("local-resource");

            // 仅父加载器可见的资源仍可回退获取
            URL parentOnly = cl.getResource("com/openweb/owc/core/Version.class");
            assertThat(parentOnly).isNotNull();
        }
    }

    @Test
    void loadsClassesFromWebInfLibJars() throws Exception {
        Path webapp = tempDir.resolve("jar-app");
        Path staging = tempDir.resolve("jar-staging");
        TestCompiler.compile(staging, Map.of(
                "fixture/JarValue.java",
                "package fixture; public class JarValue { public static String get() { return \"JAR\"; } }"));
        Path jarFile = webapp.resolve("WEB-INF").resolve("lib").resolve("demo.jar");
        TestCompiler.jar(jarFile, staging, "fixture/JarValue.class");

        try (WebappClassLoader cl = new WebappClassLoader(webapp, getClass().getClassLoader())) {
            assertThat(cl.jarFiles()).hasSize(1);
            Class<?> value = cl.loadClass("fixture.JarValue");
            assertThat(cl.isLoadedByWebapp(value)).isTrue();
            assertThat(value.getMethod("get").invoke(null)).isEqualTo("JAR");
        }
    }

    @Test
    void missingClassThrowsClassNotFoundException() throws Exception {
        Path webapp = webapp("empty", Map.of(
                "fixture/Empty.java", "package fixture; public class Empty { }"));
        try (WebappClassLoader cl = new WebappClassLoader(webapp, getClass().getClassLoader())) {
            assertThatThrownBy(() -> cl.loadClass("no.such.Thing"))
                    .isInstanceOf(ClassNotFoundException.class);
        }
    }

    @Test
    void closeIsIdempotentAndMarksClosed() throws Exception {
        Path webapp = webapp("closable", Map.of(
                "fixture/Closable.java", "package fixture; public class Closable { }"));
        WebappClassLoader cl = new WebappClassLoader(webapp, getClass().getClassLoader());
        cl.close();
        cl.close();
        assertThat(cl.isClosed()).isTrue();
    }

    @Test
    void separateInstancesAreIsolated() throws Exception {
        Path a = webapp("iso-a", Map.of(
                "fixture/Value.java",
                "package fixture; public class Value { public static String get() { return \"A\"; } }"));
        Path b = webapp("iso-b", Map.of(
                "fixture/Value.java",
                "package fixture; public class Value { public static String get() { return \"B\"; } }"));

        try (WebappClassLoader clA = new WebappClassLoader(a, getClass().getClassLoader());
             WebappClassLoader clB = new WebappClassLoader(b, getClass().getClassLoader())) {
            Class<?> classA = clA.loadClass("fixture.Value");
            Class<?> classB = clB.loadClass("fixture.Value");
            assertThat(classA).isNotSameAs(classB);
            Method getA = classA.getMethod("get");
            Method getB = classB.getMethod("get");
            assertThat(getA.invoke(null)).isEqualTo("A");
            assertThat(getB.invoke(null)).isEqualTo("B");
        }
    }
}
