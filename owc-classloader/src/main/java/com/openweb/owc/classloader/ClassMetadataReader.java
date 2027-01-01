package com.openweb.owc.classloader;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * 基于 ASM 的类文件元数据读取（注解、类名、父类、接口、版本）。
 *
 * <p>只读取结构信息，不加载/初始化类，避免注解扫描触发静态初始化。</p>
 */
public final class ClassMetadataReader {

    /** 注解数据：descriptor + 元素值（字符串/数字/布尔/枚举名/数组/嵌套注解 Map）。 */
    public record AnnotationData(String descriptor, Map<String, Object> values) {
    }

    /** 类元数据。 */
    public record ClassInfo(String className, String superName, List<String> interfaces,
                            Map<String, AnnotationData> annotations, int majorVersion) {

        public boolean hasAnnotation(String descriptor) {
            return annotations.containsKey(descriptor);
        }

        public AnnotationData annotation(String descriptor) {
            return annotations.get(descriptor);
        }
    }

    public ClassInfo read(byte[] classBytes) {
        Collector collector = new Collector();
        new ClassReader(classBytes).accept(collector,
                ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return new ClassInfo(collector.className, collector.superName, collector.interfaces,
                collector.annotations, collector.majorVersion);
    }

    /** 类型描述符 → 类名（"Lcom/x/Y;" → "com.x.Y"）。 */
    public static String toClassName(String descriptor) {
        if (descriptor == null || descriptor.length() < 2 || descriptor.charAt(0) != 'L'
                || descriptor.charAt(descriptor.length() - 1) != ';') {
            return descriptor;
        }
        return descriptor.substring(1, descriptor.length() - 1).replace('/', '.');
    }

    private static final class Collector extends ClassVisitor {
        String className;
        String superName;
        List<String> interfaces = List.of();
        int majorVersion;
        final Map<String, AnnotationData> annotations = new LinkedHashMap<>();

        Collector() {
            super(Opcodes.ASM9);
        }

        @Override
        public void visit(int version, int access, String name, String signature, String superName,
                          String[] interfaces) {
            this.majorVersion = version & 0xFFFF;
            this.className = name.replace('/', '.');
            this.superName = superName == null ? null : superName.replace('/', '.');
            this.interfaces = interfaces == null ? List.of()
                    : Arrays.stream(interfaces).map(i -> i.replace('/', '.')).toList();
        }

        @Override
        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            Map<String, Object> values = new LinkedHashMap<>();
            annotations.put(descriptor, new AnnotationData(descriptor, values));
            return new ValueCollector(values);
        }
    }

    private static final class ValueCollector extends AnnotationVisitor {
        private final Map<String, Object> values;

        ValueCollector(Map<String, Object> values) {
            super(Opcodes.ASM9);
            this.values = values;
        }

        @Override
        public void visit(String name, Object value) {
            values.put(name, value instanceof Type type ? type.getDescriptor() : value);
        }

        @Override
        public void visitEnum(String name, String descriptor, String value) {
            values.put(name, value);
        }

        @Override
        public AnnotationVisitor visitAnnotation(String name, String descriptor) {
            Map<String, Object> nested = new LinkedHashMap<>();
            values.put(name, nested);
            return new ValueCollector(nested);
        }

        @Override
        public AnnotationVisitor visitArray(String name) {
            List<Object> list = new ArrayList<>();
            values.put(name, list);
            return new ArrayCollector(list);
        }
    }

    private static final class ArrayCollector extends AnnotationVisitor {
        private final List<Object> list;

        ArrayCollector(List<Object> list) {
            super(Opcodes.ASM9);
            this.list = list;
        }

        @Override
        public void visit(String name, Object value) {
            list.add(value instanceof Type type ? type.getDescriptor() : value);
        }

        @Override
        public void visitEnum(String name, String descriptor, String value) {
            list.add(value);
        }

        @Override
        public AnnotationVisitor visitAnnotation(String name, String descriptor) {
            Map<String, Object> nested = new LinkedHashMap<>();
            list.add(nested);
            return new ValueCollector(nested);
        }
    }
}
