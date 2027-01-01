package com.openweb.owc.connector;

import com.openweb.owc.network.Channel;

/**
 * 连接视图（连接器内部连接对象的对外只读接口）。
 */
public interface Connection {

    long id();

    Channel channel();

    ConnectionState state();

    long lastActivityMs();

    int requestCount();

    boolean isKeepAlive();
}
