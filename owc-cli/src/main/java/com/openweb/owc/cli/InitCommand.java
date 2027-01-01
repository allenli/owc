package com.openweb.owc.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * {@code owc init <app>}：生成一个最小可运行的 Maven WAR 工程（P6 应用脚手架）。
 *
 * <pre>
 * owc init &lt;app&gt; [--dir DIR] [--group-id ID] [--artifact-id ID] [--package PKG]
 *         [--version VER] [--no-webxml]
 * </pre>
 *
 * <p>生成标准 Maven 目录结构：{@code pom.xml}（Java 21、Servlet 6.0 API provided、WAR 打包、{@code finalName}
 * = artifactId）、{@code HelloServlet}（{@code @WebServlet("/hello")}）、{@code web.xml}（Servlet 6.0 描述符，
 * 可用 {@code --no-webxml} 省略；注释/@WebServlet 仍生效）、{@code index.html}、{@code README.md}、
 * {@code .gitignore}。生成后可直接 {@code mvn package} 得到 {@code target/<artifactId>.war}。</p>
 *
 * <p>安全/防误覆盖：目标目录必须不存在或为空目录；非空目录/已存在文件一律拒绝（退出码 2），绝不覆盖既有内容。
 * 默认目标为调用方当前目录下的 {@code <app>}/（由启动脚本通过 {@code -Dowc.cwd} 传入调用方 cwd；直接运行
 * {@code CliMain} 时回退 {@code user.dir}）；{@code --dir} 相对路径按调用方 cwd 解析。</p>
 *
 * <p>退出码：0 成功；1 写入/IO 失败；2 用法错误或目标目录不可用。</p>
 */
final class InitCommand {

    static final int EXIT_OK = 0;
    static final int EXIT_ERROR = 1;
    static final int EXIT_USAGE = 2;

    private static final Set<String> KNOWN_OPTIONS = Set.of(
            "dir", "group-id", "artifact-id", "package", "version", "no-webxml", "help");

    /** 应用名（同时作为默认目录名与 artifactId）：以字母开头，只含字母/数字/_/-，最长 64。 */
    private static final Pattern APP_RE = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,63}");
    /** Maven 版本：保守白名单，避免生成非法/注入的 pom。 */
    private static final Pattern VERSION_RE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.+-]{0,63}");
    /** 默认 package/groupId：小写 Java 包名（点分标识符）。 */
    private static final Pattern PACKAGE_RE = Pattern.compile("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)*");

    private static final Set<String> JAVA_KEYWORDS = Set.of(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const",
            "continue", "default", "do", "double", "else", "enum", "extends", "final", "finally", "float",
            "for", "goto", "if", "implements", "import", "instanceof", "int", "interface", "long", "native",
            "new", "package", "private", "protected", "public", "return", "short", "static", "strictfp",
            "super", "switch", "synchronized", "this", "throw", "throws", "transient", "try", "void",
            "volatile", "while", "true", "false", "null", "var", "record", "sealed", "permits", "yield");

    private InitCommand() {
    }

    static int run(List<String> rest, CliOptions options, PrintStream out, PrintStream err) {
        if (options.hasFlag("help")) {
            usage(out);
            return EXIT_OK;
        }
        for (String name : options.optionNames()) {
            if (!KNOWN_OPTIONS.contains(name)) {
                return usageError(err, "unknown option '--" + name + "'");
            }
        }
        for (String name : List.of("dir", "group-id", "artifact-id", "package", "version")) {
            if (options.has(name)) {
                String v = options.option(name);
                if (v == null || v.isBlank() || "true".equals(v)) {
                    return usageError(err, "--" + name + " requires a value");
                }
            }
        }
        if (rest.isEmpty()) {
            return usageError(err, "init requires <app>");
        }
        if (rest.size() > 1) {
            return usageError(err, "init accepts a single <app> name (got " + rest.size() + " arguments)");
        }
        String app = rest.get(0);
        if (!APP_RE.matcher(app).matches()) {
            return usageError(err, "invalid app name '" + app + "' (must match [A-Za-z][A-Za-z0-9_-]{0,63})");
        }

        String groupId = options.option("group-id", "com.example");
        if (!validPackage(groupId)) {
            return usageError(err, "--group-id must be a lower-case Java package (e.g. com.example): '" + groupId + "'");
        }
        String artifactId = options.option("artifact-id", app);
        if (!APP_RE.matcher(artifactId).matches()) {
            return usageError(err, "invalid --artifact-id '" + artifactId
                    + "' (must match [A-Za-z][A-Za-z0-9_-]{0,63})");
        }
        String version = options.option("version", "1.0.0-SNAPSHOT");
        if (!VERSION_RE.matcher(version).matches()) {
            return usageError(err, "invalid --version '" + version
                    + "' (letters/digits/._+- allowed, 1..64 chars)");
        }
        String pkg;
        if (options.has("package")) {
            pkg = options.option("package");
            if (!validPackage(pkg)) {
                return usageError(err, "--package must be a lower-case Java package (e.g. com.example.demo): '"
                        + pkg + "'");
            }
        } else {
            pkg = derivePackage(groupId, artifactId);
        }

        Path cwd;
        try {
            cwd = callerDir();
        } catch (InvalidPathException e) {
            return usageError(err, "cannot resolve caller working directory: " + e.getMessage());
        }
        Path target;
        try {
            if (options.has("dir")) {
                Path dirArg = Path.of(options.option("dir"));
                target = (dirArg.isAbsolute() ? dirArg : cwd.resolve(dirArg)).toAbsolutePath().normalize();
            } else {
                target = cwd.resolve(app).toAbsolutePath().normalize();
            }
        } catch (InvalidPathException e) {
            return usageError(err, "invalid --dir path: " + e.getMessage());
        }
        if (target.getParent() == null) {
            return usageError(err, "refusing to use filesystem root as target: " + target);
        }

        boolean targetExisted;
        try {
            targetExisted = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
            if (targetExisted) {
                if (!Files.isDirectory(target)) {
                    return usageError(err, "target exists and is not a directory: " + target);
                }
                if (!isEmptyDirectory(target)) {
                    return usageError(err, "target directory is not empty (refusing to overwrite): " + target);
                }
            }
        } catch (IOException e) {
            err.println("owc: cannot inspect target " + target + ": " + e.getMessage());
            return EXIT_ERROR;
        }

        boolean withWebXml = !options.hasFlag("no-webxml");
        List<String[]> files = generatedFiles(app, groupId, artifactId, version, pkg, withWebXml);
        try {
            Files.createDirectories(target);
            for (String[] file : files) {
                Path p = target.resolve(file[0]).normalize();
                if (!p.startsWith(target)) {
                    throw new IOException("generated path escapes target: " + file[0]);
                }
                Files.createDirectories(p.getParent());
                Files.writeString(p, file[1], StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            err.println("owc: cannot create project in " + target + ": " + e.getMessage());
            if (!targetExisted) {
                deleteRecursively(target);
            }
            return EXIT_ERROR;
        }

        out.println("Created OWC web app '" + app + "' at " + target);
        for (String[] file : files) {
            out.println("  " + file[0]);
        }
        out.println();
        out.println("Next steps:");
        out.println("  cd \"" + target + "\"");
        out.println("  mvn package");
        out.println("  cp target/" + artifactId + ".war \"$OWC_HOME/apps/\"");
        out.println("  # then open http://127.0.0.1:8080/" + artifactId + "/hello (or deploy via bin/owc-cli deploy)");
        out.println("Build requires JDK 21 + Maven 3.9+; the generated app targets Jakarta Servlet 6.0.");
        return EXIT_OK;
    }

    private static Path callerDir() {
        String cwd = System.getProperty("owc.cwd");
        if (cwd == null || cwd.isBlank()) {
            cwd = System.getProperty("user.dir", ".");
        }
        return Path.of(cwd).toAbsolutePath().normalize();
    }

    private static boolean isEmptyDirectory(Path dir) throws IOException {
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.findAny().isEmpty();
        }
    }

    private static boolean validPackage(String value) {
        if (value == null || !PACKAGE_RE.matcher(value).matches()) {
            return false;
        }
        for (String segment : value.split("\\.")) {
            if (JAVA_KEYWORDS.contains(segment)) {
                return false;
            }
        }
        return true;
    }

    /** 把 artifactId 归一为合法 Java 包段：小写、去掉 - 等非标识符字符；关键字追加 app。 */
    private static String derivePackage(String groupId, String artifactId) {
        String segment = artifactId.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "");
        if (segment.isEmpty() || !Character.isLetter(segment.charAt(0))) {
            segment = "app" + segment;
        }
        if (JAVA_KEYWORDS.contains(segment)) {
            segment = segment + "app";
        }
        return groupId + "." + segment;
    }

    private static List<String[]> generatedFiles(String app, String groupId, String artifactId, String version,
            String pkg, boolean withWebXml) {
        List<String[]> files = new ArrayList<>();
        files.add(new String[] {"pom.xml", pom(app, groupId, artifactId, version)});
        files.add(new String[] {"src/main/java/" + pkg.replace('.', '/') + "/HelloServlet.java",
                hello(app, pkg)});
        if (withWebXml) {
            files.add(new String[] {"src/main/webapp/WEB-INF/web.xml", webXml(app)});
        }
        files.add(new String[] {"src/main/webapp/index.html", index(app, artifactId)});
        files.add(new String[] {".gitignore", "target/\n"});
        files.add(new String[] {"README.md", readme(app, groupId, artifactId, version, pkg, withWebXml)});
        return files;
    }

    private static String pom(String app, String groupId, String artifactId, String version) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>%s</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
                  <packaging>war</packaging>
                  <name>%s</name>
                  <properties>
                    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                    <maven.compiler.release>21</maven.compiler.release>
                  </properties>
                  <dependencies>
                    <dependency>
                      <groupId>jakarta.servlet</groupId>
                      <artifactId>jakarta.servlet-api</artifactId>
                      <version>6.0.0</version>
                      <scope>provided</scope>
                    </dependency>
                  </dependencies>
                  <build>
                    <finalName>${project.artifactId}</finalName>
                    <plugins>
                      <plugin>
                        <groupId>org.apache.maven.plugins</groupId>
                        <artifactId>maven-compiler-plugin</artifactId>
                        <version>3.13.0</version>
                        <configuration>
                          <release>21</release>
                          <parameters>true</parameters>
                        </configuration>
                      </plugin>
                      <plugin>
                        <groupId>org.apache.maven.plugins</groupId>
                        <artifactId>maven-war-plugin</artifactId>
                        <version>3.4.0</version>
                        <configuration>
                          <failOnMissingWebXml>false</failOnMissingWebXml>
                        </configuration>
                      </plugin>
                    </plugins>
                  </build>
                </project>
                """.formatted(groupId, artifactId, version, app);
    }

    private static String hello(String app, String pkg) {
        return """
                package %s;

                import java.io.IOException;
                import java.io.PrintWriter;

                import jakarta.servlet.ServletException;
                import jakarta.servlet.annotation.WebServlet;
                import jakarta.servlet.http.HttpServlet;
                import jakarta.servlet.http.HttpServletRequest;
                import jakarta.servlet.http.HttpServletResponse;

                /**
                 * Minimal Servlet 6.0 endpoint generated by {@code owc init %s}.
                 */
                @WebServlet("/hello")
                public class HelloServlet extends HttpServlet {

                    private static final long serialVersionUID = 1L;

                    @Override
                    protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                            throws ServletException, IOException {
                        resp.setContentType("text/html;charset=UTF-8");
                        try (PrintWriter out = resp.getWriter()) {
                            out.println("<!doctype html>");
                            out.println("<html lang=\\"en\\">");
                            out.println("<head><meta charset=\\"UTF-8\\"><title>Hello from %s</title></head>");
                            out.println("<body>");
                            out.println("<h1>Hello from %s</h1>");
                            out.println("<p>Generated by <code>owc init</code>. Server: "
                                    + getServletContext().getServerInfo() + "</p>");
                            out.println("<p><a href=\\"./\\">Home</a></p>");
                            out.println("</body></html>");
                        }
                    }
                }
                """.formatted(pkg, app, app, app);
    }

    private static String webXml(String app) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="https://jakarta.ee/xml/ns/jakartaee https://jakarta.ee/xml/ns/jakartaee/web-app_6_0.xsd"
                         version="6.0">
                  <display-name>%s</display-name>
                  <welcome-file-list>
                    <welcome-file>index.html</welcome-file>
                  </welcome-file-list>
                </web-app>
                """.formatted(app);
    }

    private static String index(String app, String artifactId) {
        return """
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8">
                  <title>%s</title>
                </head>
                <body>
                  <h1>%s</h1>
                  <p>Minimal web application generated by <code>owc init</code> for OpenWeb Container (OWC).</p>
                  <ul>
                    <li><a href="hello">HelloServlet</a> (<code>/%s/hello</code>)</li>
                  </ul>
                </body>
                </html>
                """.formatted(app, app, artifactId);
    }

    private static String readme(String app, String groupId, String artifactId, String version, String pkg,
            boolean withWebXml) {
        String webXmlLayout = withWebXml
                ? "- `src/main/webapp/WEB-INF/web.xml` — Servlet 6.0 descriptor (display name + welcome file).\n"
                : "";
        String webXmlNote = withWebXml
                ? ""
                : "\n- No `web.xml` is generated (`--no-webxml`); `@WebServlet(\"/hello\")` registers the endpoint.\n";
        return """
                # %s

                Minimal Servlet 6.0 web application generated by `owc init %s` for OpenWeb Container (OWC).

                - Maven coordinates: `%s:%s:%s`
                - Java package: `%s`
                - Target runtime: OWC 0.9.x (Jakarta Servlet 6.0, Java 21)

                ## Build

                Requirements: JDK 21+ and Maven 3.9+.

                ```sh
                mvn package
                ```

                The build produces `target/%s.war`.

                ## Deploy to OWC

                Copy the WAR into your OWC `apps/` directory (auto-deployed; the context path is the WAR file name):

                ```sh
                cp target/%s.war "$OWC_HOME/apps/"
                ```

                Or deploy it through the management CLI:

                ```sh
                bin/owc-cli deploy "<absolute-path>/target/%s.war" --token <token>
                ```

                Then open <http://127.0.0.1:8080/%s/> or <http://127.0.0.1:8080/%s/hello>.

                ## Project layout

                - `pom.xml` — WAR packaging, Java 21, Servlet 6.0 API (`provided`), `finalName = artifactId`.
                - `src/main/java/%s/HelloServlet.java` — `@WebServlet("/hello")` example endpoint.
                %s- `src/main/webapp/index.html` — welcome page.
                - `README.md` — this file.

                ## Notes
%s
                - OWC supports Jakarta EE 10 APIs (`jakarta.*`); do not switch to the legacy `javax.servlet` namespace.
                - Add servlets, filters, listeners, JSPs or static assets under `src/main/webapp` and `src/main/java`.
                - Use `owc init --help` to see the generator options (`--dir`, `--group-id`, `--artifact-id`, `--package`, `--version`, `--no-webxml`).
                """.formatted(app, app, groupId, artifactId, version, pkg, artifactId, artifactId, artifactId, artifactId,
                artifactId, webXmlLayout, webXmlNote, pkg.replace('.', '/'));
    }

    private static void deleteRecursively(Path root) {
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best-effort cleanup after a failed scaffold
                }
            });
        } catch (IOException ignored) {
            // best-effort cleanup after a failed scaffold
        }
    }

    private static int usageError(PrintStream err, String message) {
        err.println("owc: " + message);
        err.println("Usage: owc init <app> [--dir DIR] [--group-id ID] [--artifact-id ID] [--package PKG]"
                + " [--version VER] [--no-webxml]");
        return EXIT_USAGE;
    }

    private static void usage(PrintStream out) {
        out.println("""
                Usage: owc init <app> [options]

                Scaffold a minimal Maven WAR project (Java 21, Jakarta Servlet 6.0) for OpenWeb Container (OWC).

                Arguments:
                  <app>                 Application name / default directory (letters/digits/_/-; max 64)

                Options:
                  --dir DIR             Target project directory (default: ./<app>; must be missing or empty)
                  --group-id ID         Maven groupId and default Java package prefix (default: com.example)
                  --artifact-id ID      Maven artifactId / WAR name / default context path (default: <app>)
                  --package PKG         Java package (default: <group-id>.<app>; lower-case dotted identifiers)
                  --version VER         Maven version (default: 1.0.0-SNAPSHOT)
                  --no-webxml           Omit src/main/webapp/WEB-INF/web.xml (@WebServlet annotation still applies)
                  --help                Show this help

                Generated files: pom.xml, src/main/java/<package>/HelloServlet.java,
                  src/main/webapp/WEB-INF/web.xml (unless --no-webxml), src/main/webapp/index.html, README.md, .gitignore
                Refuses to write into a non-empty directory. Exit codes: 0 ok; 1 write failure; 2 usage error.
                """ + System.lineSeparator() + "Next: cd <dir> && mvn package; deploy target/<artifactId>.war to $OWC_HOME/apps/.");
    }
}
