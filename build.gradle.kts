import net.ltgt.gradle.errorprone.CheckSeverity
import net.ltgt.gradle.errorprone.errorprone

plugins {
    java
    jacoco
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.spring.dependency.management)
    alias(libs.plugins.spotless)
    alias(libs.plugins.errorprone)
    alias(libs.plugins.gatling)
}

group = "io.github.crowbett"
// Releases pass the version from their tag (see .github/workflows/release.yml); local builds are snapshots.
version = providers.gradleProperty("releaseVersion").getOrElse("0.1.0-SNAPSHOT")
description = "Payment gateway in front of the settle ledger"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

dependencyManagement {
    imports {
        mavenBom(
            libs.spring.modulith.bom
                .get()
                .toString(),
        )
    }
}

// The card provider simulator's runnable jar, which the integration tests build into a container image.
val simulator: Configuration =
    configurations.create("simulator") {
        isCanBeConsumed = false
    }

dependencies {
    simulator(project(path = ":simulator", configuration = "bootArchive"))
    implementation(libs.resilience4j.circuitbreaker)
    implementation(libs.resilience4j.retry)
    compileOnly(libs.jsr305)
    testCompileOnly(libs.jsr305)
    testImplementation(project(":verifier"))
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-kafka")
    implementation("org.springframework.boot:spring-boot-starter-opentelemetry")
    implementation("org.springframework.boot:spring-boot-starter-restclient")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-security-oauth2-client")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation("org.apache.httpcomponents.client5:httpclient5")
    implementation("tools.jackson.dataformat:jackson-dataformat-csv")
    implementation("org.springframework.modulith:spring-modulith-starter-core")
    developmentOnly("org.springframework.boot:spring-boot-docker-compose")
    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-starter-security-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.springframework.modulith:spring-modulith-starter-test")
    testImplementation("io.opentelemetry:opentelemetry-sdk-testing")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-kafka")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-toxiproxy")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    gatlingImplementation("tools.jackson.core:jackson-databind")

    errorprone(libs.errorprone.core)
    errorprone(libs.nullaway)
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = 25
    options.compilerArgs.addAll(listOf("-parameters", "-Xlint:all,-processing,-serial", "-Werror"))
    options.errorprone {
        disableWarningsInGeneratedCode = true
        check("NullAway", if (name == "compileJava") CheckSeverity.ERROR else CheckSeverity.OFF)
        option("NullAway:OnlyNullMarked", "true")
        option("NullAway:JSpecifyMode", "true")
    }
}

/** Tells the integration tests where the simulator's jar is, and makes them rerun when it changes. */
abstract class SimulatorJar : CommandLineArgumentProvider {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val jar: ConfigurableFileCollection

    override fun asArguments() = listOf("-Dtender.simulator.jar=" + jar.singleFile.absolutePath)
}

val simulatorJar = objects.newInstance<SimulatorJar>().apply { jar.from(simulator) }

tasks.test {
    useJUnitPlatform()
    jvmArgs("-XX:+EnableDynamicAgentLoading", "-Xshare:off")
    jvmArgumentProviders.add(simulatorJar)
    finalizedBy(tasks.jacocoTestReport)
}

tasks.named<JavaExec>("bootTestRun") {
    jvmArgumentProviders.add(simulatorJar)
}

// ./gradlew bootBuildImage builds tender:latest with Cloud Native Buildpacks; compose.yaml runs it with --profile stack.
tasks.bootBuildImage {
    imageName = "tender"
    // Links an image pushed to GitHub's container registry to this repository.
    environment.put("BP_OCI_SOURCE", "https://github.com/crowbett/tender")
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required = true
        html.required = true
    }
}

spotless {
    java {
        palantirJavaFormat(
            libs.versions.palantir.java.format
                .get(),
        )
        removeUnusedImports()
        formatAnnotations()
        trimTrailingWhitespace()
        endWithNewline()
    }
    kotlinGradle {
        target("*.gradle.kts")
        ktlint()
    }
}

tasks.check {
    dependsOn(tasks.spotlessCheck)
    // The load test runs only by hand (./gradlew gatlingRun against the compose stack), but must always compile.
    dependsOn(tasks.named("gatlingClasses"))
}
