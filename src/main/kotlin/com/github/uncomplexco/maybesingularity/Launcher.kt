package com.github.uncomplexco.maybesingularity

import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import kotlin.io.path.name
import kotlin.system.exitProcess
import tools.jackson.databind.json.JsonMapper

private const val WORKER_MAIN = "com.github.uncomplexco.maybesingularity.SpringAiCliKt"
internal const val RELOAD_EXIT = 75

fun main() {
    val root =
        generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .firstOrNull {
                Files.isRegularFile(it.resolve("settings.gradle.kts")) &&
                    Files.isRegularFile(it.resolve("gradlew"))
            }
            ?: error("Run maybe-singularity from its source checkout")
    val appJar = Path.of(LauncherBootstrap::class.java.protectionDomain.codeSource.location.toURI())
    val libs =
        if (Files.isRegularFile(appJar)) appJar.parent
        else root.resolve("build/install/maybe-singularity/lib")
    exitProcess(LauncherBootstrap.start(root, libs))
}

// Loaded from the session snapshot by LauncherBootstrap.
fun supervise(root: Path, session: Path): Int {
    val json = JsonMapper.builder().build()
    val initial = session.resolve("initial")
    var current = initial
    var candidate: Path? = null
    var result = ""
    var attempt = 0
    while (true) {
        attempt++
        val ack = session.resolve("accepted-$attempt.json")
        val status =
            try {
                launchWorker(
                    candidate ?: current,
                    root,
                    session,
                    attempt,
                    result,
                    ack,
                    candidate != null,
                )
            } catch (failure: IOException) {
                if (candidate == null) throw failure
                result =
                    json.writeValueAsString(
                        mapOf(
                            "status" to "failed",
                            "phase" to "startup",
                            "error" to failure.message,
                        )
                    )
                candidate.toFile().deleteRecursively()
                candidate = null
                continue
            }
        candidate?.let {
            // The supervisor also uses the initial distribution until the session ends.
            if (current != initial) current.toFile().deleteRecursively()
            current = it
        }
        Files.deleteIfExists(ack)
        val handoff = session.resolve("handoff-$attempt.json")
        if (status != RELOAD_EXIT || !Files.exists(handoff)) return status
        Files.move(handoff, session.resolve("handoff.json"), REPLACE_EXISTING)

        val next = session.resolve("build-$attempt")
        try {
            compileCandidate(root, session, next)
            result =
                json.writeValueAsString(mapOf("status" to "reloaded", "build" to buildId(next)))
            candidate = next
        } catch (failure: IOException) {
            next.toFile().deleteRecursively()
            result =
                json.writeValueAsString(
                    mapOf("status" to "failed", "phase" to "compile", "error" to failure.message)
                )
            candidate = null
        }
    }
}

private fun launchWorker(
    dist: Path,
    root: Path,
    session: Path,
    attempt: Int,
    result: String,
    ack: Path,
    verify: Boolean,
): Int {
    val java = Path.of(System.getProperty("java.home"), "bin/java")
    val properties =
        System.getProperties()
            .stringPropertyNames()
            .filter { it.startsWith("spring.") || it.startsWith("adapters.open-router.") }
            .map { "-D$it=${System.getProperty(it)}" }
    val command =
        listOf(java.toString(), "--enable-native-access=ALL-UNNAMED") +
            properties +
            listOf("-cp", dist.resolve("lib/*").toString(), WORKER_MAIN)
    val builder = ProcessBuilder(command).directory(root.toFile()).inheritIO()
    builder.environment().apply {
        put("SPRING_AI_WORKSPACE", root.toString())
        put("SPRING_AI_HANDOFF_DIR", session.toString())
        put("SPRING_AI_ATTEMPT", attempt.toString())
        put("SPRING_AI_RELOAD_RESULT", result)
    }
    val worker = builder.start()
    try {
        if (verify) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (!Files.exists(ack)) {
                if (worker.waitFor(50, TimeUnit.MILLISECONDS) && !Files.exists(ack)) {
                    throw IOException(
                        "Worker exited with status ${worker.exitValue()} before accepting the reload"
                    )
                }
                if (System.nanoTime() >= deadline && !Files.exists(ack)) {
                    throw IOException("Worker did not accept the reload within 30 seconds")
                }
            }
        }
        return worker.waitFor()
    } finally {
        if (worker.isAlive) worker.destroyForcibly().waitFor()
    }
}

private fun compileCandidate(root: Path, session: Path, candidate: Path) {
    val log = session.resolve("compile.log").toFile()
    val spinning = System.console()?.isTerminal() == true
    val stop = java.util.concurrent.atomic.AtomicBoolean(false)
    val animation =
        if (spinning) {
            Thread {
                    val frames = listOf("⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏")
                    var tick = 0
                    while (!stop.get()) {
                        System.err.print(
                            "\r\u001B[2K\u001B[1;36m${frames[tick % frames.size]} building…\u001B[0m"
                        )
                        System.err.flush()
                        tick++
                        Thread.sleep(80)
                    }
                    System.err.print("\r\u001B[2K")
                    System.err.flush()
                }
                .apply {
                    isDaemon = true
                    start()
                }
        } else {
            null
        }
    val build =
        ProcessBuilder(
                root.resolve("gradlew").toString(),
                "installDist",
                "--console=plain",
                "-PreloadInstallDir=$candidate",
                "--project-cache-dir",
                session.resolve("gradle").toString(),
            )
            .directory(root.toFile())
            .redirectErrorStream(true)
            .redirectOutput(log)
            .start()
    build.outputStream.close()
    val exit = build.waitFor()
    stop.set(true)
    animation?.join()
    if (exit != 0) {
        val diagnostic =
            RandomAccessFile(log, "r").use {
                val tail = ByteArray(minOf(it.length(), 6000L).toInt())
                it.seek(it.length() - tail.size)
                it.readFully(tail)
                tail.toString(Charsets.UTF_8)
            }
        throw IOException(diagnostic)
    }
}

private fun buildId(dist: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newDirectoryStream(dist.resolve("lib"), "*.jar").use { jars ->
        for (jar in jars.sortedBy { it.name }) {
            digest.update(jar.name.toByteArray())
            java.security.DigestInputStream(Files.newInputStream(jar), digest).use {
                it.transferTo(java.io.OutputStream.nullOutputStream())
            }
        }
    }
    return HexFormat.of().formatHex(digest.digest(), 0, 8)
}
