package com.openweb.owc.core.resource;

import java.io.IOException;
import java.io.InputStream;

/**
 * 资源抽象：文件/目录/Jar 条目统一视图（供 classloader/container 使用）。
 */
public interface Resource {

    String name();

    boolean exists();

    boolean isDirectory();

    long lastModified();

    long length();

    InputStream openStream() throws IOException;
}
