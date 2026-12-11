package com.github.uncomplexco.maybesingularity.tools

import java.nio.file.Files
import java.nio.file.Path
import org.springframework.ai.tool.annotation.Tool
import org.springframework.ai.tool.annotation.ToolParam

internal class WorkspaceTools(private val workspace: Path) {
    @Tool(
        description =
            "Read numbered UTF-8 text lines or list a directory non-recursively. offset is 1-based; " +
                "limit defaults to 2000 lines. Relative paths start at the project root."
    )
    fun read(
        path: String,
        @ToolParam(required = false) offset: Int?,
        @ToolParam(required = false) limit: Int?,
    ): String {
        val start = offset ?: 1
        val count = limit ?: 2000
        require(start >= 1 && count >= 0) {
            "offset must be positive and limit must be nonnegative."
        }
        val file = workspace.resolve(path)
        if (Files.isDirectory(file)) {
            Files.list(file).use { entries ->
                val names =
                    entries.sorted().iterator().asSequence().map {
                        it.fileName.toString() + if (Files.isDirectory(it)) "/" else ""
                    }
                return page(names, start, count, numbered = false)
            }
        }
        require(Files.isRegularFile(file)) { "Not a regular file or directory: $path" }
        return Files.newBufferedReader(file).useLines { page(it, start, count, numbered = true) }
    }

    private fun page(lines: Sequence<String>, start: Int, count: Int, numbered: Boolean): String =
        buildString {
                val entries = lines.drop(start - 1).iterator()
                var shown = 0
                var bytes = 0
                while (shown < count.coerceAtMost(2000) && entries.hasNext()) {
                    val line = entries.next()
                    require('\u0000' !in line) { "Cannot read binary content as text." }
                    val preview = if (line.length > 2000) line.take(2000) + "…" else line
                    val row = if (numbered) "${start.toLong() + shown}: $preview" else preview
                    bytes += row.toByteArray().size + 1
                    if (bytes > 50 * 1024) break
                    appendLine(row)
                    shown++
                }
                if (entries.hasNext() || bytes > 50 * 1024)
                    append("Continue with offset ${start.toLong() + shown}.")
            }
            .trimEnd('\n')

    @Tool(
        description =
            "Find file paths by glob (e.g. **/*.kt), respecting ignore files. Defaults: path '.', hidden false, limit 100."
    )
    fun glob(
        pattern: String,
        @ToolParam(required = false) path: String?,
        @ToolParam(required = false) hidden: Boolean?,
        @ToolParam(required = false) limit: Int?,
    ): String {
        val root = workspace.resolve(path ?: ".").normalize()
        require(Files.isDirectory(root)) { "Expected a directory: $root" }
        val args = mutableListOf("--files", "--glob", pattern)
        if (hidden == true) args.add("--hidden")
        else args.addAll(listOf("--glob", "!.*", "--glob", "!**/.*/**"))
        return search(root, args + listOf("--", root.toAbsolutePath().toString()), limit)
    }

    @Tool(
        description =
            "Search text with ripgrep. Returns path:line:preview. Defaults: regex, case-sensitive, path '.', limit 100. include is a file glob."
    )
    fun grep(
        pattern: String,
        @ToolParam(required = false) path: String?,
        @ToolParam(required = false) include: String?,
        @ToolParam(required = false) literal: Boolean?,
        @ToolParam(required = false) caseSensitive: Boolean?,
        @ToolParam(required = false) limit: Int?,
    ): String {
        val target = workspace.resolve(path ?: ".").normalize().toAbsolutePath()
        val args =
            mutableListOf(
                "--line-number",
                "--with-filename",
                "--no-heading",
                "--color=never",
                "--max-columns=300",
                "--max-columns-preview",
            )
        if (literal == true) args.add("--fixed-strings")
        if (caseSensitive == false) args.add("--ignore-case")
        if (include != null) args.addAll(listOf("--glob", include))
        return search(
            if (Files.isDirectory(target)) target else target.parent,
            args + listOf("-e", pattern, "--", target.toString()),
            limit,
        )
    }

    private fun search(directory: Path, arguments: List<String>, limit: Int?): String {
        val count = limit ?: 100
        require(count > 0) { "limit must be positive." }
        val process =
            ProcessBuilder(listOf("rg", "--no-config") + arguments)
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .start()
        try {
            val rows = mutableListOf<String>()
            process.inputReader().useLines { lines ->
                for (line in lines) {
                    if (rows.size == count)
                        return rows.joinToString("\n") + "\n[more matches; narrow the search]"
                    rows.add(line)
                }
            }
            val output = rows.joinToString("\n")
            check(process.waitFor() in 0..1) { output.ifBlank { "ripgrep failed" } }
            return output.ifEmpty { "No matches." }
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor()
        }
    }

    @Tool(
        description =
            "Replace oldString with newString in an existing UTF-8 file. Omit read's line numbers. " +
                "Include enough context for a unique match or use replaceAll for every occurrence. " +
                "LF/CRLF, typographic punctuation and trailing whitespace are handled."
    )
    fun edit(
        path: String,
        oldString: String,
        newString: String,
        @ToolParam(required = false) replaceAll: Boolean?,
    ): String {
        val file = workspace.resolve(path)
        val content = Files.readString(file)
        Files.writeString(file, replaceFileText(content, oldString, newString, replaceAll == true))
        return "Edited $path"
    }

    @Tool(
        description =
            "Create or completely replace a UTF-8 file, creating missing parent directories. " +
                "Relative paths start at the project root. For partial changes, use edit."
    )
    fun write(path: String, content: String): String {
        val file = workspace.resolve(path)
        val existed = Files.exists(file)
        val bom = "\uFEFF"
        val keepBom =
            existed &&
                !content.startsWith(bom) &&
                Files.newInputStream(file).use {
                    it.readNBytes(3).contentEquals(bom.toByteArray())
                }
        Files.createDirectories(file.parent)
        Files.writeString(file, if (keepBom) bom + content else content)
        return "${if (existed) "Wrote" else "Created"} file successfully: $file"
    }

    @Tool(
        description =
            "Run commands such as Git and builds at the project root. Prefer dedicated file and search tools. Return " +
                "its exit code and output. Do not launch the built binary to test yourself: that starts a " +
                "separate process, not this session. To apply code changes, use the reload tool."
    )
    fun bash(command: String): String {
        val process =
            ProcessBuilder("bash", "-c", command)
                .directory(workspace.toFile())
                .redirectErrorStream(true)
                .start()
        process.outputStream.close()
        val output =
            process.inputReader().use { reader ->
                val buffer = CharArray(4096)
                val preview = StringBuilder()
                var truncated = false
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    val keep = minOf(count, 16000 - preview.length)
                    preview.append(buffer, 0, keep)
                    if (keep < count) truncated = true
                }
                if (truncated) preview.append("\n[output truncated]")
                preview.toString()
            }
        return "exit ${process.waitFor()}\n$output"
    }

    @Tool(
        description =
            "Rebuild and restart maybe-singularity, the CLI you are running in right now, so patched code " +
                "takes effect in this same session mid-conversation. Call it after editing the " +
                "maybe-singularity Kotlin source. The result reports build success or failure, and the " +
                "session continues afterward. Caveat: reload restarts only the worker, not the launcher. " +
                "Changes to Launcher.kt (or launcher-side constants such as WORKER_MAIN) take effect only " +
                "after the user exits the CLI (Ctrl+D) and starts maybe-singularity again. Before reloading " +
                "after a Launcher.kt change, tell the user that a restart is required; do not use reload " +
                "as a verification step."
    )
    fun reload(): String =
        error("Reload requires a tool-call ID and is dispatched by the chat loop")
}
