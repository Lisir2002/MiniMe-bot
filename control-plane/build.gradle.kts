plugins {
    kotlin("jvm") version "2.2.21"
    kotlin("plugin.serialization") version "2.2.21"
    application
}

group = "com.minibot"
version = "0.8.13"

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

application {
    mainClass.set("com.minibot.control.MainKt")
}

dependencies {
    implementation(project(":tool-api"))

    implementation("io.ktor:ktor-server-core-jvm:2.3.12")
    implementation("io.ktor:ktor-server-netty-jvm:2.3.12")
    implementation("io.ktor:ktor-server-content-negotiation-jvm:2.3.12")
    implementation("io.ktor:ktor-serialization-kotlinx-json-jvm:2.3.12")
    implementation("io.ktor:ktor-server-status-pages-jvm:2.3.12")
    implementation("io.ktor:ktor-server-call-logging-jvm:2.3.12")
    implementation("io.ktor:ktor-server-default-headers-jvm:2.3.12")
    implementation("io.ktor:ktor-server-forwarded-header-jvm:2.3.12")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")
    implementation("org.yaml:snakeyaml:2.2")

    implementation("com.zaxxer:HikariCP:5.1.0")
    implementation("org.postgresql:postgresql:42.7.4")
    implementation("org.flywaydb:flyway-core:9.22.3")

    implementation("com.github.docker-java:docker-java-core:3.4.1")
    implementation("com.github.docker-java:docker-java-transport-httpclient5:3.4.1")

    implementation("ch.qos.logback:logback-classic:1.5.12")

    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-server-test-host-jvm:2.3.12")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
}

// 与 App 共用同一份轮次协议、状态机与工具策略：源码目录直接挂进来，避免复制两份漂移。
kotlin.sourceSets["main"].kotlin.srcDir("../kernel/src/main/kotlin")

tasks.test {
    useJUnitPlatform()
}

// 云端提示词直接取本地 App 的内置片段，避免同一套规则在两端各维护一份。
tasks.processResources {
    from("../app/src/main/assets/prompts") {
        into("prompts/local")
        include("**/*.md")
    }
    // 版本号只留在 build.gradle.kts：打进资源后由 BuildInfo 读取，避免类里再硬编码一份。
    filesMatching("build-info.properties") {
        expand("version" to project.version.toString())
    }
}
