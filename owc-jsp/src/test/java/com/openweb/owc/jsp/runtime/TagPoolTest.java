package com.openweb.owc.jsp.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import jakarta.servlet.jsp.tagext.TagSupport;

/**
 * {@link TagPool} 单元测试：按 (class, 属性集合) 复用、属性集合隔离、容量上限、clear/destroy 关闭、
 * disabled 兼容单例不持有引用。
 */
class TagPoolTest {

    /** 测试用 classic Tag（构造计数）。 */
    public static class PooledTag extends TagSupport {
        static final AtomicInteger CREATED = new AtomicInteger();
        private final int id = CREATED.incrementAndGet();

        public PooledTag() {
        }

        public int id() {
            return id;
        }
    }

    private static String sig(String... names) {
        return TagPool.signature(names);
    }

    @Test
    void reusesSameClassAndAttributeSetAndSeparatesDifferentSets() throws Exception {
        PooledTag.CREATED.set(0);
        TagPool pool = TagPool.create();
        Class<? extends PooledTag> cls = PooledTag.class;
        String valueSig = sig("value");
        String countSig = sig("count");

        PooledTag first = pool.acquire(cls, valueSig);
        assertThat(pool.stats().allocated()).isEqualTo(1);
        assertThat(pool.stats().reused()).isZero();
        pool.recycle(cls, valueSig, first);

        PooledTag again = pool.acquire(cls, valueSig);
        assertThat(again).isSameAs(first);
        assertThat(pool.stats().allocated()).isEqualTo(1);
        assertThat(pool.stats().reused()).isEqualTo(1);
        assertThat(pool.stats().recycled()).isEqualTo(1);
        assertThat(pool.stats().pooled()).isZero();

        // 属性集合不同 → 不共享实例（避免可选属性残留）
        PooledTag other = pool.acquire(cls, countSig);
        assertThat(other).isNotSameAs(first);
        assertThat(pool.stats().allocated()).isEqualTo(2);
        PooledTag noAttrs = pool.acquire(cls, sig());
        assertThat(noAttrs).isNotSameAs(first).isNotSameAs(other);
        assertThat(pool.stats().allocated()).isEqualTo(3);
        assertThat(pool.stats().keys()).as("value 键仍保留空队列，其余键尚未归还").isEqualTo(1);
    }

    @Test
    void signatureIsOrderIndependentAndDistinguishesSets() {
        assertThat(TagPool.signature(new String[] {"b", "a"})).isEqualTo(TagPool.signature(new String[] {"a", "b"}));
        assertThat(TagPool.signature(new String[] {"a", "b"})).isNotEqualTo(TagPool.signature(new String[] {"a"}));
        assertThat(TagPool.signature(new String[0])).isEmpty();
        assertThat(TagPool.signature(null)).isEmpty();
        // 不会因拼接产生歧义（a\0b vs ab）
        assertThat(TagPool.signature(new String[] {"a\u0000b"})).isNotEqualTo(TagPool.signature(new String[] {"a", "b"}));
    }

    @Test
    void respectsPerKeyAndTotalCapacityAndDiscardsOverflow() throws Exception {
        PooledTag.CREATED.set(0);
        TagPool pool = TagPool.create(2, 3);
        Class<? extends PooledTag> cls = PooledTag.class;
        String valueSig = sig("value");
        String countSig = sig("count");

        PooledTag a = pool.acquire(cls, valueSig);
        PooledTag b = pool.acquire(cls, valueSig);
        PooledTag c = pool.acquire(cls, valueSig);
        pool.recycle(cls, valueSig, a);
        pool.recycle(cls, valueSig, b);
        pool.recycle(cls, valueSig, c); // 每键上限 2 → c 被丢弃
        assertThat(pool.stats().pooled()).isEqualTo(2);
        assertThat(pool.stats().discarded()).isEqualTo(1);

        // 全池上限 3：另一个键只能再放 1 个
        PooledTag d = pool.acquire(cls, countSig);
        PooledTag e = pool.acquire(cls, countSig);
        pool.recycle(cls, countSig, d);
        pool.recycle(cls, countSig, e); // 每键 2 未超，但全池已 3 → e 丢弃
        assertThat(pool.stats().pooled()).isEqualTo(3);
        assertThat(pool.stats().discarded()).isEqualTo(2);
        assertThat(pool.stats().keys()).isEqualTo(2);

        // 取回的两个 value 实例正是 a/b（LIFO），c 不在池中
        assertThat(pool.acquire(cls, valueSig)).isSameAs(b);
        assertThat(pool.acquire(cls, valueSig)).isSameAs(a);
        assertThat(pool.acquire(cls, valueSig)).isNotSameAs(a).isNotSameAs(b).isNotSameAs(c);
    }

    @Test
    void clearClosesPoolAndDropsReferences() throws Exception {
        PooledTag.CREATED.set(0);
        TagPool pool = TagPool.create();
        Class<? extends PooledTag> cls = PooledTag.class;
        String valueSig = sig("value");
        PooledTag a = pool.acquire(cls, valueSig);
        PooledTag b = pool.acquire(cls, valueSig);
        pool.recycle(cls, valueSig, a);
        pool.recycle(cls, valueSig, b);
        assertThat(pool.stats().pooled()).isEqualTo(2);
        assertThat(pool.clear()).isEqualTo(2);
        assertThat(pool.stats().pooled()).isZero();
        assertThat(pool.stats().keys()).isZero();
        assertThat(pool.stats().closed()).isTrue();
        assertThat(pool.stats().cleared()).isEqualTo(2);

        // 关闭后：取用新建；归还直接丢弃（不再缓存）
        PooledTag after = pool.acquire(cls, valueSig);
        assertThat(after).isNotSameAs(a).isNotSameAs(b);
        pool.recycle(cls, valueSig, after);
        assertThat(pool.stats().pooled()).isZero();
        assertThat(pool.stats().discarded()).isEqualTo(1);
    }

    @Test
    void discardAndDisabledPoolNeverReuse() throws Exception {
        PooledTag.CREATED.set(0);
        TagPool disabled = TagPool.disabled();
        assertThat(disabled.enabled()).isFalse();
        Class<? extends PooledTag> cls = PooledTag.class;
        String valueSig = sig("value");
        PooledTag first = disabled.acquire(cls, valueSig);
        disabled.recycle(cls, valueSig, first);
        PooledTag second = disabled.acquire(cls, valueSig);
        assertThat(second).isNotSameAs(first);
        assertThat(disabled.stats().allocated()).isEqualTo(2);
        assertThat(disabled.stats().reused()).isZero();
        assertThat(disabled.stats().pooled()).isZero();
        assertThat(disabled.stats().discarded()).isEqualTo(1);

        TagPool pool = TagPool.create();
        PooledTag t = pool.acquire(cls, valueSig);
        pool.discard();
        assertThat(pool.stats().discarded()).isEqualTo(1);
        assertThat(pool.stats().pooled()).isZero();
        assertThat(t).isNotNull();
    }
}
