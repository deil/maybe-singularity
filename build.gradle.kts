plugins {
    application
    kotlin("jvm") version "2.3.21"
}

group = "com.github.uncomplexco.maybesingularity"
version = "0.1.0"

repositories {
    mavenCentral()
}

java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }

kotlin { compilerOptions { javaParameters = true } }

dependencies {
    implementation("org.springframework.experimental.ai:spring-ai-agent-checkpoint:0.8.0")
    implementation("org.springframework.experimental.ai:spring-ai-agent-session:0.8.0")
    implementation("org.springframework.ai:spring-ai-openai:2.1.0")
    implementation("org.springframework.boot:spring-boot:4.2.0")
    implementation(kotlin("reflect"))
    implementation("org.jline:jline-reader:4.7.1")
    runtimeOnly("org.jline:jline-terminal-ffm:4.7.1")
    runtimeOnly("org.slf4j:slf4j-jdk14:2.0.18")
}

application {
    mainClass = "com.github.uncomplexco.maybesingularity.LauncherKt"
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

tasks.named<JavaExec>("run") {
    dependsOn(tasks.installDist)
    standardInput = System.`in`
}

tasks.installDist {
    providers.gradleProperty("reloadInstallDir").orNull?.let { into(it) }
}
