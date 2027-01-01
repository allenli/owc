package com.openweb.owc.cli;

import java.io.PrintStream;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.openweb.owc.core.Version;

/**
 * OWC 命令行入口（owc-cli）：status/health/apps/deploy/reload/undeploy/shutdown/check/version/init/help。
 *
 * <p>通过 JDK HttpClient 访问管理面 REST API（默认 http://127.0.0.1:9080，--url / OWC_MGMT_URL 覆盖；
 * token 经 --token / OWC_TOKEN 提供）。{@code owc check} 为本地命令（不访问管理 API）。</p>
 *
 * <p>退出码：0 成功；1 命令失败（HTTP 非 2xx / IO 错误）；2 用法错误；3 check 存在 ERROR 级阻断项。</p>
 */
public final class CliMain {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String DEFAULT_URL = "http://127.0.0.1:9080";

    private CliMain() {
    }

    public static void main(String[] args) {
        int code = run(args, System.out, System.err);
        if (code != 0) {
            System.exit(code);
        }
    }

    /** 可测试入口：返回退出码，输出写入给定流。 */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        CliOptions options = CliOptions.parse(args);
        List<String> positional = options.positionals();
        String command;
        if (!positional.isEmpty()) {
            command = positional.get(0);
        } else if (options.hasFlag("version")) {
            command = "version";
        } else if (options.hasFlag("help")) {
            command = "help";
        } else {
            printUsage(err);
            return 2;
        }
        List<String> rest = positional.isEmpty() ? List.of() : positional.subList(1, positional.size());
        try {
            return switch (command) {
                case "version" -> {
                    out.println(Version.serverInfo());
                    yield 0;
                }
                case "help" -> {
                    printUsage(out);
                    yield 0;
                }
                case "check" -> SecurityCheckCommand.run(options, out, err);
                case "health" -> health(options, out, err);
                case "status" -> status(options, out, err);
                case "apps" -> apps(options, out, err);
                case "deploy" -> deploy(rest, options, out, err);
                case "reload" -> appAction("reload", rest, options, out, err);
                case "undeploy" -> appAction("undeploy", rest, options, out, err);
                case "shutdown" -> shutdown(options, out, err);
                case "user-add" -> UserAddCommand.run(options, out, err);
                case "init" -> InitCommand.run(rest, options, out, err);
                case "waf" -> waf(rest, options, out, err);
                case "jspc" -> JspcCommand.run(rest, options, out, err);
                default -> {
                    err.println("owc: unknown command '" + command + "'");
                    printUsage(err);
                    yield 2;
                }
            };
        } catch (UsageException e) {
            err.println("owc: " + e.getMessage());
            return 2;
        } catch (Exception e) {
            err.println("owc: " + e.getMessage());
            return 1;
        }
    }

    // ------------------------------------------------------------------
    // 命令实现
    // ------------------------------------------------------------------

    private static int health(CliOptions options, PrintStream out, PrintStream err) throws Exception {
        ManagementClient client = client(options);
        return printResult(out, err, client.get("/api/v1/health"));
    }

    private static int status(CliOptions options, PrintStream out, PrintStream err) throws Exception {
        ManagementClient client = authenticatedClient(options);
        return printResult(out, err, client.get("/api/v1/status"));
    }

    private static int apps(CliOptions options, PrintStream out, PrintStream err) throws Exception {
        ManagementClient client = authenticatedClient(options);
        return printResult(out, err, client.get("/api/v1/applications"));
    }

    private static int deploy(List<String> rest, CliOptions options, PrintStream out, PrintStream err)
            throws Exception {
        if (rest.isEmpty()) {
            throw new UsageException("deploy requires <path-to-war-or-directory>");
        }
        ManagementClient client = authenticatedClient(options);
        String json = MAPPER.writeValueAsString(Map.of("path", rest.get(0)));
        return printResult(out, err, client.post("/api/v1/applications", json));
    }

    private static int appAction(String action, List<String> rest, CliOptions options,
                                 PrintStream out, PrintStream err) throws Exception {
        if (rest.isEmpty()) {
            throw new UsageException(action + " requires <contextPath> (e.g. /my-app)");
        }
        String contextPath = rest.get(0);
        ManagementClient client = authenticatedClient(options);
        String json = MAPPER.writeValueAsString(Map.of("contextPath", contextPath));
        return printResult(out, err, client.post("/api/v1/applications/" + action, json));
    }

    /** WAF 控制面（Phase 10 P1）：status/rules/enable/disable/mode/reload/reset（经管理 API）。 */
    private static int waf(List<String> rest, CliOptions options, PrintStream out, PrintStream err)
            throws Exception {
        if (rest.isEmpty()) {
            throw new UsageException("waf requires a subcommand: status|rules|enable|disable|mode|reload|reset");
        }
        String sub = rest.get(0);
        ManagementClient client = authenticatedClient(options);
        switch (sub) {
            case "status":
                return printResult(out, err, client.get("/api/v1/waf/status"));
            case "rules": {
                String q = options.hasFlag("detail") || rest.contains("--detail") ? "?detail=1" : "";
                return printResult(out, err, client.get("/api/v1/waf/rules" + q));
            }
            case "enable":
                return printResult(out, err, client.post("/api/v1/waf/enable", null));
            case "disable":
                return printResult(out, err, client.post("/api/v1/waf/disable", null));
            case "mode": {
                if (rest.size() < 2) {
                    throw new UsageException("waf mode requires one of: off|detect|block");
                }
                String m = rest.get(1).toLowerCase(java.util.Locale.ROOT);
                if (!m.equals("off") && !m.equals("detect") && !m.equals("block")) {
                    throw new UsageException("waf mode requires one of: off|detect|block");
                }
                return printResult(out, err, client.post("/api/v1/waf/mode",
                        MAPPER.writeValueAsString(Map.of("mode", m))));
            }
            case "reload":
                return printResult(out, err, client.post("/api/v1/waf/reload", null));
            case "reset":
                return printResult(out, err, client.post("/api/v1/waf/reset", null));
            case "verify":
                return WafLocalCommand.verify(options, out, err);
            case "test":
                return WafLocalCommand.test(options, out, err);
            case "update": {
                boolean checkOnly = options.hasFlag("check") || rest.contains("--check");
                return printResult(out, err, client.post("/api/v1/waf/update",
                        MAPPER.writeValueAsString(Map.of("check", checkOnly))));
            }
            case "rollback": {
                String ver = rest.size() > 1 ? rest.get(1) : null;
                return printResult(out, err, client.post("/api/v1/waf/rollback",
                        ver == null ? "{}" : MAPPER.writeValueAsString(Map.of("version", ver))));
            }
            default:
                throw new UsageException("unknown waf subcommand '" + sub
                        + "' (status|rules|enable|disable|mode|reload|reset|verify|test)");
        }
    }

    private static int shutdown(CliOptions options, PrintStream out, PrintStream err) throws Exception {
        ManagementClient client = authenticatedClient(options);
        return printResult(out, err, client.post("/api/v1/server/shutdown", null));
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static ManagementClient client(CliOptions options) {
        String envUrl = System.getenv("OWC_MGMT_URL");
        String url = options.option("url", envUrl == null || envUrl.isEmpty() ? DEFAULT_URL : envUrl);
        String envToken = System.getenv("OWC_TOKEN");
        String token = options.option("token", envToken == null ? "" : envToken);
        return new ManagementClient(url, token);
    }

    private static ManagementClient authenticatedClient(CliOptions options) {
        ManagementClient client = client(options);
        // token 缺失时仍发出请求（服务端返回 401）；这里只做提示性检查，不拦截 --token 为空
        return client;
    }

    private static int printResult(PrintStream out, PrintStream err, ManagementClient.ApiResponse response) {
        if (response.ok()) {
            out.println(pretty(response.body()));
            return 0;
        }
        err.println("owc: server returned HTTP " + response.status() + ": " + response.body());
        return response.status() == 401 || response.status() == 403 ? 2 : 1;
    }

    private static String pretty(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        try {
            Object json = MAPPER.readValue(body, Object.class);
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(json);
        } catch (Exception e) {
            return body;
        }
    }

    private static void printUsage(PrintStream out) {
        out.println("""
                OpenWeb Container CLI (owc)
                Usage: owc <command> [arguments] [options]

                Commands:
                  version                                    Show version
                  check [--config FILE] [--baseDir DIR]      Run security checklist (owc check)
                  health [--url URL]                         Show health (public endpoint)
                  status [--url URL] [--token TOKEN]         Show server status
                  apps                                       List deployed applications
                  deploy <path-to-war-or-directory>          Deploy an application
                  reload <contextPath>                       Reload an application
                  undeploy <contextPath>                     Undeploy an application
                  shutdown                                   Gracefully stop the server (admin)
                  user-add --name U [--roles admin]          Create a management user; prints a one-time token
                  init <app> [--dir DIR] [--group-id ID]     Scaffold a Maven WAR project (Servlet 6.0, Java 21)
                      [--artifact-id ID] [--package PKG] [--version VER] [--no-webxml]
                                                             Generates pom.xml/HelloServlet/web.xml/index.html/README.md
                                                             in ./<app> (or --dir); refuses non-empty target
                  waf status|rules [--detail]                Show WAF status / rule summary
                  waf enable|disable|mode off|detect|block  Toggle WAF at runtime (persisted state.json)
                  waf reload                                 Reload WAF rules/exclusions (keep old on failure)
                  waf reset                                  Clear runtime state override (back to server.json)
                  waf verify [--rulesDir DIR] [--ruleset NAME]  Offline: load/compile ruleset; print rules/included/
                                                               skipped/errors (exit 1 on rule parse/compile errors)
                  waf test --path /x [--method GET]          Offline: replay one request against current ruleset
                      [--query 'a=b'] [--body 'a=b'] [--header 'K: V'] [--ua UA] [--cookie 'k=v']
                      [--content-type CT] [--file request.txt] [--rulesDir DIR] [--ruleset NAME]
                      [--fail-on-block] [--fail-on-match]    Print matches/action/score; exit 3 if fail flag hit
                  jspc --webapp DIR [--out DIR] [--validate-only] Offline: precompile/validate JSP sources
                      [--classpath LIST] [--include GLOBS] [--webxml FILE] [--no-taglib]
                      [--el-ignored] [--scripting-invalid] [--trim-directive-whitespaces] [--is-xml]
                                                             Write classes+manifest (default <webapp>/WEB-INF/classes);
                                                             errors print as file:line with JSP line numbers
                  help                                       Show this help

                Options:
                  --url URL       Management API base URL (default http://127.0.0.1:9080 or OWC_MGMT_URL)
                  --token TOKEN   Bearer token (or OWC_TOKEN)
                  --config FILE   Config file for 'check' (default baseDir/conf/server.json)
                  --baseDir DIR   Base directory for 'check' / 'user-add' (default current directory)
                  --dir DIR       Target directory for 'init' (relative to invocation cwd; default ./<app>)
                  --file FILE     users file for 'user-add' (default <baseDir>/conf/mgmt-users)

                  Exit codes: 0 ok; 1 command failed; 2 usage/auth error;
                              3 'check' blocking issues / 'waf test --fail-on-block|--fail-on-match' hit.""");

        if (out == null) {
            return;
        }
    }

    private static final class UsageException extends RuntimeException {
        UsageException(String message) {
            super(message);
        }
    }
}
