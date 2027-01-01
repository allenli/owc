package com.openweb.owc.container;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 默认 Engine 实现。
 */
public final class StandardEngine extends ContainerBase implements Engine {

    private final Mapper mapper;
    private final Map<String, Host> hosts = new LinkedHashMap<>();
    private volatile String defaultHostName;

    public StandardEngine(String name, Mapper mapper) {
        super(name);
        this.mapper = mapper;
        pipeline().setBasic(new StandardEngineValve(this));
    }

    public Mapper mapper() {
        return mapper;
    }

    @Override
    public Host addHost(String hostName) {
        StandardHost host = new StandardHost(hostName, this, mapper);
        hosts.put(lower(hostName), host);
        mapper.addHost(hostName, host);
        if (defaultHostName == null) {
            defaultHostName = hostName;
        }
        try {
            addChild(host);
        } catch (ContainerException e) {
            throw new IllegalStateException(e);
        }
        return host;
    }

    @Override
    public void setDefaultHost(String hostName) {
        this.defaultHostName = hostName;
        mapper.setDefaultHost(hostName);
    }

    @Override
    public Host defaultHost() {
        Host host = hosts.get(lower(defaultHostName));
        if (host == null && !hosts.isEmpty()) {
            host = hosts.values().iterator().next();
        }
        return host;
    }

    @Override
    public Host findHost(String hostName) {
        return hostName == null ? null : hosts.get(lower(hostName));
    }

    public Host[] hosts() {
        return hosts.values().toArray(new Host[0]);
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }
}
