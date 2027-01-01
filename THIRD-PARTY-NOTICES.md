# Third-Party Notices — OpenWeb Container (OWC)

> Applies to OpenWeb Container 0.9.0 and the source tree at the time of this
> inventory (2027-01-01). This file is an attribution and compliance inventory,
> not a license grant. Third-party components remain under their own licenses;
> OpenWeb Container Project does not relicense them under Apache-2.0.
>
> License identifiers use SPDX expressions where the component is dual-licensed.
> Copyright and license notices embedded in third-party JARs, source files, and
> data files are retained. Before a public release, verify versions against the
> build being shipped and rerun the dependency/license scan.

## 1. Runtime libraries (`lib/` in the distribution)

The distribution's runtime classpath is enumerated in the CycloneDX SBOM
(`sbom/owc-<version>.cdx.json`). The following third-party libraries are
present in `lib/`; their license fields are populated in the SBOM.

| Component | Version | License (SPDX) | Notes |
|---|---|---|---|
| `org.ow2.asm:asm` | 9.7.1 | `BSD-3-Clause` | Bytecode metadata scanning |
| `org.glassfish.expressly:expressly` | 5.0.0 | `EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0` | Jakarta EL 5.0 implementation; used under EPL-2.0 |
| `com.fasterxml.jackson.core:jackson-annotations` | 2.18.13 | `Apache-2.0` | JSON |
| `com.fasterxml.jackson.core:jackson-core` | 2.18.13 | `Apache-2.0` | JSON |
| `com.fasterxml.jackson.core:jackson-databind` | 2.18.13 | `Apache-2.0` | JSON |
| `jakarta.annotation:jakarta.annotation-api` | 2.1.1 | `EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0` | Jakarta API |
| `jakarta.authentication:jakarta.authentication-api` | 3.0.0 | `EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0` | Jakarta API |
| `jakarta.el:jakarta.el-api` | 5.0.1 | `EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0` | Jakarta API |
| `jakarta.servlet:jakarta.servlet-api` | 6.0.0 | `EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0` | Jakarta API |
| `jakarta.servlet.jsp:jakarta.servlet.jsp-api` | 3.1.1 | `EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0` | Jakarta API |
| `jakarta.websocket:jakarta.websocket-api` | 2.1.1 | `EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0` | Jakarta API |
| `jakarta.websocket:jakarta.websocket-client-api` | 2.1.1 | `EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0` | Jakarta API |
| `ch.qos.logback:logback-classic` | 1.5.38 | `EPL-2.0 OR LGPL-2.1-only` | Logging implementation |
| `ch.qos.logback:logback-core` | 1.5.38 | `EPL-2.0 OR LGPL-2.1-only` | Logging implementation |
| `info.picocli:picocli` | 4.7.6 | `Apache-2.0` | CLI parsing |
| `org.slf4j:slf4j-api` | 2.0.13 | `MIT` | Logging facade |

Notes:

- `jackson-core` also embeds third-party license notices for FastDoubleParser and
  Schubfach (see `META-INF/FastDoubleParser-LICENSE`,
  `META-INF/FastDoubleParser-ThirdParty-LICENSE`, and
  `META-INF/Schubfach-LICENSE` inside the JAR).
- The `jakarta.*` API JARs are specification APIs; OWC uses them as external
  compatibility interfaces. Their original license and notice files (`LICENSE.md`
  / `NOTICE.md` in the JARs) are preserved.
- Logback and Expressly include their license/notice information in JAR
  manifests or source headers; consult the upstream projects for the full texts.

## 2. Bundled rule data — OWASP Core Rule Set

| Component | Version | License | Location |
|---|---|---|---|
| OWASP Core Rule Set (CRS) rule configuration and data files | 4.25.2 | `Apache-2.0` | `owc-waf/src/main/resources/com/openweb/owc/waf/rulesets/owc-crs/` |

The CRS license text is preserved at
`owc-waf/src/main/resources/com/openweb/owc/waf/rulesets/owc-crs/LICENSE-OWASP-CRS.txt`
and is included in the `owc-waf` JAR. OWC's WAF engine is original code; the
bundled CRS files are rule content, not a third-party runtime library. OWASP
and OWASP Core Rule Set are trademarks or registered trademarks of the OWASP
Foundation; their use does not imply endorsement.

## 3. Demo WARs (`examples/demos/` and `dist/demo-wars/`)

Demo WARs are built from the `owc-demos` Maven project. They bundle their own
third-party libraries and are not part of the runtime `lib/` classpath. OWC
does not relicense these libraries. Direct dependencies are listed below;
transitive libraries are resolved from each demo's Maven dependency tree and
carry their own upstream licenses.

| Demo | Direct third-party dependencies | License (SPDX) |
|---|---|---|
| `admin-console` | `com.fasterxml.jackson.core:jackson-databind` 2.18.13 | `Apache-2.0` |
| `struts2-demo` | `org.apache.struts:struts2-core` 7.5.1; `org.apache.struts:struts2-json-plugin` 7.5.1 | `Apache-2.0` |
| `springmvc-demo` | `org.springframework:spring-webmvc` 7.0.12; `com.fasterxml.jackson.core:jackson-databind` 2.18.13 | `Apache-2.0` |
| `springboot-demo` | `org.springframework.boot:spring-boot-starter-webmvc` 4.1.4; `spring-boot-starter-tomcat` 4.1.4 (provided, not bundled) | `Apache-2.0` |
| `monitoring-demo` | `net.bull.javamelody:javamelody-core` 2.9.0 | `Apache-2.0` |
| `root-demo`, `servlet-demo`, `jsp-demo`, `waf-demo` | None beyond the Jakarta Servlet API (provided by the container) | — |

Third-party libraries observed in the 2027-01-01 demo WAR builds and their
upstream licenses:

| Library (artifact) | Version(s) observed | License (SPDX) |
|---|---|---|
| Spring Framework (`spring-aop`, `spring-beans`, `spring-context`, `spring-core`, `spring-expression`, `spring-web`, `spring-webmvc`) | 7.0.12 | `Apache-2.0` |
| Spring Boot (`spring-boot`, `spring-boot-autoconfigure`, `spring-boot-http-converter`, `spring-boot-jackson`, `spring-boot-servlet`, `spring-boot-webmvc`, `spring-boot-starter`, `spring-boot-starter-jackson`, `spring-boot-starter-logging`, `spring-boot-starter-webmvc`) | 4.1.4 | `Apache-2.0` |
| Jackson (`jackson-annotations`, `jackson-core`, `jackson-databind`) | 2.18.13 (springmvc-demo, admin-console); 3.1.9 (`tools.jackson.core` core/databind) + annotations 2.21 in Spring Boot demo | `Apache-2.0` |
| Apache Commons Logging (`commons-logging`) | 1.3.5 (springmvc-demo); 1.3.6 (Spring Boot demo) | `Apache-2.0` |
| Jakarta Annotations API (`jakarta.annotation-api`) | 3.0.0 (Spring Boot demo) | `EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0` |
| Apache Struts 2 (`struts2-core`, `struts2-json-plugin`) | 7.5.1 | `Apache-2.0` |
| OGNL | 3.4.17 | `Apache-2.0` |
| FreeMarker | 2.3.35 | `Apache-2.0` |
| Javassist | 3.33.0-GA | `MPL-1.1 OR LGPL-2.1-only OR Apache-2.0` |
| Apache Commons IO | 2.22.0 | `Apache-2.0` |
| Apache Commons Lang | 3.21.0 | `Apache-2.0` |
| Apache Commons Text | 1.15.0 | `Apache-2.0` |
| Apache Commons FileUpload 2 | 2.0.0-M5 | `Apache-2.0` |
| Caffeine | 3.3.1 | `Apache-2.0` |
| Log4j API / Log4j-to-SLF4J | 2.25.6 (Spring Boot demo); 2.26.1 (Struts2 demo, API) | `Apache-2.0` |
| SLF4J API / JUL-to-SLF4J | 2.0.20 (Spring Boot demo) | `MIT` |
| Logback (`logback-classic`, `logback-core`) | 1.5.38 (Spring Boot demo) | `EPL-2.0 OR LGPL-2.1-only` |
| Micrometer (`micrometer-commons`, `micrometer-observation`) | 1.16.10 (springmvc-demo); 1.17.4 (Spring Boot demo) | `Apache-2.0` |
| SnakeYAML | 2.6 (Spring Boot demo) | `Apache-2.0` |
| Error Prone annotations | 2.50.0 | `Apache-2.0` |
| JSpecify | 1.0.1 | `Apache-2.0` |
| WebJars Locator Lite | 1.1.5 | `MIT` |
| JavaMelody (`javamelody-core`) | 2.9.0 | `Apache-2.0` |

Notes:

- `monitoring-demo` is an optional external demonstration of JavaMelody and is
  not part of the default OWC runtime. If it is packaged, its transitive
  dependencies must be reviewed as part of that build.
- `springboot-demo` excludes embedded Tomcat; `spring-boot-starter-tomcat` is
  `provided` and is not bundled in the WAR.
- **2027-01-01 security upgrade**: `springmvc-demo` and `springboot-demo` were
  upgraded from Spring Framework 6.2.19 / Spring Boot 3.5.16 to **Spring
  Framework 7.0.12 / Spring Boot 4.1.4** to remediate three Critical advisories
  (GHSA-cqhh-73qg-8434, GHSA-j9f9-w8pj-32f8, GHSA-pc63-qcmh-9cmg; fixed in
  Spring Framework 7.0.9+). Spring Boot 4 splits the web starter:
  `springboot-demo` uses `spring-boot-starter-webmvc` (not
  `spring-boot-starter-web`). The Spring Framework 7.0.x line no longer ships
  `spring-jcl`; the Spring demos bundle `commons-logging` instead. The Spring
  Boot 4 demo uses Jackson 3 (`tools.jackson.core` 3.1.9) while the Spring MVC
  demo and admin-console keep Jackson 2.18.13.
- The upgraded demos were verified on OWC's Servlet 6.0 runtime for the demo
  endpoints (demo smoke 66/66, WAF 31/31, admin-console 256/256). Spring
  Framework 7.0.12 is compiled against Servlet 6.1 / EE 11 APIs; optional paths such as
  async/functional endpoints, `ScriptTemplateView`, or responses with a charset
  on `ResponseEntity` can require Servlet 6.1 / EE 11 and are outside the verified demo
  scope. Spring 7.1.x / Boot 4.2.x are not used because their
  `CharacterEncodingFilter` calls the Servlet 6.1 / EE 11-only
  `setCharacterEncoding(Charset)` method, which OWC's Servlet 6.0 runtime does
  not provide.
- Demo WAR dependency versions and contents must be verified against the build
  being shipped; the table above is a baseline, not a substitute for the build's
  SBOM and license scan.

## 4. Build and test dependencies (not in runtime distribution)

These tools/fixtures are used only for building, testing, or benchmarking and
are not redistributed in the OWC runtime `lib/` or standard archives unless a
demo/fixture is explicitly packaged.

| Dependency | Scope | License (SPDX) |
|---|---|---|
| JUnit Jupiter | test | `EPL-2.0` |
| AssertJ | test | `Apache-2.0` |
| Awaitility | test | `Apache-2.0` |
| Testcontainers | test (`owc-tests`) | `MIT` |
| JMH (`jmh-core`, `jmh-generator-annprocess`) | benchmark only | `GPL-2.0-only WITH Classpath-exception-2.0` |
| Apache Maven plugins / Maven Enforcer Plugin | build | `Apache-2.0` |
| OWASP Dependency-Check Maven Plugin | build/security scan | `Apache-2.0` |
| Apache Commons Compress | test (Testcontainers transitive, version-pinned) | `Apache-2.0` |
| Apache Tomcat distribution (benchmark fixture) | test fixture only; downloaded separately | `Apache-2.0` |
| JSTL API / implementation (`jakarta.servlet.jsp.jstl-api` 3.0.2, `org.glassfish.web:jakarta.servlet.jsp.jstl` 3.0.1) | test only (`owc-tests`) | `EPL-2.0 OR GPL-2.0-only WITH Classpath-exception-2.0` |

## 5. Container base images

The `docker/Dockerfile` uses:

| Image | Role | Upstream license |
|---|---|---|
| `maven:3.9-eclipse-temurin-21` | build stage | Maven: `Apache-2.0`; Eclipse Temurin: `GPL-2.0-only WITH Classpath-exception-2.0` |
| `eclipse-temurin:21-jre-jammy` | runtime stage | Eclipse Temurin: `GPL-2.0-only WITH Classpath-exception-2.0` |

These images are not redistributed as part of the source tree; users who build
or redistribute images must comply with the upstream image terms and their
base OS package licenses.

## 6. License texts and source availability

- Apache License 2.0: `LICENSE` at the repository root and in each distribution
  package.
- OWASP CRS: `LICENSE-OWASP-CRS.txt` (see section 2).
- Other third-party license texts are available from the upstream projects and
  are retained inside the distributed JARs/WARs where the upstream provides
  them. Source code for third-party components is available from the upstream
  project or its Maven Central artifact.

## 7. Maintenance

When adding, upgrading, or removing a third-party component, update this file,
the SBOM license mapping in `scripts/generate-sbom.py`, and the license registry
in `docs/design/technology-selection.md`. Do not remove upstream license or
notice files. If a license cannot be determined, block the release until it is
resolved with the maintainers or legal review.

---

*Last updated: 2027-01-01. Prepared by OpenWeb Container Project; this inventory
is provided for attribution and compliance convenience and is not legal advice.*
