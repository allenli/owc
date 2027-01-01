package com.openweb.owc.monitor;

/**
 * 单调递增计数器（线程安全）。
 */
public interface Counter {

    /** 加 1。 */
    void increment();

    /** 加指定值（负数忽略）。 */
    void add(long delta);

    /** 当前值。 */
    long get();
}
