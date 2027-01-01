package com.openweb.owc.bootstrap;

import com.openweb.owc.core.event.BaseEvent;

/**
 * 服务器生命周期事件（经 owc-core EventBus 发布，主题见 {@link OwcServer}）。
 */
public final class ServerEvent extends BaseEvent {

    public ServerEvent(String topic, Object source) {
        super(topic, source);
    }
}
