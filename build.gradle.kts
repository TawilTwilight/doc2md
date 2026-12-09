import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.21"
    // 供独立 JVM 消费者验证坐标及传递依赖。
    `maven-publish`
}

group = "docx2md"
version = "0.1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

dependencies {
    implementation("net.sf.kxml:kxml2:2.3.0")

    testImplementation("junit:junit:4.13.2")
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        // 使用较新的 JDK 构建时，仍只允许调用 Java 17 的 API。
        freeCompilerArgs.add("-Xjdk-release=17")
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
}

tasks.withType<Jar>().configureEach {
    from(layout.projectDirectory.file("LICENSE")) {
        into("META-INF")
    }
}

publishing {
    publications {
        create<MavenPublication>("library") {
            from(components["java"])
            pom {
                name.set("docx2md")
                description.set("Streaming DOCX to Markdown on the JVM")
                licenses {
                    license {
                        name.set("Apache License, Version 2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0")
                    }
                }
            }
        }
    }
    repositories {
        maven {
            name = "build"
            url = layout.buildDirectory.dir("repository").get().asFile.toURI()
        }
    }
}

tasks.test {
    useJUnit()
    // 将 UPDATE_SNAPSHOTS 传给测试 JVM。
    systemProperty("docx2md.updateSnapshots", System.getenv("UPDATE_SNAPSHOTS") ?: "false")
    testLogging {
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

/**
 * 真实语料输出快照：
 *   ./gradlew snapshot -Psources=baseline/sources.tsv -Pout=baseline/v0
 * 清单由 tools/snapshot/collect_samples.py 生成（只登记路径，不复制文件）。
 */
tasks.register<JavaExec>("snapshot") {
    group = "verification"
    description = "对真实语料生成 docx→md 输出快照（逐字节归因基线）"
    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("docx2md.tools.SnapshotCliKt")
    val sources = project.findProperty("sources")?.toString()
    val out = project.findProperty("out")?.toString()
    val inferHeadings = project.findProperty("inferHeadings")?.toString()
    val profile = project.findProperty("profile")?.toString() ?: "default"
    val allowErrors = project.findProperty("allowErrors")?.toString()
    doFirst {
        require(sources != null && out != null) {
            "用法：./gradlew snapshot -Psources=<清单.tsv> -Pout=<输出目录>"
        }
    }
    args("--sources", sources ?: "", "--out", out ?: "", "--profile", profile)
    if (inferHeadings != null) args("--infer-headings", inferHeadings)
    if (allowErrors != null) args("--allow-errors", allowErrors)
}
