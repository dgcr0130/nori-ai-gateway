import java.security.MessageDigest
import java.util.zip.ZipFile
import org.gradle.process.CommandLineArgumentProvider

plugins {
    application
    alias(libs.plugins.spring.boot)
}
application { mainClass = "com.nori.ai.gateway.app.AiGatewayApplication" }

tasks.register<JavaExec>("renderRuntimeConfig") {
    group = "application"
    description = "정본에서 Gateway·TC 중계·Helm 배포 후보를 생성합니다."
    dependsOn("classes")
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "com.nori.ai.gateway.app.config.RuntimeConfigGenerator"
    val source = providers.gradleProperty("runtimeConfigSource").orElse("config/ai-gateway.yaml")
    val output = providers.gradleProperty("runtimeConfigOutput").orElse("build/runtime-config")
    inputs.file(source.map { rootProject.file(it) })
    // 외부 근거 파일도 Java 진입점에서 내용 해시를 대조하므로 이전 후보를 캐시하지 않습니다.
    outputs.upToDateWhen { false }
    doFirst { args(rootProject.file(source.get()).absolutePath, rootProject.file(output.get()).absolutePath) }
}

tasks.register<JavaExec>("runtimeConfigApply") {
    group = "application"
    description = "Gateway 설정의 새 영속 적용 의도만 게시합니다."
    dependsOn("classes")
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "com.nori.ai.gateway.app.config.RuntimeConfigApplyCommand"
    doFirst { setArgs(listOf("runtimeConfigSource", "runtimeConfigRequestId", "runtimeConfigExpectedVersion").mapNotNull { key -> providers.gradleProperty(key).orNull?.let { "--$key=$it" } }) }
}

tasks.register<JavaExec>("runtimeConfigStatus") {
    group = "application"
    description = "worker나 DDL 없이 현재 설정/배포 guard의 read-only snapshot을 조회합니다."
    dependsOn("classes")
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "com.nori.ai.gateway.app.config.RuntimeConfigStatusCommand"
    val keys = listOf("activationRequestId", "runtimeConfigStatusMode", "runtimeConfigStatusRequestId",
        "runtimeConfigExpectedStage", "runtimeConfigExpectedImageDigest", "runtimeConfigDeploymentRequestId",
        "runtimeConfigExpectedGuardVersion", "runtimeConfigStatusOutput", "runtimeConfigNetworkOutput")
    doFirst { setArgs(keys.mapNotNull { key -> providers.gradleProperty(key).orNull?.let { "--$key=$it" } }) }
}

dependencies {
    implementation(project(":adapter:ai-gateway-object-storage-adapter"))
    implementation(project(":ai-gateway-core"))
    implementation(project(":adapter:ai-gateway-db-adapter"))
    implementation(project(":adapter:ai-gateway-inference-adapter"))
    implementation(project(":adapter:ai-gateway-source-support"))
    implementation(project(":adapter:ai-gateway-system-adapter"))
    implementation(project(":adapter:ai-gateway-loki-adapter"))
    implementation(project(":adapter:ai-gateway-tempo-adapter"))
    implementation(project(":adapter:ai-gateway-gitlab-adapter"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("io.opentelemetry:opentelemetry-sdk-logs")
    implementation("io.opentelemetry:opentelemetry-exporter-otlp")
    implementation("io.micrometer:micrometer-registry-otlp")
    implementation(platform(libs.otel.instrumentation.bom.alpha))
    implementation(libs.otel.logback)
    implementation(libs.nimbus.jose.jwt)
    implementation(libs.djl.tokenizers)
    add("integrationTestImplementation", libs.nimbus.jose.jwt)
    add("integrationTestImplementation", libs.protobuf)
    add("integrationTestImplementation", libs.json.schema.validator)
    testImplementation(libs.archunit)
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation(testFixtures(project(":adapter:ai-gateway-inference-adapter")))
    testImplementation(testFixtures(project(":adapter:ai-gateway-db-adapter")))
    testImplementation(testFixtures(project(":adapter:ai-gateway-system-adapter")))
    testImplementation(platform(libs.spring.ai.bom))
    testImplementation(libs.spring.ai.openai)
    testImplementation(libs.openai.java.okhttp)
    testImplementation("org.springframework:spring-jdbc")
    // 기존 TC 소비 계약을 실제 배포 SDK bytes로 확인하며 제품 runtime에는 포함하지 않습니다.
    testImplementation("com.nori.ai:ai-integration-spring-boot-starter:1.0.6") { isTransitive = false }
    testImplementation("org.springframework.kafka:spring-kafka")
    testImplementation("org.flywaydb:flyway-core")
    testImplementation(libs.nori.storage.starter)
    testImplementation("org.testcontainers:testcontainers-postgresql")
}

// 스키마 정본은 루트 flyway/sql 이다. SchemaVersionGuard 가 읽는 classpath 위치(db/migration/gateway)에 빌드 때 사본을 둔다.
tasks.named<ProcessResources>("processResources") {
    from(rootProject.file("flyway/sql")) { into("db/migration/gateway") }
}

tasks.register<Test>("currentModelWorkflowTest") {
    description = "현재 정본 모델과 실제 PG/worker/업무 HTTP의 다섯 Workflow를 확인합니다."
    group = "verification"
    dependsOn("integrationTestClasses")
    testClassesDirs = sourceSets["integrationTest"].output.classesDirs
    classpath = sourceSets["integrationTest"].runtimeClasspath
    filter.includeTestsMatching("com.nori.ai.gateway.app.job.CurrentModelWorkflowIT")
    filter.includeTestsMatching("com.nori.ai.gateway.app.golden.LlmGoldenClassificationTest")
    filter.includeTestsMatching("com.nori.ai.gateway.app.golden.LlmGoldenCompositionTest")
    // 대량 분류 평가는 세트 경로를 넘긴 실행에서만 동작하며 지정하지 않으면 건너뜁니다.
    filter.includeTestsMatching("com.nori.ai.gateway.app.golden.LlmClassificationEvaluationTest")
    for (key in listOf("aigw.classificationEvalSet", "aigw.classificationEvalReport", "aigw.classificationEvalOnly"))
        systemProperty(key, providers.gradleProperty(key).orElse("").get())
    val measurement = providers.gradleProperty("aigw.workflowMeasurementId").orElse("")
    inputs.file(rootProject.file("config/ai-gateway.yaml"))
    inputs.dir(rootProject.file("config/model-profiles"))
    inputs.dir(rootProject.file("modules/apps/ai-gateway-app/src/test/resources/fixtures"))
    inputs.property("measurementId", measurement)
    systemProperty("aigw.workflowMeasurementId", measurement.get())
    systemProperty("aigw.requireDocker", providers.gradleProperty("aigw.requireDocker").orElse("false").get())
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    doFirst { if (!measurement.get().matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))) throw GradleException("WORKFLOW_MEASUREMENT_ID_REQUIRED") }
}

tasks.withType<Test>().matching { it.name in setOf("integrationTest", "currentModelWorkflowTest") }.configureEach {
    val harnessArguments = objects.newInstance<HarnessJvmArguments>()
    harnessArguments.runtimeClasspath.from(sourceSets["integrationTest"].runtimeClasspath)
    harnessArguments.javaExecutable.set(javaLauncher.map { it.executablePath })
    harnessArguments.argumentFile.set(layout.buildDirectory.file("aigw/harness-jvm.args"))
    jvmArgumentProviders.add(harnessArguments)
    val pgImage = providers.environmentVariable("AIGW_PG_TEST_IMAGE").orElse("").get()
    inputs.property("aigw.pgTestImage", pgImage)
    systemProperty("aigw.pgTestImage", pgImage)
    // 시험 Flyway 는 루트 flyway/sql 을 filesystem 위치로 읽는다. 값은 aigw.rootDir 기준 상대 경로다.
    inputs.dir(rootProject.file("flyway/sql"))
    systemProperty("aigw.flyway.sql.dir", "flyway/sql")
    for ((key, path) in mapOf("pgBootstrapSha256" to "operations/postgres/bootstrap.sql")) {
        val source = rootProject.file(path)
        val digest = MessageDigest.getInstance("SHA-256").digest(source.readBytes()).joinToString("") { "%02x".format(it) }
        inputs.file(source)
        inputs.property("aigw.$key", digest)
        systemProperty("aigw.$key", digest)
    }
    doFirst {
        if (!pgImage.matches(Regex("[^\\s/@]+(?:/[^\\s/@]+)*:[^\\s/@:]+@sha256:[0-9a-f]{64}")))
            throw GradleException("고정된 PostgreSQL 시험 이미지가 필요합니다")
    }
}

abstract class HarnessJvmArguments : CommandLineArgumentProvider {
    @get:Classpath abstract val runtimeClasspath: ConfigurableFileCollection
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val javaExecutable: RegularFileProperty
    @get:Internal abstract val argumentFile: RegularFileProperty
    override fun asArguments(): Iterable<String> {
        val arguments = listOf("-Daigw.harness.classpath=${runtimeClasspath.asPath}",
            "-Daigw.harness.javaExe=${javaExecutable.get().asFile.absolutePath}")
        val file = argumentFile.get().asFile
        file.parentFile.mkdirs()
        file.writeText(arguments.joinToString("\n", postfix="\n") { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" }, Charsets.UTF_8)
        return listOf("@${file.absolutePath}")
    }
}

abstract class WriteRuntimeClasspath : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val artifacts: ConfigurableFileCollection
    @get:Input abstract val coordinates: ListProperty<String>
    @get:OutputFile abstract val outputFile: RegularFileProperty
    @TaskAction fun write() {
        val files = artifacts.files.associateBy { it.name }
        val lines = coordinates.get().map { entry ->
            val coordinate = entry.substringBefore('|')
            val file = files.getValue(entry.substringAfter('|'))
            val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
            val natives = if (file.extension == "jar") ZipFile(file).use { zip ->
                zip.entries().asSequence().filter { it.name.startsWith("native/lib/") && !it.isDirectory }.map { it.name }.sorted().toList()
            } else emptyList()
            "$coordinate sha256=$hash nativeResources=${natives.joinToString(",")}"
        }.sorted()
        outputFile.get().asFile.apply { parentFile.mkdirs(); writeText(lines.joinToString("\n", postfix="\n"), Charsets.UTF_8) }
    }
}

val writeRuntimeClasspath by tasks.registering(WriteRuntimeClasspath::class) {
    val runtime = configurations.runtimeClasspath
    artifacts.from(runtime)
    coordinates.set(provider { runtime.get().resolvedConfiguration.resolvedArtifacts.map { "${it.moduleVersion.id}|${it.file.name}" } })
    outputFile.set(layout.buildDirectory.file("aigw/runtime-classpath.txt"))
}
tasks.named<Test>("test") {
    // 실모델 opt-in과 고정 입력 변경을 UP-TO-DATE로 오인하지 않습니다. 결과 경로는 새 경로만 허용합니다.
    inputs.property("stage4.liveOutput", providers.environmentVariable("AIGW_STAGE4_LIVE_OUT").orElse(""))
    inputs.property("stage4.liveCases", providers.environmentVariable("AIGW_STAGE4_CASES").orElse(""))
    inputs.property("stage4.liveOnly", providers.environmentVariable("AIGW_STAGE4_ONLY").orElse(""))
    inputs.property("stage4.replay", providers.environmentVariable("AIGW_STAGE4_REPLAY").orElse(""))
    inputs.property("stage4.rawCurrent", providers.environmentVariable("AIGW_STAGE4_RAW_CURRENT").orElse(""))
    inputs.property("stage4.replayTypes", providers.environmentVariable("AIGW_STAGE4_REPLAY_TYPES").orElse(""))
    inputs.property("stage5.output", providers.environmentVariable("AIGW_STAGE5_OUTPUT").orElse(""))
    inputs.property("stage5.producers", providers.environmentVariable("AIGW_STAGE5_PRODUCERS").orElse(""))
    providers.environmentVariable("AIGW_STAGE5_PRODUCERS").orNull?.let { inputs.dir(it) }
    inputs.dir(rootProject.file("rag-documents/nori-tc/00.rag/user"))
    providers.environmentVariable("AIGW_STAGE4_REPLAY").orNull?.let { inputs.dir(it) }
    providers.environmentVariable("AIGW_STAGE4_CASES").orNull?.let { inputs.file(it) }
    // 기본 CI에서는 opt-in 회차를 skipped leaf로 만들지 않고 수집 대상에서 제외합니다.
    if (providers.environmentVariable("AIGW_STAGE4_LIVE_OUT").orNull.isNullOrBlank()) exclude("**/Stage4ActualResponseTest.class")
    dependsOn(writeRuntimeClasspath)
    dependsOn(":apps:ai-gateway-acceptance-cli:classes")
    inputs.file(writeRuntimeClasspath.flatMap { it.outputFile })
    systemProperty("aigw.runtimeClasspathFile", writeRuntimeClasspath.get().outputFile.get().asFile.absolutePath)
}
tasks.register<Copy>("syncRuntimeClasspathEvidence") {
    from(writeRuntimeClasspath.flatMap { it.outputFile })
    into(rootProject.layout.projectDirectory.dir("acceptance/results/gateway-foundation"))
}
