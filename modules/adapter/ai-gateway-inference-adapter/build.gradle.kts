plugins { `java-library`; `java-test-fixtures` }
dependencies {
    implementation(project(":ai-gateway-core"))
    implementation("org.springframework:spring-web")
    implementation("io.micrometer:micrometer-core")
    implementation("com.fasterxml.jackson.core:jackson-databind")
    implementation(platform(libs.spring.ai.bom))
    implementation(libs.spring.ai.openai)
    implementation(libs.djl.tokenizers)
    implementation("org.springframework.boot:spring-boot-starter-kafka")
    implementation(libs.nori.storage.starter)
    implementation(platform(libs.awssdk.bom))
    implementation("software.amazon.awssdk:s3")
    testFixturesImplementation(enforcedPlatform(libs.testcontainers.bom))
    testFixturesImplementation(platform(libs.spring.boot.bom))
    testFixturesImplementation("org.testcontainers:testcontainers")
    testFixturesImplementation(libs.junit.jupiter)
    testImplementation(testFixtures(project(":adapter:ai-gateway-inference-adapter")))
    testImplementation("org.testcontainers:testcontainers")
    testImplementation(libs.djl.tokenizers)
    testImplementation("io.micrometer:micrometer-core")
}

// 앱이 쓰는 tokenizer 자료도 시험 입력 지문에 포함합니다(Source 선언은 gitlab adapter 시험으로 옮김).
sourceSets.test {
    resources.srcDir(rootProject.file("modules/apps/ai-gateway-app/src/main/resources"))
    resources.include("tokenizer/**")
}

tasks.named<Test>("integrationTest") {
    exclude("**/EarlyServingSuitabilityIT.class")
    systemProperty("ai.djl.offline", "true")
    val tokenizer = file("src/integrationTest/resources/tokenizer/official/qwen3-4b-thinking-2507.tokenizer.json")
    inputs.file(tokenizer)
    systemProperty("aigw.tokenizerFile", tokenizer.absolutePath)
    systemProperty("aigw.harness.classpath", sourceSets["integrationTest"].runtimeClasspath.asPath)
    systemProperty("aigw.tokenizerSha256", file("src/integrationTest/resources/tokenizer/official/qwen3-4b-thinking-2507.tokenizer.json.sha256").readText().trim().substringBefore(' '))
}

tasks.register<Test>("servingIntegrationTest") {
    description = "명시한 유형의 실제 모델 계약 또는 원격 동시성 적합성을 확인합니다."
    group = "verification"
    dependsOn("integrationTestClasses")
    testClassesDirs = sourceSets["integrationTest"].output.classesDirs
    classpath = sourceSets["integrationTest"].runtimeClasspath
    filter.includeTestsMatching("com.nori.ai.gateway.integration.inference.EarlyServingSuitabilityIT")
    systemProperty("ai.djl.offline", "true")
}
