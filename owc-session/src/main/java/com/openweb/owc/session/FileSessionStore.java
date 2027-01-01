package com.openweb.owc.session;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 文件会话存储：每个会话一个文件（{@code <dir>/<id>.session}，Java 序列化 + 原子替换写）。
 *
 * <p>安全：id 严格校验（仅 base64url 字符集，防路径穿越）；损坏文件跳过并告警。</p>
 */
public final class FileSessionStore implements SessionStore {

    private static final Logger LOG = LoggerFactory.getLogger(FileSessionStore.class);
    private static final String SUFFIX = ".session";
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");

    private final Path directory;

    public FileSessionStore(Path directory) {
        this.directory = directory;
    }

    public Path directory() {
        return directory;
    }

    private Path fileFor(String id) {
        if (id == null || !SAFE_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("Illegal session id for store: " + id);
        }
        return directory.resolve(id + SUFFIX);
    }

    @Override
    public void save(SessionData data) throws IOException {
        if (data == null || data.id() == null) {
            throw new IllegalArgumentException("SessionData and id must not be null");
        }
        Files.createDirectories(directory);
        Path target = fileFor(data.id());
        // 2026-12-26 R6 审查 M1：每个写入者使用唯一临时文件（同一 id 并发 save 不再互相 TRUNCATE/覆盖），
        // 序列化完整后原子替换目标文件；失败时清理临时文件。
        Path temp = Files.createTempFile(directory, data.id() + ".", ".tmp");
        boolean moved = false;
        try {
            try (ObjectOutputStream out = new ObjectOutputStream(Files.newOutputStream(temp,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE))) {
                out.writeObject(data);
                out.flush();
            }
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // best effort cleanup
                }
            }
        }
    }

    @Override
    public SessionData load(String id) throws IOException {
        Path file = fileFor(id);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        return readFile(file);
    }

    @Override
    public List<SessionData> loadAll() throws IOException {
        List<SessionData> result = new ArrayList<>();
        if (!Files.isDirectory(directory)) {
            return result;
        }
        try (Stream<Path> stream = Files.list(directory)) {
            for (Path file : stream.filter(p -> p.getFileName().toString().endsWith(SUFFIX)).sorted().toList()) {
                try {
                    // m6（R6）：文件名必须等于 <合法 id>.session，且与快照内 data.id() 一致
                    // （防非法/重复 id、伪造文件名；不一致文件跳过并告警）。
                    String fileName = file.getFileName().toString();
                    String fileId = fileName.substring(0, fileName.length() - SUFFIX.length());
                    if (!SAFE_ID.matcher(fileId).matches()) {
                        LOG.warn("Skipping session file with illegal name [{}]", fileName);
                        continue;
                    }
                    SessionData data = readFile(file);
                    if (data == null) {
                        continue;
                    }
                    if (!fileId.equals(data.id())) {
                        LOG.warn("Skipping session file [{}]: snapshot id [{}] does not match file name",
                                fileName, data.id());
                        continue;
                    }
                    result.add(data);
                } catch (IOException e) {
                    LOG.warn("Skipping corrupt session file [{}]: {}", file.getFileName(), e.getMessage());
                }
            }
        }
        return result;
    }

    private SessionData readFile(Path file) throws IOException {
        try (ObjectInputStream in = new ObjectInputStream(Files.newInputStream(file))) {
            Object value = in.readObject();
            if (value instanceof SessionData data) {
                return data;
            }
            throw new IOException("Unexpected session file content: " + file.getFileName());
        } catch (ClassNotFoundException | ClassCastException e) {
            throw new IOException("Corrupt session file [" + file.getFileName() + "]: " + e.getMessage(), e);
        }
    }

    @Override
    public void delete(String id) throws IOException {
        Files.deleteIfExists(fileFor(id));
    }

    @Override
    public void clear() throws IOException {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (Stream<Path> stream = Files.list(directory)) {
            for (Path file : stream.filter(p -> {
                String n = p.getFileName().toString();
                return n.endsWith(SUFFIX) || n.endsWith(".tmp");
            }).toList()) {
                Files.deleteIfExists(file);
            }
        }
    }
}
