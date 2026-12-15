import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.owasp.dependencycheck.gradle.extension.DependencyCheckExtension
import org.owasp.dependencycheck.gradle.tasks.ConfiguredTask
import org.owasp.dependencycheck.gradle.tasks.Update
import org.w3c.dom.Element

buildscript {
    configurations.classpath {
        resolutionStrategy.activateDependencyLocking()
    }
}

plugins {
    java
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.spotless)
    alias(libs.plugins.owasp.dependency.check)
    alias(libs.plugins.cyclonedx)
}

group = "com.hookrelay"
// Release version (remediation step R8.2, docs/release-process.md): the release workflow passes
// -PappVersion=<tag without the leading v>, and backend/Dockerfile passes its APP_VERSION build
// argument the same way. Every other build keeps the development version, which is also the
// Dockerfile's default, so the jar name the image copies stays 0.1.0-SNAPSHOT. The value becomes a
// file name, so only a SemVer core with an optional pre-release suffix is accepted.
val appVersion = providers.gradleProperty("appVersion").getOrElse("0.1.0-SNAPSHOT")
if (!Regex("""^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z][0-9A-Za-z.-]*)?$""").matches(appVersion)) {
    throw GradleException("appVersion must be a SemVer version such as 1.2.3 or 1.2.3-rc.1, not '$appVersion'.")
}
version = appVersion
description = "Multi-tenant webhook delivery infrastructure"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

dependencies {
    // Use Spring Boot's tested dependency set; do not hand-pin managed libraries.
    implementation(platform("org.springframework.boot:spring-boot-dependencies:${libs.versions.spring.boot.get()}"))

    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-amqp")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    // Console API authentication (step A.2 of docs/AUTH_PLAN.md, ADR-029): Keycloak access tokens on
    // /v1/console/** only. BOM-managed (Spring Security 7.1.2, nimbus-jose-jwt); admission record in
    // docs/dependency-review.md. Every other path keeps the X-Api-Key admission filter of ADR-016.
    implementation("org.springframework.boot:spring-boot-starter-security-oauth2-resource-server")
    implementation("io.micrometer:micrometer-registry-prometheus")

    runtimeOnly("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-rabbitmq")

// Security override (documented, reviewed 2026-11-20): the Spring Boot 4.1.2 BOM
// manages com.rabbitmq:amqp-client 5.31.0, affected by four High advisories:
// CVE-2026-63337 (fixed 5.33.0), CVE-2026-69219 and CVE-2026-69220 (fixed 5.33.1),
// CVE-2026-75516 (fixed 5.34.0). Spring Boot 4.1.2 is the latest 4.1.x patch, so no
// Boot patch manages a fixed version. Pinning the managed transitive dependency is
// therefore necessary and has a documented security reason (AGENTS.md 3.3/4.1).
// RabbitMQ client 5.x remains backward compatible within the 5.x line; 5.33.0's
// breaking changes (default hostname verification, stricter TLS defaults,
// JSON-RPC allowlist) are compatible with Spring Boot's Rabbit auto-configuration.
// Verified by the RabbitMQ container integration tests. Re-evaluate on any Boot
// 4.1.x patch; amqp-client 5.37.1 is a newer candidate for the next review.
implementation("com.rabbitmq:amqp-client:${libs.versions.rabbitmqAmqpClient.get()}")

// Lombok for generated boilerplate (@Slf4j, @Builder on records). Lombok is not managed by the
// Spring Boot BOM, so it is pinned explicitly via the version catalog. compileOnly keeps it out
// of runtime; annotationProcessor enables source generation at compile time.
compileOnly("org.projectlombok:lombok:${libs.versions.lombok.get()}")
annotationProcessor("org.projectlombok:lombok:${libs.versions.lombok.get()}")
testCompileOnly("org.projectlombok:lombok:${libs.versions.lombok.get()}")
testAnnotationProcessor("org.projectlombok:lombok:${libs.versions.lombok.get()}")


// Apache HttpClient 5 for SSRF-safe outbound webhook delivery (Phase 3 Step 3).
// The Spring Boot 4.1.2 BOM manages httpclient5 at the same 5.6.5 (dependencyInsight, 2026-12-04);
// the explicit pin is a deliberate floor, see "Admission review - httpclient5 5.6.5" in
// docs/dependency-review.md.
// Apache HttpClient 5.6.x is actively maintained, widely used, and supported by
// Spring Framework 6.x/7.x through HttpComponentsClientHttpRequestFactory.
// Provides connection-level control needed for address pinning, TLS enforcement,
// redirect disabling, and bounded response-body consumption.
implementation("org.apache.httpcomponents.client5:httpclient5:${libs.versions.apacheHttpClient5.get()}")
}

// Reproducible dependency selection. Commit generated lock state after a trusted first resolution.
dependencyLocking {
    lockAllConfigurations()
}

// META-INF/build-info.properties for /actuator/info on the private management port (remediation
// step R6.1): build coordinates and version. The build time is excluded so the jar stays
// reproducible.
springBoot {
    buildInfo {
        excludes.set(setOf("time"))
    }
}

spotless {
    java {
        googleJavaFormat(libs.versions.google.java.format.get())
    }
}

val dependencyCheckDataDir =
    providers.environmentVariable("HOOKRELAY_DEPENDENCY_CHECK_DATA_DIR")
        .filter { it.isNotBlank() }
        .orNull
        ?.let { rootProject.file(it).absolutePath }

configure<DependencyCheckExtension> {
    // NVD_API_KEY is required for live updates (audit L-12); missing/stale data and scanner
    // errors must not produce a passing audit. PR builds use HOOKRELAY_DEPENDENCY_CHECK_AUTO_UPDATE=false
    // against a workflow-verified NVD database cache (<= 24 h old).
    val autoUpdateEnv =
        providers.environmentVariable("HOOKRELAY_DEPENDENCY_CHECK_AUTO_UPDATE")
            .filter { it.isNotBlank() }
            .orNull
    autoUpdate =
        autoUpdateEnv?.let { value ->
            value.toBooleanStrictOrNull()
                ?: throw GradleException(
                    "HOOKRELAY_DEPENDENCY_CHECK_AUTO_UPDATE must be 'true' or 'false', got '$value'",
                )
        } ?: true
    dependencyCheckDataDir?.let { data.directory.set(it) }
    failOnError = true
    failBuildOnCVSS = 7.0F
    skipTestGroups = false
    scanBuildEnv = true
    formats = listOf("HTML", "JSON")
    nvd.apiKey.set(providers.environmentVariable("NVD_API_KEY").filter { it.isNotBlank() })
    // Default nvd.delay=0 exhausts NvdApiRetryStrategy's 30 retries in ~1.5 s; 750 ms keeps NVD
    // requests under 50 / 30 s and spreads 30 retries over ~214 s against transient 503 spikes.
    val nvdDelayEnv =
        providers.environmentVariable("HOOKRELAY_NVD_DELAY_MS")
            .filter { it.isNotBlank() }
            .orNull
    nvd.delay =
        nvdDelayEnv?.let { value ->
            value.toIntOrNull()?.takeIf { it >= 0 }
                ?: throw GradleException(
                    "HOOKRELAY_NVD_DELAY_MS must be a non-negative integer, got '$value'",
                )
        } ?: 750
    nvd.maxRetryCount = 30
    // Narrow, documented suppressions only (AGENTS.md 4.5): build-environment and
    // false-positive findings are listed in gradle/dependency-check-suppressions.xml
    // with per-CVE justification, owner and review date. No wildcard rules.
    suppressionFile.set(rootProject.file("gradle/dependency-check-suppressions.xml").absolutePath)
}

dependencyCheckDataDir?.let { resolvedDataDir ->
    // DataExtension's constructor calls directory.set(...) instead of convention(...), so
    // ConfiguredTask's convention(defaults.data.directory) never overrides each task's own directory.
    tasks.withType<ConfiguredTask>().configureEach {
        data.directory.set(resolvedDataDir)
    }
}

tasks.withType<Update>().configureEach {
    // CI stamps the database after this task succeeds. Disable Dependency-Check's four-hour
    // skip window so a restored database cannot receive a new stamp without an NVD check.
    nvd.validForHours.set(0)
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(25)
    options.compilerArgs.addAll(listOf("-parameters", "-Xlint:all"))
    options.encoding = "UTF-8"
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    failOnNoDiscoveredTests = true
    inputs.file(rootProject.file("../docs/openapi.yaml"))
    inputs.file(rootProject.file("../docs/receiving-webhooks.md"))
    inputs.file(rootProject.file("../docs/observability.md"))
    // OrganizationDeactivationHttpIntegrationTest runs the operator SQL of the reactivation and
    // owner-assignment procedures (step A.7 of docs/AUTH_PLAN.md).
    inputs.file(rootProject.file("../docs/identity-operations.md"))
    // OpenApiContractTest reads the Postman collections (remediation step R7.3).
    inputs.dir(rootProject.file("../postman"))
    // RunbookQueriesIntegrationTest EXPLAINs every SQL block of the runbooks (remediation step R8.6).
    inputs.dir(rootProject.file("../docs/runbooks"))
    // KeycloakRealmImportE2ETest builds deploy/keycloak/Dockerfile and imports the local realm file
    // (step A.1 of docs/AUTH_PLAN.md).
    inputs.dir(rootProject.file("../deploy/keycloak"))
    inputs.dir(rootProject.file("../config/keycloak"))
    // RetrySchedulerParityTest compares the SHA-256 of these sources with its fixture (decision 163).
    inputs.file("src/main/java/com/hookrelay/delivery/application/RetryScheduler.java")
    inputs.file("src/main/java/com/hookrelay/delivery/application/RetryPolicyProperties.java")
    testLogging {
        events("failed", "skipped")
    }

    // Result gate (audit D-15/H-11): a green test task means every selected test ran. Each Test
    // task declares extra["minimumTestCount"]; the floor guards against accidental filtering and
    // is not an exact count. Lowering a floor needs a justification in the PR.
    // Only providers and plain values are captured, so the gate stays configuration-cache safe.
    val taskName = name
    val junitXmlDirectory = reports.junitXml.outputLocation
    val minimumTestCount = provider {
        extra.properties["minimumTestCount"] as Int?
            ?: throw GradleException("Test task '$taskName' must declare extra[\"minimumTestCount\"].")
    }
    // A run narrowed with --tests is expected to execute fewer tests than the floor, so only the
    // floor is waived for it; the skipped/failed gate below still applies. The patterns are read
    // from the task itself (its filter declares them as the input filter.commandLineIncludePatterns,
    // read through the public TaskInputs API), after Gradle has resolved the task name, so a full,
    // qualified or abbreviated name (e2eT) all count. Parsing the raw command line instead missed
    // abbreviations. Should Gradle ever rename the property, nothing is waived: the gate fails
    // closed and the floor applies.
    val commandLineTestPatterns = provider {
        (inputs.properties["filter.commandLineIncludePatterns"] as? Collection<*>).orEmpty().map { it.toString() }
    }
    inputs.property("minimumTestCount", minimumTestCount)
    doLast {
        val resultFiles = junitXmlDirectory.get().asFile
            .listFiles { file -> file.isFile && file.name.startsWith("TEST-") && file.name.endsWith(".xml") }
            .orEmpty()
            .sortedBy { it.name }
        val parserFactory = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        var testCount = 0
        var skippedCount = 0
        var failedCount = 0
        val skippedTests = mutableListOf<String>()
        resultFiles.forEach { file ->
            val suite = parserFactory.newDocumentBuilder().parse(file).documentElement
            testCount += suite.getAttribute("tests").toInt()
            skippedCount += suite.getAttribute("skipped").toInt()
            failedCount += suite.getAttribute("failures").toInt() + suite.getAttribute("errors").toInt()
            val testCases = suite.getElementsByTagName("testcase")
            for (index in 0 until testCases.length) {
                val testCase = testCases.item(index) as Element
                if (testCase.getElementsByTagName("skipped").length > 0) {
                    skippedTests += "${testCase.getAttribute("classname")} > ${testCase.getAttribute("name")}"
                }
            }
        }
        val floor = minimumTestCount.get()
        val floorWaived = commandLineTestPatterns.get().isNotEmpty()
        logger.lifecycle(
            "$taskName: ran $testCount tests ($skippedCount skipped, $failedCount failed or errored) " +
                "from ${resultFiles.size} JUnit XML files; floor $floor" +
                if (floorWaived) " (waived: --tests filter)" else ""
        )
        if (skippedCount > 0) {
            throw GradleException(
                "$taskName skipped $skippedCount tests; skipped tests fail the build. " +
                    "Remove @Disabled, assumptions or skip conditions:\n" + skippedTests.joinToString("\n")
            )
        }
        if (failedCount > 0) {
            throw GradleException("$taskName reported $failedCount failed or errored tests in its JUnit XML.")
        }
        if (!floorWaived && testCount < floor) {
            throw GradleException(
                "$taskName ran $testCount tests, floor $floor. Tests were filtered or lost; " +
                    "find the cause instead of lowering the floor."
            )
        }
    }
}

tasks.test {
    description = "Runs the unit and integration tests, excluding the e2e- and bench-tagged tests."
    extra["minimumTestCount"] = 250
    useJUnitPlatform {
        excludeTags("e2e", "bench")
    }
}

val e2eTest = tasks.register<Test>("e2eTest") {
    description = "Runs the e2e-tagged tests that need the loopback TLS receiver, a real Keycloak and Docker."
    group = "verification"
    // 22 before step A.1, plus its seven KeycloakRealmImportE2ETest tests and the Keycloak restore drill
    // (30), plus the thirteen ConsoleKeycloakE2ETest tests of step A.9 (43).
    extra["minimumTestCount"] = 43
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("e2e")
    }
    shouldRunAfter(tasks.test)
}

// Test shards of the Verify workflow (docs/testing.md, "Test shards"). test-shards.txt assigns
// classes to shards 1 to N-1; shard N runs every other class, so every class of the test task runs
// in exactly one shard. Each testShardK task runs what the test task runs (e2e and bench tags
// excluded) narrowed to its shard, with its own floor; scripts/check-test-shards.py checks the plan
// against the test sources and the shards' JUnit totals against the floor of their sum. The Docker
// image build does not copy test-shards.txt and registers no shard task.
class TestShardPlan(val count: Int, val floors: Map<String, Int>, val classes: Map<Int, List<String>>)

fun parseTestShardPlan(text: String): TestShardPlan {
    var count = 0
    val floors = mutableMapOf<String, Int>()
    val classes = mutableMapOf<Int, MutableList<String>>()
    text.lineSequence().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.forEach { line ->
        val fields = line.split(Regex("""\s+"""))
        val shard = fields[0].toIntOrNull()
        when {
            fields.size == 2 && fields[0] == "shards" -> count = fields[1].toInt()
            fields.size == 3 && fields[0] == "floor" -> floors[fields[1]] = fields[2].toInt()
            fields.size == 2 && shard != null -> classes.getOrPut(shard) { mutableListOf() } += fields[1]
            else -> throw GradleException("test-shards.txt: unreadable line '$line'")
        }
    }
    val assigned = classes.values.flatten()
    if (count < 2 || classes.keys != (1 until count).toSet() || assigned.size != assigned.toSet().size ||
        (1..count).any { floors["$it"] == null } || floors["total"] == null
    ) {
        throw GradleException(
            "test-shards.txt is inconsistent; run python3 scripts/check-test-shards.py from the repository root."
        )
    }
    return TestShardPlan(count, floors, classes)
}

providers.fileContents(layout.projectDirectory.file("test-shards.txt")).asText.orNull
    ?.let(::parseTestShardPlan)
    ?.let { plan ->
        val assigned = plan.classes.values.flatten()
        for (shard in 1..plan.count) {
            tasks.register<Test>("testShard$shard") {
                description = "Runs shard $shard of ${plan.count} of the test task's tests (backend/test-shards.txt)."
                group = "verification"
                extra["minimumTestCount"] = plan.floors.getValue("$shard")
                testClassesDirs = sourceSets.test.get().output.classesDirs
                classpath = sourceSets.test.get().runtimeClasspath
                useJUnitPlatform {
                    excludeTags("e2e", "bench")
                }
                filter {
                    if (shard < plan.count) {
                        plan.classes.getValue(shard).forEach { includeTestsMatching(it) }
                    } else {
                        assigned.forEach { excludeTestsMatching(it) }
                    }
                }
            }
        }
    }

// Capacity benchmarks (remediation step R5.4, docs/capacity/README.md). Never part of check: the
// timings depend on the machine, so only the nightly workflow and manual runs execute them. Each
// benchmark writes one JSON result into build/reports/bench; the floors they assert are lenient by
// design. The approved targets apply to the reference environment (the nightly job's runner).
val benchReportDirectory = layout.buildDirectory.dir("reports/bench")
tasks.register<Test>("bench") {
    description = "Runs the bench-tagged capacity benchmarks (Docker required; never part of check)."
    group = "verification"
    extra["minimumTestCount"] = 10
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("bench")
    }
    // A fixed heap instead of Gradle's 512 MiB test default, so collection pressure in the
    // benchmark JVM (engine, TLS receiver and recorded requests) does not shape the numbers.
    maxHeapSize = "2g"
    // The benchmarks seed with the same SQL files as the manual procedure.
    inputs.dir(rootProject.file("../scripts/bench/sql"))
    systemProperty("hookrelay.bench.report-dir", benchReportDirectory.get().asFile.absolutePath)
    reports.html.outputLocation = benchReportDirectory.map { it.dir("junit-html") }
    outputs.dir(benchReportDirectory)
    // A measurement is never up to date: rerun it even when no input changed.
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.test, e2eTest)
}

val verifyImportHygiene = tasks.register("verifyImportHygiene") {
    group = "verification"
    description = "Reject retired Java EE and Jackson 2 core/databind imports, inline project FQCNs, " +
        "feature-package imports in common and imports against the console package map."

    val javaSources = fileTree("src") {
        include("**/*.java")
    }
    inputs.files(javaSources)

    doLast {
        val forbiddenImports = listOf(
            Regex("""^\s*import\s+com\.fasterxml\.jackson\.(core|databind)\."""),
            Regex("""^\s*import\s+javax\.(servlet|validation|persistence|transaction|annotation)\.""")
        )
        val importViolations = javaSources.files.sortedBy { it.path }.flatMap { file ->
            file.readLines().mapIndexedNotNull { index, line ->
                if (forbiddenImports.any { it.containsMatchIn(line) }) {
                    "${file.relativeTo(projectDir)}:${index + 1}: $line"
                } else {
                    null
                }
            }
        }

        // AGENTS.md section 3.4 (audit L-16): a project class is imported, never written out in
        // code. import/package lines, comments (Javadoc {@link} included) and string literals,
        // where class names are data, are exempt; a same-named class from two packages is the
        // only legitimate inline use and takes an explicit allow comment.
        val inlineFqcn = Regex("""\bcom\.hookrelay(?:\.[a-z][a-z0-9_]*)+\.[A-Z]\w*""")
        val importOrPackage = Regex("""^\s*(?:import|package)\b""")
        val stringOrCharLiteral = Regex(""""(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*'""")
        val allowMarker = "// import-hygiene: allow"
        fun codeOnly(line: String, inBlockComment: Boolean): Pair<String, Boolean> {
            val code = StringBuilder()
            var rest = line.replace(stringOrCharLiteral, "\"\"")
            var inComment = inBlockComment
            while (rest.isNotEmpty()) {
                if (inComment) {
                    val end = rest.indexOf("*/")
                    if (end < 0) return code.toString() to true
                    rest = rest.substring(end + 2)
                    inComment = false
                } else {
                    val lineComment = rest.indexOf("//")
                    val blockComment = rest.indexOf("/*")
                    if (blockComment >= 0 && (lineComment < 0 || blockComment < lineComment)) {
                        code.append(rest, 0, blockComment)
                        rest = rest.substring(blockComment + 2)
                        inComment = true
                    } else {
                        code.append(if (lineComment >= 0) rest.substring(0, lineComment) else rest)
                        rest = ""
                    }
                }
            }
            return code.toString() to inComment
        }
        val textBlockDelimiter = "\"\"\""
        val fqcnViolations = javaSources.files.sortedBy { it.path }.flatMap { file ->
            var inBlockComment = false
            var inTextBlock = false
            file.readLines().mapIndexedNotNull { index, line ->
                val textBlockLine = inTextBlock
                if (line.split(textBlockDelimiter).size % 2 == 0) {
                    inTextBlock = !inTextBlock
                }
                // Text-block content is data. On the line that closes a text block, the code after
                // the closing delimiter (for example .formatted(...)) is still checked.
                val checked = when {
                    importOrPackage.containsMatchIn(line) || line.contains(allowMarker) -> null
                    textBlockLine && line.contains(textBlockDelimiter) ->
                        line.substringAfter(textBlockDelimiter).substringBefore(textBlockDelimiter)
                    textBlockLine -> null
                    else -> line.substringBefore(textBlockDelimiter)
                }
                if (checked == null) {
                    null
                } else {
                    val (code, stillInComment) = codeOnly(checked, inBlockComment)
                    inBlockComment = stillInComment
                    if (inlineFqcn.containsMatchIn(code)) "${file.relativeTo(projectDir)}:${index + 1}: $line" else null
                }
            }
        }

        // AGENTS.md section 6 (ruling X-09): common must not depend on feature packages. A production
        // file under src/main/java/com/hookrelay/common/ may import only com.hookrelay.common types
        // from the project; any other com.hookrelay import, the root package included, is a
        // violation. Inline qualified names in code are rejected above; an allow-marked line is the
        // only exception and is reserved for same-named classes, not for bypassing this rule. Tests
        // are not checked: they are not part of the runtime dependency graph, and some deliberately
        // cross the boundary (HookRelayMetersTest pins the metric vocabulary against delivery and
        // security constants, ruling X-04; testsupport fixtures).
        val commonSourcePath = "/src/main/java/com/hookrelay/common/"
        val nonCommonProjectImport = Regex("""^\s*import\s+(?:static\s+)?com\.hookrelay\.(?!common\.)""")
        val directionViolations = javaSources.files.sortedBy { it.path }
            .filter { it.invariantSeparatorsPath.contains(commonSourcePath) }
            .flatMap { file ->
                file.readLines().mapIndexedNotNull { index, line ->
                    if (nonCommonProjectImport.containsMatchIn(line)) {
                        "${file.relativeTo(projectDir)}:${index + 1}: $line"
                    } else {
                        null
                    }
                }
            }

        // docs/AUTH_PLAN.md Section 5.11 (step A.3): the console's package map. Each row is the
        // "must not depend on" column for production sources: the leaf package console may import
        // only common and console from the project; auth may not import organization, endpoint or
        // delivery; project, endpoint, delivery and event may not import organization (they reach
        // it only through the console leaf interfaces, for example ConsoleMutationGuard). Step A.6
        // adds the "listener interfaces only" edges of organization: from endpoint and delivery it
        // may import EndpointMutationListener and DeliveryMutationListener (with their nested
        // types) and nothing else. docs/EMAIL_PLAN.md Section 5.3 adds notification: feature packages
        // depend on it, and it imports only common, console, security and itself.
        data class PackageRule(val source: String, val forbidden: Regex, val rule: String)
        val packageRules = listOf(
            PackageRule(
                "/src/main/java/com/hookrelay/notification/",
                Regex("""^\s*import\s+(?:static\s+)?com\.hookrelay\.(?!(?:common|console|security|notification)\.)"""),
                "com.hookrelay.notification may import only com.hookrelay.common, console, security and notification"
            ),
            PackageRule(
                "/src/main/java/com/hookrelay/console/",
                Regex("""^\s*import\s+(?:static\s+)?com\.hookrelay\.(?!(?:common|console)\.)"""),
                "com.hookrelay.console is a leaf: it may import only com.hookrelay.common and com.hookrelay.console"
            ),
            PackageRule(
                "/src/main/java/com/hookrelay/auth/",
                Regex("""^\s*import\s+(?:static\s+)?com\.hookrelay\.(?:organization|endpoint|delivery)\."""),
                "com.hookrelay.auth must not import organization, endpoint or delivery"
            ),
            PackageRule(
                "/src/main/java/com/hookrelay/organization/",
                Regex(
                    """^\s*import\s+(?:static\s+)?com\.hookrelay\.""" +
                        """(?:endpoint\.(?!application\.EndpointMutationListener\b)""" +
                        """|delivery\.(?!application\.DeliveryMutationListener\b))"""
                ),
                "com.hookrelay.organization may import only the mutation listener interfaces of " +
                    "endpoint and delivery"
            )
        ) + listOf("project", "endpoint", "delivery", "event").map { feature ->
            PackageRule(
                "/src/main/java/com/hookrelay/$feature/",
                Regex("""^\s*import\s+(?:static\s+)?com\.hookrelay\.organization\."""),
                "com.hookrelay.$feature must not import organization"
            )
        }
        val packageMapViolations = packageRules.flatMap { rule ->
            javaSources.files.sortedBy { it.path }
                .filter { it.invariantSeparatorsPath.contains(rule.source) }
                .flatMap { file ->
                    file.readLines().mapIndexedNotNull { index, line ->
                        if (rule.forbidden.containsMatchIn(line)) {
                            "${rule.rule}: ${file.relativeTo(projectDir)}:${index + 1}: $line"
                        } else {
                            null
                        }
                    }
                }
        }

        val messages = buildList {
            if (importViolations.isNotEmpty()) {
                add(
                    "Forbidden legacy imports detected. Use Jackson 3 tools.jackson APIs and Jakarta EE namespaces:\n" +
                        importViolations.joinToString("\n")
                )
            }
            if (fqcnViolations.isNotEmpty()) {
                add(
                    "Inline fully-qualified project class names detected. Import the class and use its simple name " +
                        "(AGENTS.md section 3.4):\n" + fqcnViolations.joinToString("\n")
                )
            }
            if (directionViolations.isNotEmpty()) {
                add(
                    "Package-direction violation: com.hookrelay.common must not import feature packages " +
                        "(AGENTS.md section 6, ruling X-09). Move the dependent class out of common, for " +
                        "example to com.hookrelay.api:\n" + directionViolations.joinToString("\n")
                )
            }
            if (packageMapViolations.isNotEmpty()) {
                add(
                    "Package-direction violation of the console package map (docs/AUTH_PLAN.md section " +
                        "5.11):\n" + packageMapViolations.joinToString("\n")
                )
            }
        }
        if (messages.isNotEmpty()) {
            throw GradleException(messages.joinToString("\n\n"))
        }
    }
}

// CI warm-up (docs/testing.md, "Caches"): the gradle-dependencies job of Verify runs this task once
// per run, before every other Gradle job, so a cold dependency cache is filled by one job instead
// of by six at the same moment (HTTP 429 from Maven Central). It downloads every artifact of the
// project's resolvable configurations (the buildscript and settings classpaths are resolved by
// any invocation) and the formatter that Spotless resolves only when spotlessJava runs. Every
// file is checked against gradle/verification-metadata.xml like any other resolution.
val resolvableConfigurations = configurations.matching { it.isCanBeResolved }
val spotlessFormatter = configurations.detachedConfiguration(
    dependencies.create("com.google.googlejavaformat:google-java-format:${libs.versions.google.java.format.get()}")
)
tasks.register("resolveDependencies") {
    description = "Downloads every dependency of the build into the Gradle cache (the CI warm-up job)."
    group = "help"
    val artifacts = files(resolvableConfigurations, spotlessFormatter)
    inputs.files(artifacts)
    doLast {
        logger.lifecycle("resolveDependencies: ${artifacts.files.size} files in the Gradle cache")
    }
}

tasks.named("check") {
    dependsOn(verifyImportHygiene, e2eTest)
}

tasks.register("securityAudit") {
    group = "verification"
    description = "Runs dependency vulnerability analysis and generates a CycloneDX SBOM."
    dependsOn("dependencyCheckAnalyze", "cyclonedxBom")
}
