import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.security.MessageDigest
import java.util.UUID
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestResult
import org.gradle.process.CommandLineArgumentProvider

// ----------------------------------------------------------------------------
// Flyway (DB 스키마 마이그레이션) — 레포 단일 owner 외부 도구(nori-wm-ui-backend build.gradle.kts 와 같은 형태)
// ----------------------------------------------------------------------------
// Flyway gradle 플러그인은 JDBC 드라이버·DB 방언 모듈을 buildscript classpath 로 받는다(플러그인과 같은 classloader).
// postgresql 버전은 catalog 에 항목이 없어 Spring Boot 4.0.10 BOM 의 postgresql.version 과 같은 값을 쓴다.
buildscript {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
    dependencies {
        classpath(libs.flyway.gradle.plugin)
        classpath(libs.flyway.database.postgresql)
        classpath(libs.postgresql)
    }
}

plugins {
    base
    id("com.nori.common.root-project-conventions")
}

// 저장소 identity 는 이 allprojects 한 곳이 명시한다. root-project-conventions 는 group/version 을 정하지 않는다.
// Java 패키지 com.nori.ai.gateway.* 는 이 값과 무관하게 그대로다.
allprojects {
    group = "com.nori.ai.gateway"
    version = "0.0.1-SNAPSHOT"
}

// 앱 임베드 아님 — 앱은 spring.flyway.enabled=false + SchemaVersionGuard, 스키마 owner 는 이 외부 Flyway task 다.
apply(plugin = "org.flywaydb.flyway")

// 대상 DB 는 공유 서버의 nori_ai_gateway 이고 계정은 하나다(AGENTS.md §6). 자격은 -P 또는 env 로만 주입하며 비밀번호는
// 명령행 -Pflyway.password 대신 env AI_GATEWAY_DB_PASSWORD 로 준다. 공유 서버 적용은 CI migrate stage 가 하고,
// 로컬 확인은 격리 시험 컨테이너에만 한다(파이프라인 밖에서 돌리면 그 DB 가 그대로 바뀐다).
//   AI_GATEWAY_DB_URL=... AI_GATEWAY_DB_USER=... AI_GATEWAY_DB_PASSWORD=... ./gradlew flywayInfo
// 빈 DB 에서 시작하므로 baselineOnMigrate 는 쓰지 않는다. 이력 schema 는 gw_flyway 다.
configure<org.flywaydb.gradle.FlywayExtension> {
    url = (project.findProperty("flyway.url") as String?) ?: System.getenv("AI_GATEWAY_DB_URL")
    user = (project.findProperty("flyway.user") as String?) ?: System.getenv("AI_GATEWAY_DB_USER")
    password = (project.findProperty("flyway.password") as String?) ?: System.getenv("AI_GATEWAY_DB_PASSWORD")
    locations = arrayOf("filesystem:${rootDir.resolve("flyway/sql")}")
    defaultSchema = "gw_flyway"
    createSchemas = true
}

fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
fun fileSha(file: File): String = if (file.isFile) sha(file.readBytes()) else "MISSING"
fun ordered(value: Any?): Any? = when (value) {
    is Map<*, *> -> value.entries.associate { it.key.toString() to ordered(it.value) }.toSortedMap()
    is Iterable<*> -> value.map { ordered(it) }
    else -> value
}
fun json(value: Any?): String = JsonOutput.toJson(ordered(value))
fun catalogFile(): File = rootProject.file("modules/apps/ai-gateway-acceptance-cli/src/main/resources/com/nori/ai/gateway/eval/leaf-catalog-v2.json")
fun classpathItem(file: File): Any = if (file.isDirectory) file.walkTopDown().filter { it.isFile }
    .map { file.toPath().relativize(it.toPath()).toString().replace('\\', '/') to fileSha(it) }
    .sortedBy { it.first }.map { listOf(it.first, it.second) }.toList() else fileSha(file)

fun servingInputComponents(test: Test): Map<String, Any?> {
    if (test.name != "servingIntegrationTest") return emptyMap()
    val configPath = providers.environmentVariable("AI_GATEWAY_SERVING_CONFIG_FILE").orNull
        ?: throw GradleException("SERVING_CONFIG_REQUIRED")
    val evidencePath = providers.environmentVariable("AI_GATEWAY_SERVING_EVIDENCE_DIR").orNull
        ?: throw GradleException("SERVING_EVIDENCE_DIRECTORY_REQUIRED")
    val measurement = providers.gradleProperty("aigw.servingMeasurementId").orNull
        ?: throw GradleException("SERVING_MEASUREMENT_ID_REQUIRED")
    if (!measurement.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))) throw GradleException("SERVING_MEASUREMENT_ID_INVALID")
    val config = rootProject.file(configPath).canonicalFile
    if (config.extension.lowercase() != "json") throw GradleException("SERVING_CONFIG_MUST_BE_JSON")
    val contents = sortedMapOf<String, String>()
    val visiting = mutableSetOf<String>()
    val invalid = mutableListOf<String>()
    fun visit(file: File, expected: String? = null) {
        val normalized = file.canonicalFile
        val digest = fileSha(normalized)
        val path = normalized.absolutePath
        if (!normalized.isFile || expected != null && !digest.equals(expected, ignoreCase = true)) invalid.add(path)
        if (path in visiting) { invalid.add(path); return }
        if (contents.containsKey(path)) return
        contents[path] = digest
        if (!normalized.isFile) return
        if (normalized.extension.lowercase() != "json") return
        visiting.add(path)
        fun references(value: Any?) {
            when (value) {
                is Map<*, *> -> {
                    val reference = value["file"] as? String
                    val hash = value["sha256"] as? String
                    if (reference != null && hash != null) {
                        if (!hash.matches(Regex("[a-fA-F0-9]{64}"))) throw GradleException("SERVING_INPUT_HASH_INVALID")
                        visit(File(normalized.parentFile, reference).let { if (File(reference).isAbsolute) File(reference) else it }, hash)
                    } else value.forEach { (key, item) ->
                        if (key.toString() !in setOf("credentials", "credential", "apiKeyFile", "trustStorePasswordFile", "serviceTokenFile", "actorPrivateJwkFile")) references(item)
                    }
                }
                is Iterable<*> -> value.forEach { references(it) }
            }
        }
        // 대형 tokenizer의 vocab map도 선형 시간의 parser로 읽으며 외부 참조와 전체 내용 hash는 그대로 결속합니다.
        try { references(groovy.json.JsonSlurper().setType(groovy.json.JsonParserType.INDEX_OVERLAY).setMaxSizeForInMemory(Int.MAX_VALUE).parse(normalized)) }
        catch (failure: RuntimeException) { invalid.add(path) }
        visiting.remove(path)
    }
    visit(config)
    return mapOf("taskPath" to test.path, "measurementId" to measurement, "configFile" to config.absolutePath,
        "evidenceDirectory" to rootProject.file(evidencePath).canonicalPath, "inputFiles" to contents,
        "invalidReferences" to invalid.distinct().sorted(),
        "rootBuildSha256" to fileSha(rootProject.buildFile), "moduleBuildSha256" to fileSha(test.project.buildFile),
        "requiredListSha256" to fileSha(rootProject.file("acceptance/required-serving-integration-tests.txt")),
        "includeTags" to listOf("llm-golden"))
}

fun aigwInputComponents(test: Test): Map<String, Any?> {
    val properties = test.systemProperties.filterKeys { it.startsWith("aigw.") }
        .filterKeys { it !in setOf("aigw.rootDir", "aigw.evalClasspath", "aigw.harness.classpath", "aigw.harness.javaExe",
            "aigw.servingRunId", "aigw.servingMeasurementId", "aigw.servingConfigFile", "aigw.servingEvidenceDir", "aigw.servingInputFingerprint", "aigw.servingBindingFile") }
        .mapValues { (key, value) -> if (key in setOf("aigw.runtimeClasspathFile", "aigw.tokenizerFile")) fileSha(rootProject.file(value.toString())) else value.toString() }
    val components = mutableMapOf<String, Any?>(
        "classpath" to test.classpath.files.map { classpathItem(it) },
        "catalogSha256" to fileSha(catalogFile()),
        "includeTags" to (providers.gradleProperty("includeTags").orNull ?: "").split(',').filter { it.isNotBlank() }.sorted(),
        "testFilters" to (test.filter.includePatterns + (test.filter as org.gradle.api.internal.tasks.testing.filter.DefaultTestFilter).commandLineIncludePatterns).sorted(),
        "systemProperties" to properties
    )
    if (test.name == "servingIntegrationTest") components["serving"] = servingInputComponents(test)
    if (test.name == "integrationTest") components["requiredListSha256"] = fileSha(rootProject.file("acceptance/required-integration-tests.txt"))
    if (test.project.path == ":apps:ai-gateway-app" && test.name in setOf("test", "integrationTest", "currentModelWorkflowTest")) components["runtimeConfigInputs"] = mapOf(
        "configSha256" to fileSha(rootProject.file("config/ai-gateway.yaml")),
        "profileFiles" to rootProject.file("config/model-profiles").walkTopDown().filter { it.isFile }.map { it.relativeTo(rootProject.projectDir).invariantSeparatorsPath to fileSha(it) }.sortedBy { it.first }.toList())
    if (test.name == "currentModelWorkflowTest") components["currentModelWorkflow"] = mapOf(
        "configSha256" to fileSha(rootProject.file("config/ai-gateway.yaml")),
        "profileFiles" to rootProject.file("config/model-profiles").walkTopDown().filter { it.isFile }.map { it.name to fileSha(it) }.sortedBy { it.first }.toList(),
        "groundingFixtures" to rootProject.file("modules/apps/ai-gateway-app/src/test/resources/fixtures").walkTopDown().filter { it.isFile }.map { it.relativeTo(rootProject.projectDir).invariantSeparatorsPath to fileSha(it) }.sortedBy { it.first }.toList(),
        "requiredListSha256" to fileSha(rootProject.file("acceptance/required-current-model-workflow-tests.txt")))
    return components
}
fun aigwInputFingerprint(test: Test): String = sha(json(aigwInputComponents(test)).toByteArray(Charsets.UTF_8))
val requiredTests = mutableSetOf<String>()

subprojects {
    // java 는 각 모듈의 plugins {} 가 적용한다. 루트가 먼저 적용하면 java-module-conventions 가 아직 등록되지 않은 모듈의
    // libs catalog extension 을 찾다가 실패하고, 구조용 project 에도 java 가 붙는다. java 적용 시 root-project-conventions 가
    // java-module-conventions(toolchain 21·UTF-8·-parameters·JUnit Platform·compileOnly slf4j-api)와
    // dependency-matrix-conventions 를 붙인다. 의존 저장소는 settings 가 소유한다.
    pluginManager.withPlugin("java") {
    dependencies {
        add("implementation", platform(rootProject.libs.spring.boot.bom))
        // Boot BOM 밖에서 취약 버전이 들어오는 전이 의존을 수정 버전 이상으로 올린다(catalog 주석 참고).
        for (pinned in listOf(rootProject.libs.httpcore5.core, rootProject.libs.httpcore5.h2, rootProject.libs.snappy.java, rootProject.libs.lz4.java)) {
            constraints.add("implementation", pinned)
        }
        add("testRuntimeOnly", "org.junit.platform:junit-platform-reporting")
        if (project.path != ":apps:ai-gateway-acceptance-cli") {
            add("testImplementation", rootProject.libs.junit.jupiter)
            add("testImplementation", rootProject.libs.assertj)
            add("testImplementation", enforcedPlatform(rootProject.libs.testcontainers.bom))
            add("testRuntimeOnly", "org.junit.platform:junit-platform-launcher")
        }
    }
    if (project.name in setOf("ai-gateway-core", "ai-gateway-object-storage-adapter", "ai-gateway-db-adapter", "ai-gateway-inference-adapter", "ai-gateway-source-support", "ai-gateway-system-adapter", "ai-gateway-loki-adapter", "ai-gateway-tempo-adapter", "ai-gateway-gitlab-adapter", "ai-gateway-app")) {
        val integration = extensions.getByType<SourceSetContainer>().create("integrationTest")
        val main = extensions.getByType<SourceSetContainer>()["main"]
        integration.compileClasspath += main.output
        integration.runtimeClasspath += main.output
        configurations[integration.implementationConfigurationName].extendsFrom(configurations["testImplementation"])
        configurations[integration.runtimeOnlyConfigurationName].extendsFrom(configurations["testRuntimeOnly"])
        tasks.register<Test>("integrationTest") {
            testClassesDirs = integration.output.classesDirs
            classpath = integration.runtimeClasspath
            systemProperty("aigw.requireDocker", providers.gradleProperty("aigw.requireDocker").orElse("false").get())
        }
    }
    tasks.withType<JavaExec>().configureEach { workingDir = rootDir }
    afterEvaluate { tasks.withType<Test>().toList().forEach { configuredTest -> configuredTest.apply {
        val testTask = this
        if (project.path == ":apps:ai-gateway-app" && name in setOf("test", "integrationTest", "currentModelWorkflowTest")) {
            inputs.file(rootProject.file("config/ai-gateway.yaml"))
            inputs.dir(rootProject.file("config/model-profiles"))
        }
        useJUnitPlatform {
            val includedTags = providers.gradleProperty("includeTags").orNull
            // 실제 LLM 골든 시험은 includeTags를 지정한 별도 실행에서만 포함한다.
            if (name in setOf("servingIntegrationTest", "currentModelWorkflowTest")) includeTags("llm-golden")
            else if (includedTags == null) excludeTags("llm-golden")
            else includedTags.split(',').filter { it.isNotBlank() }.let { includeTags(*it.toTypedArray()) }
        }
        filter.isFailOnNoMatchingTests = true
        // CI 컨테이너에서 도는 단위 test만 힙을 묶는다. integrationTest는 로컬 Docker 전용이다.
        if (name == "test") maxHeapSize = "1g"
        systemProperty("junit.platform.reporting.open.xml.enabled", "true")
        systemProperty("aigw.rootDir", rootDir.absolutePath)
        if (project.path == ":apps:ai-gateway-acceptance-cli") systemProperty("aigw.evalClasspath", project.extensions.getByType<SourceSetContainer>()["main"].runtimeClasspath.asPath)
        val otr = layout.buildDirectory.dir("aigw-otr/$name")
        val evidence = layout.buildDirectory.file("aigw-evidence/$name/leaf-results.json")
        jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Djunit.platform.reporting.output.dir=${otr.get().asFile.absolutePath}") })
        outputs.dir(otr)
        // 파일 경로가 같아도 내용 변경은 반드시 새 측정으로 이어져야 합니다.
        inputs.property("aigw.catalogSha", provider { fileSha(catalogFile()) })
        inputs.property("aigw.policyInputs", provider { json(aigwInputComponents(testTask).filterKeys { it != "classpath" }) })
        if (name == "servingIntegrationTest") {
            inputs.property("aigw.servingInputs", provider { json(servingInputComponents(testTask)) })
            outputs.upToDateWhen { false }
            outputs.doNotCacheIf("실제 서버 측정은 캐시에서 불러오지 않습니다") { true }
        }
        doFirst {
            val output = otr.get().asFile
            delete(output)
            output.mkdirs()
            val components = aigwInputComponents(testTask)
            val run = UUID.randomUUID().toString()
            val fingerprint = aigwInputFingerprint(testTask)
            val binding = mutableMapOf<String, Any?>(
                "runId" to run, "inputFingerprint" to fingerprint,
                "recordedAt" to java.time.Instant.now().toString(),
                "catalogSha256" to components["catalogSha256"], "components" to components
            )
            if (name == "servingIntegrationTest") {
                val serving = servingInputComponents(testTask)
                if ((serving["invalidReferences"] as List<*>).isNotEmpty()) throw GradleException("SERVING_INPUT_HASH_MISMATCH_OR_UNREADABLE")
                val raw = File(File(serving["evidenceDirectory"].toString(), serving["measurementId"].toString()), run)
                binding["serving"] = serving + mapOf("runId" to run, "rawDirectory" to raw.absolutePath)
                systemProperty("aigw.servingRunId", run)
                systemProperty("aigw.servingMeasurementId", serving["measurementId"]!!)
                systemProperty("aigw.servingConfigFile", serving["configFile"]!!)
                systemProperty("aigw.servingEvidenceDir", raw.absolutePath)
                systemProperty("aigw.servingInputFingerprint", fingerprint)
                systemProperty("aigw.servingBindingFile", File(output, "run-binding.json").absolutePath)
            }
            File(output, "run-binding.json").writeText(json(binding), Charsets.UTF_8)
        }
        addTestListener(object : TestListener {
            override fun beforeSuite(suite: TestDescriptor) = Unit
            override fun beforeTest(testDescriptor: TestDescriptor) = Unit
            override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) = Unit
            override fun afterSuite(suite: TestDescriptor, result: TestResult) {
                if (suite.parent == null && result.testCount == 0L) throw GradleException("NO_TESTS_EXECUTED")
            }
        })
        val extraction = tasks.register<JavaExec>("${name}LeafEvidence") {
            workingDir = rootDir
            mainClass = "com.nori.ai.gateway.eval.EvalCli"
            val app = rootProject.findProject(":apps:ai-gateway-app")
            if (app != null) dependsOn(":apps:ai-gateway-app:writeRuntimeClasspath")
            val eval = rootProject.findProject(":apps:ai-gateway-acceptance-cli")
            if (eval != null) {
                classpath = eval.extensions.getByType<SourceSetContainer>()["main"].runtimeClasspath
            } else {
                classpath = files(providers.gradleProperty("aigw.evalClasspath").get().split(File.pathSeparator))
            }
            doFirst {
                // 선언된 환경값 대신 현재 레포의 실제 HEAD를 증거에 결속합니다. 비 Git fixture는 기존 동작을 유지합니다.
                if (rootProject.file(".git").exists()) {
                    val head = providers.exec {
                        workingDir(rootDir)
                        commandLine("git", "rev-parse", "HEAD")
                    }.standardOutput.asText.get().trim()
                    if (!head.matches(Regex("[0-9a-f]{40}"))) throw GradleException("GIT_IDENTITY_INVALID")
                    environment("AIGW_GIT_SHA", head)
                }
                val arguments = mutableListOf("leaf-extract", "--otr-dir", otr.get().asFile.absolutePath,
                    "--task", testTask.path, "--module", project.path,
                    "--catalog", catalogFile().absolutePath,
                    "--out", evidence.get().asFile.absolutePath,
                    "--current-fingerprint", aigwInputFingerprint(testTask))
                if (app != null) arguments.addAll(listOf("--runtime-classpath-file", app.layout.buildDirectory.file("aigw/runtime-classpath.txt").get().asFile.absolutePath))
                if (testTask.path in requiredTests) arguments.add("--require-executed")
                setArgs(arguments)
            }
        }
        finalizedBy(extraction)
    } } }
    }
}

gradle.taskGraph.whenReady {
    val requiredFile = rootProject.file("acceptance/required-integration-tests.txt")
    val registeredModules = if (requiredFile.isFile) requiredFile.readLines().filter { !it.startsWith("#") && it.isNotBlank() }.map { it.substringBefore(' ').substringBefore('|') }.toSet() else emptySet()
    // 직접 경로와 루트 비한정 selector는 서로 다른 필수 대상 규칙을 가집니다.
    gradle.startParameter.taskRequests.flatMap { it.args }.filter { !it.startsWith("-") }.forEach { selector ->
        if (selector.startsWith(":")) {
            rootProject.allprojects.flatMap { it.tasks.withType<Test>().toList() }.filter { it.path == selector }.forEach { requiredTests.add(it.path) }
        } else {
            rootProject.allprojects.flatMap { it.tasks.withType<Test>().toList() }.filter { it.name == selector && (it.project.path in registeredModules || it.project.name in registeredModules) }.forEach { requiredTests.add(it.path) }
        }
    }
}

project(":apps:ai-gateway-acceptance-cli") {
    pluginManager.withPlugin("application") {
    tasks.named<JavaExec>("run") {
        // 같은 호출의 Test와 leaf가 있으면 먼저 마칩니다. verify 단독 호출에는 Test 실행 의존을 만들지 않습니다.
        mustRunAfter(provider { rootProject.allprojects.flatMap { it.tasks.withType<Test>().toList() }.flatMap { test -> listOfNotNull(test,test.project.tasks.findByName("${test.name}LeafEvidence")) } })
        dependsOn(provider {
            val arguments = args ?: emptyList()
            if (arguments.take(2) != listOf("test-evidence", "verify")) emptyList<Any>() else {
                val index = arguments.indexOf("--tasks")
                val paths = if (index >= 0) arguments[index + 1].split(',') else {
                    val selector = arguments.indexOf("--selector")
                    if (selector < 0) emptyList() else rootProject.allprojects.flatMap { it.tasks.withType<Test>().toList() }.filter { it.name == arguments[selector + 1] }.map { it.path }
                }
                paths.mapNotNull { rootProject.tasks.findByPath(it) as? Test }.flatMap { listOf(it.classpath, it.testClassesDirs) }
            }
        })
        doFirst {
            val arguments = args ?: emptyList()
            if (arguments.take(2) == listOf("test-evidence", "verify")) {
                val tasksIndex = arguments.indexOf("--tasks")
                val selectorIndex = arguments.indexOf("--selector")
                val selected = if (tasksIndex >= 0) arguments[tasksIndex + 1].split(',') else {
                    val requiredIndex = arguments.indexOf("--required")
                    if (selectorIndex < 0 || requiredIndex < 0) throw GradleException("INVALID_ARGUMENTS")
                    val required = rootProject.file(arguments[requiredIndex + 1]).readLines().filter { it.isNotBlank() && !it.startsWith('#') }.map { it.substringBefore(' ').substringBefore('|') }.toSet()
                    rootProject.allprojects.flatMap { it.tasks.withType<Test>().toList() }.filter { it.name == arguments[selectorIndex + 1] && (it.project.path in required || it.project.name in required) }.map { it.path }
                }
                selected.forEach { path ->
                    val test = rootProject.tasks.findByPath(path) as? Test ?: throw GradleException("UNKNOWN_TEST_TASK")
                    val out = rootProject.file("build/aigw-fingerprint/${path.replace(':', '_')}.json")
                    out.parentFile.mkdirs()
                    // 제품 모듈은 settings 의 projectDir 로 modules/ 아래에 있으므로 verifier 가 증거 위치를 task 경로로 유도하지 않도록 실제 위치를 함께 기록합니다.
                    val projectDir = rootDir.toPath().relativize(test.project.projectDir.toPath()).toString().replace('\\', '/')
                    out.writeText(json(mapOf("taskPath" to path, "inputFingerprint" to aigwInputFingerprint(test), "projectDir" to projectDir)), Charsets.UTF_8)
                }
            }
        }
    }
    }
}
