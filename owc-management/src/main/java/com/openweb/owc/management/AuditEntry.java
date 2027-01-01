package com.openweb.owc.management;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 管理操作审计条目（JSON 行落盘）。
 */
public record AuditEntry(String ts, String actor, String roles, String remote, String method,
                         String path, String action, int status, long durationMs, String detail) {

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("ts", ts);
        map.put("actor", actor);
        map.put("roles", roles);
        map.put("remote", remote);
        map.put("method", method);
        map.put("path", path);
        map.put("action", action);
        map.put("status", status);
        map.put("durationMs", durationMs);
        map.put("detail", detail == null ? "" : detail);
        return map;
    }

    @SuppressWarnings("unchecked")
    public static AuditEntry fromMap(Map<String, Object> map) {
        return new AuditEntry(
                str(map.get("ts")),
                str(map.get("actor")),
                str(map.get("roles")),
                str(map.get("remote")),
                str(map.get("method")),
                str(map.get("path")),
                str(map.get("action")),
                map.get("status") instanceof Number n ? n.intValue() : 0,
                map.get("durationMs") instanceof Number n ? n.longValue() : 0L,
                str(map.get("detail")));
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
