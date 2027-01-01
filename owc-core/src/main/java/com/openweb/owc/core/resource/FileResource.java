package com.openweb.owc.core.resource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * {@link Resource} 的文件系统实现。
 */
public final class FileResource implements Resource {

    private final Path file;

    public FileResource(Path file) {
        this.file = file;
    }

    public Path file() {
        return file;
    }

    @Override
    public String name() {
        return file.getFileName() == null ? file.toString() : file.getFileName().toString();
    }

    @Override
    public boolean exists() {
        return Files.exists(file);
    }

    @Override
    public boolean isDirectory() {
        return Files.isDirectory(file);
    }

    @Override
    public long lastModified() {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    @Override
    public long length() {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return 0L;
        }
    }

    @Override
    public InputStream openStream() throws IOException {
        return Files.newInputStream(file);
    }

    @Override
    public String toString() {
        return "FileResource[" + file + ']';
    }
}
