package com.openweb.owc.cli;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简命令行解析：位置参数 + {@code --name value} / {@code --name=value} / 布尔 flag。
 */
final class CliOptions {

    private final List<String> positionals;
    private final Map<String, String> options;

    private CliOptions(List<String> positionals, Map<String, String> options) {
        this.positionals = positionals;
        this.options = options;
    }

    static CliOptions parse(String[] args) {
        List<String> positionals = new ArrayList<>();
        Map<String, String> options = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg.startsWith("--")) {
                String body = arg.substring(2);
                int eq = body.indexOf('=');
                if (eq > 0) {
                    options.put(body.substring(0, eq), body.substring(eq + 1));
                } else if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                    options.put(body, args[++i]);
                } else {
                    options.put(body, "true");
                }
            } else {
                positionals.add(arg);
            }
        }
        return new CliOptions(positionals, options);
    }

    List<String> positionals() {
        return positionals;
    }

    String option(String name) {
        return options.get(name);
    }

    String option(String name, String def) {
        return options.getOrDefault(name, def);
    }

    boolean hasFlag(String name) {
        String v = options.get(name);
        return v != null && !"false".equalsIgnoreCase(v);
    }

    boolean has(String name) {
        return options.containsKey(name);
    }

    /** 已出现的选项名（不含前导 --）；用于子命令校验未知/非法参数。 */
    java.util.Set<String> optionNames() {
        return java.util.Collections.unmodifiableSet(options.keySet());
    }
}
