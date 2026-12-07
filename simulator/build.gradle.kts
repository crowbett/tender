import net.ltgt.gradle.errorprone.CheckSeverity
import net.ltgt.gradle.errorprone.errorprone

// A card provider simulator: authorises, captures, voids and refunds test cards over HTTP, signs its callbacks, cuts
// settlement files, and can be told to be slow, fail, time out after acting, call back twice or misreport a card in a
// settlement file. Tender's integration tests run it as a container built from this jar; it is never deployed.
// The root project puts these plugins on the classpath, at the versions in gradle/libs.versions.toml.
plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
    id("com.diffplug.spotless")
    id("net.ltgt.errorprone")
}

group = "io.github.crowbett"
version = "0.1.0-SNAPSHOT"
description = "Card provider simulator for tender's tests"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-restclient")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("tools.jackson.dataformat:jackson-dataformat-csv")

    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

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

tasks.test {
    useJUnitPlatform()
    jvmArgs("-XX:+EnableDynamicAgentLoading", "-Xshare:off")
}

// Tender's tests copy the runnable jar into an image; a plain jar beside it would only confuse which one to use.
tasks.jar {
    enabled = false
}

val bootArchive: Configuration =
    configurations.create("bootArchive") {
        isCanBeResolved = false
    }

artifacts {
    add(bootArchive.name, tasks.bootJar)
}

// ./gradlew :simulator:bootBuildImage builds cardsim:latest for compose.yaml's stack profile.
tasks.bootBuildImage {
    imageName = "cardsim"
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
}
