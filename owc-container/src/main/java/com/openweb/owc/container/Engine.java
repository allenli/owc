package com.openweb.owc.container;

/**
 * 引擎：容器树根，持有虚拟主机集合与默认主机。
 */
public interface Engine extends Container {

    void setDefaultHost(String hostName);

    Host defaultHost();

    Host findHost(String hostName);

    Host addHost(String hostName);
}
