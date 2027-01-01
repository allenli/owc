package com.openweb.owc.core.event;

/**
 * 进程内事件：topic 为订阅键，timestamp 为产生时刻，source 为发布方（可为 null）。
 */
public interface Event {

    String topic();

    long timestamp();

    Object source();
}
