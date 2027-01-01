package com.openweb.owc.container;

import com.openweb.owc.core.lifecycle.Lifecycle;

/**
 * 容器：Engine → Host → Context → Wrapper 四级组件统一接口。
 */
public interface Container extends Lifecycle {

    String name();

    Container parent();

    void setParent(Container parent);

    Container[] children();

    void addChild(Container child) throws ContainerException;

    void removeChild(Container child);

    Pipeline pipeline();

    /** 周期任务（由 Scheduler 驱动，链式下发给子容器）。 */
    void backgroundProcess();
}
