import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// Runs the relay on a TCP port of the desktop, for interop tests:
//   gradlew :relay-core:runDevServer --args="--port 28900"
tasks.register<JavaExec>("runDevServer") {
    group = "application"
    description = "Runs the ATether relay on a local TCP port (auto-approves pairing)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("io.github.myungjoo.atether.relay.jvm.DevServerKt")
    standardInput = System.`in`
}
