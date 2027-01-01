package com.openweb.owc.classloader;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LeakDetectorTest {

    @TempDir
    Path tempDir;

    private WeakReference<ClassLoader> loadAndDrop(Path webapp) throws Exception {
        WebappClassLoader cl = new WebappClassLoader(webapp, getClass().getClassLoader());
        Class<?> value = cl.loadClass("fixture.Value");
        assertThat(value.getMethod("get").invoke(null)).isEqualTo("A");
        cl.close();
        return new WeakReference<>(cl);
    }

    @Test
    void closedWebappClassLoaderBecomesGarbageCollected() throws Exception {
        Path webapp = tempDir.resolve("leak-app");
        Path classes = webapp.resolve("WEB-INF").resolve("classes");
        TestCompiler.compile(classes, Map.of(
                "fixture/Value.java",
                "package fixture; public class Value { public static String get() { return \"A\"; } }"));

        WeakReference<ClassLoader> reference = loadAndDrop(webapp);
        assertThat(LeakDetector.isGarbageCollected(reference, 5000)).isTrue();
    }

    @Test
    void cleanupIsSafeForNullAndForeignClassLoaders() {
        LeakDetector.cleanup(null);
        LeakDetector.cleanup(getClass().getClassLoader());
        assertThat(LeakDetector.deregisterJdbcDrivers(getClass().getClassLoader())).isGreaterThanOrEqualTo(0);
    }
}
