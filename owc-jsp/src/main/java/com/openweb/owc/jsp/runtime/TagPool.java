package com.openweb.owc.jsp.runtime;

import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.servlet.jsp.tagext.Tag;

/**
 * classic tag handler 实例池（{@link Tag} / {@link jakarta.servlet.jsp.tagext.BodyTag} /
 * {@link jakarta.servlet.jsp.tagext.IterationTag}）。
 *
 * <p><b>范围</b>：只池化 classic {@code Tag}。{@code SimpleTag}（含 tag 文件生成的处理器）<b>不</b>池化：
 * Jakarta Server Pages 3.0 §7.1.5 明确规定 {@code SimpleTag} 实例执行后即丢弃、不得缓存复用
 * （"The same instance must not be cached and reused"），故每次调用仍新建（与既有语义一致）。</p>
 *
 * <p><b>归属/生命周期</b>：每个 {@link com.openweb.owc.jsp.JspServlet} 持有本类的一个实例，经
 * {@link JspRuntime.Env} 暴露给 {@link PageContextImpl}；不使用 static 引用（无 ClassLoader 泄漏）。
 * {@code JspServlet.destroy()} 调用 {@link #clear()} 释放全部实例/类引用并关闭池（此后的归还直接丢弃、
 * 取用新建）。池中实例均已 {@code release()}（归还时调用），不会二次 release。</p>
 *
 * <p><b>复用键 = (tag class, 属性名集合)</b>：只有属性名集合完全一致的两次调用才共享实例（与 OC4J/JSP
 * 规范「属性集合相同方可复用」一致）。因此被省略的可选属性不会读到上一次调用的残留值：不同属性集合
 * 的调用不会拿到该实例，而是新建实例（字段保持构造器默认值）。同一键下每次调用都会重新 set 全部属性。</p>
 *
 * <p><b>状态重置/异常</b>：归还前由 {@link TagRuntime} 调用 {@code release()}（与未池化时「每次用完都
 * release」的既有行为一致；子类 override 的 release 负责清内部状态），释放失败、动态属性参与、执行抛
 * 异常或属性设置失败时实例一律丢弃（release 尽力调用），不放回池。嵌套/并行调用通过「借出后不在池中」
 * 保证一个实例同一时刻只属于一个调用（不跨线程共享）。</p>
 *
 * <p><b>容量</b>：每个键最多 {@value #DEFAULT_MAX_PER_KEY} 个、全池最多 {@value #DEFAULT_MAX_TOTAL} 个；
 * 超出即丢弃（已 release）。并发下容量为近似上限（允许极小越界）。</p>
 */
public final class TagPool {

    /** 每个 (class, 属性集合) 键最多缓存的实例数。 */
    public static final int DEFAULT_MAX_PER_KEY = 8;
    /** 整个池最多缓存的实例数。 */
    public static final int DEFAULT_MAX_TOTAL = 256;

    /** 兼容旧 3 参数 {@link JspRuntime.Env} 的无状态「不池化」单例（不持有任何引用，ClassLoader 安全）。 */
    private static final TagPool DISABLED = new TagPool(false, 0, 0);

    private final boolean enabled;
    private final int maxPerKey;
    private final int maxTotal;
    private final ConcurrentHashMap<Key, ConcurrentLinkedDeque<Tag>> pools = new ConcurrentHashMap<>();
    private final AtomicInteger pooled = new AtomicInteger();
    private final AtomicLong allocated = new AtomicLong();
    private final AtomicLong reused = new AtomicLong();
    private final AtomicLong recycled = new AtomicLong();
    private final AtomicLong discarded = new AtomicLong();
    private final AtomicLong clearedTotal = new AtomicLong();
    private volatile boolean closed;

    private TagPool(boolean enabled, int maxPerKey, int maxTotal) {
        this.enabled = enabled;
        this.maxPerKey = maxPerKey;
        this.maxTotal = maxTotal;
    }

    /** 新建一个启用池化的池（每 JspServlet 一份）。 */
    public static TagPool create() {
        return new TagPool(true, DEFAULT_MAX_PER_KEY, DEFAULT_MAX_TOTAL);
    }

    /** 启用池化 + 自定义容量（测试/诊断；非法容量按默认值处理）。 */
    public static TagPool create(int maxPerKey, int maxTotal) {
        return new TagPool(true, maxPerKey > 0 ? maxPerKey : DEFAULT_MAX_PER_KEY,
                maxTotal > 0 ? maxTotal : DEFAULT_MAX_TOTAL);
    }

    /** 不池化的无状态单例（供旧 3 参数 {@link JspRuntime.Env} 兼容构造使用）。 */
    public static TagPool disabled() {
        return DISABLED;
    }

    public boolean enabled() {
        return enabled;
    }

    public int maxPerKey() {
        return maxPerKey;
    }

    public int maxTotal() {
        return maxTotal;
    }

    /**
     * 属性名集合签名：排序 + 长度前缀编码（与属性在页面里的书写顺序无关，且不同集合不会拼接碰撞）。
     * 不同集合 → 不同键 → 不共享实例。
     */
    public static String signature(String[] attributeNames) {
        if (attributeNames == null || attributeNames.length == 0) {
            return "";
        }
        String[] sorted = attributeNames.clone();
        Arrays.sort(sorted);
        StringBuilder sb = new StringBuilder();
        for (String name : sorted) {
            String n = name == null ? "" : name;
            sb.append(n.length()).append(':').append(n);
        }
        return sb.toString();
    }

    /** 池键：tag 类 + 属性名集合签名。 */
    public record Key(Class<?> tagClass, String attributeSignature) {
    }

    /**
     * 取得一个 classic Tag 实例：池中有同键（已 release）实例则复用，否则反射新建。
     *
     * <p>调用方须已确认 {@code tagClass} 实现 {@link Tag} 且<b>不</b>实现
     * {@link jakarta.servlet.jsp.tagext.SimpleTag}。</p>
     */
    public <T extends Tag> T acquire(Class<T> tagClass, String attributeSignature) throws ReflectiveOperationException {
        String sig = attributeSignature == null ? "" : attributeSignature;
        if (enabled && tagClass != null) {
            ConcurrentLinkedDeque<Tag> deque = pools.get(new Key(tagClass, sig));
            if (deque != null) {
                Tag hit;
                while ((hit = deque.pollFirst()) != null) {
                    pooled.decrementAndGet();
                    reused.incrementAndGet();
                    return tagClass.cast(hit);
                }
            }
        }
        allocated.incrementAndGet();
        // 构造异常（InvocationTargetException 等）保持原样抛出，由 TagRuntime 统一包装为 JspException
        return tagClass.getDeclaredConstructor().newInstance();
    }

    /**
     * 归还一个已成功 {@code release()} 的实例（成功路径）。池已关闭/已满/未启用 → 丢弃（不再 release）。
     * 调用前必须确保没有动态属性和异常。
     */
    public void recycle(Class<? extends Tag> tagClass, String attributeSignature, Tag instance) {
        if (!enabled || closed || tagClass == null || instance == null) {
            discarded.incrementAndGet();
            return;
        }
        String sig = attributeSignature == null ? "" : attributeSignature;
        Key key = new Key(tagClass, sig);
        ConcurrentLinkedDeque<Tag> deque = pools.computeIfAbsent(key, k -> new ConcurrentLinkedDeque<>());
        if (deque.size() >= maxPerKey || pooled.get() >= maxTotal) {
            // 池满：实例已 release，直接丢弃（若键变空可留待 clear/自然回收）；计数为 discarded
            discarded.incrementAndGet();
            return;
        }
        deque.offerFirst(instance);
        pooled.incrementAndGet();
        recycled.incrementAndGet();
    }

    /** 记录一个未归还的实例（异常路径 / 动态属性 / release 失败 / 池未启用等）。 */
    public void discard() {
        discarded.incrementAndGet();
    }

    /**
     * 清空池并关闭：释放全部已池化实例与其类的引用（JspServlet.destroy() 调用）。
     * 已归还实例此前已 release()，此处不重复调用。返回被清掉的实例数。
     */
    public int clear() {
        closed = true;
        int n = 0;
        for (Key key : pools.keySet()) {
            ConcurrentLinkedDeque<Tag> deque = pools.remove(key);
            if (deque != null) {
                int size = deque.size();
                deque.clear();
                n += size;
            }
        }
        pools.clear();
        pooled.set(0);
        clearedTotal.addAndGet(n);
        return n;
    }

    /** 诊断/测试：当前统计快照。 */
    public Stats stats() {
        return new Stats(enabled, closed, allocated.get(), reused.get(), recycled.get(), discarded.get(),
                clearedTotal.get(), pooled.get(), pools.size(), maxPerKey, maxTotal);
    }

    /** 池统计（只读快照）。{@code allocated} = 反射新建数；{@code reused} = 池命中数；{@code recycled} = 成功归还数。 */
    public record Stats(boolean enabled, boolean closed, long allocated, long reused, long recycled, long discarded,
                        long cleared, int pooled, int keys, int maxPerKey, int maxTotal) {
    }
}
