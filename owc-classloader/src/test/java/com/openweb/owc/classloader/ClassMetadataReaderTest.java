package com.openweb.owc.classloader;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClassMetadataReaderTest {

    @TempDir
    Path tempDir;

    static final String ANNO_SOURCE = """
            package fixture;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            @Target(ElementType.TYPE)
            public @interface MyAnno {
                String value() default "x";
                String[] names() default {};
                int num() default 1;
                boolean flag() default true;
            }
            """;

    static final String ANNOTATED_SOURCE = """
            package fixture;
            @MyAnno(value = "hello", names = {"a", "b"}, num = 7, flag = true)
            public class Annotated extends java.util.ArrayList implements java.io.Serializable { }
            """;

    @Test
    void readsClassMetadataAndAnnotationValues() throws Exception {
        Path out = tempDir.resolve("classes");
        TestCompiler.compile(out, Map.of(
                "fixture/MyAnno.java", ANNO_SOURCE,
                "fixture/Annotated.java", ANNOTATED_SOURCE));

        byte[] bytes = Files.readAllBytes(out.resolve("fixture").resolve("Annotated.class"));
        ClassMetadataReader.ClassInfo info = new ClassMetadataReader().read(bytes);

        assertThat(info.className()).isEqualTo("fixture.Annotated");
        assertThat(info.superName()).isEqualTo("java.util.ArrayList");
        assertThat(info.interfaces()).contains("java.io.Serializable");
        assertThat(info.majorVersion()).isGreaterThanOrEqualTo(52);
        assertThat(info.hasAnnotation("Lfixture/MyAnno;")).isTrue();

        ClassMetadataReader.AnnotationData data = info.annotation("Lfixture/MyAnno;");
        assertThat(data.values()).containsEntry("value", "hello");
        assertThat(data.values()).containsEntry("num", 7);
        assertThat(data.values()).containsEntry("flag", true);
        @SuppressWarnings("unchecked")
        List<String> names = (List<String>) data.values().get("names");
        assertThat(names).containsExactly("a", "b");
    }

    @Test
    void unannotatedClassHasNoAnnotations() throws Exception {
        Path out = tempDir.resolve("plain");
        TestCompiler.compile(out, Map.of("fixture/Plain.java", "package fixture; public class Plain { }"));
        byte[] bytes = Files.readAllBytes(out.resolve("fixture").resolve("Plain.class"));
        ClassMetadataReader.ClassInfo info = new ClassMetadataReader().read(bytes);
        assertThat(info.className()).isEqualTo("fixture.Plain");
        assertThat(info.annotations()).isEmpty();
        assertThat(info.superName()).isEqualTo("java.lang.Object");
    }

    @Test
    void descriptorToClassName() {
        assertThat(ClassMetadataReader.toClassName("Lcom/example/Foo;")).isEqualTo("com.example.Foo");
        assertThat(ClassMetadataReader.toClassName("java.lang.String")).isEqualTo("java.lang.String");
    }
}
