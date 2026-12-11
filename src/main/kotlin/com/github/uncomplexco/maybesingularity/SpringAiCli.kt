package com.github.uncomplexco.maybesingularity

import com.github.uncomplexco.maybesingularity.tools.WorkspaceTools
import java.io.ByteArrayOutputStream
import java.io.FileDescriptor
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess
import org.jline.reader.EndOfFileException
import org.jline.reader.LineReader
import org.jline.reader.LineReaderBuilder
import org.jline.reader.UserInterruptException
import org.jline.terminal.Terminal
import org.jline.terminal.TerminalBuilder
import org.jline.utils.AttributedString
import org.jline.utils.AttributedStyle
import org.jline.utils.InfoCmp.Capability.clr_eol
import org.jline.utils.InfoCmp.Capability.cursor_invisible
import org.jline.utils.InfoCmp.Capability.cursor_visible
import org.springframework.ai.openai.OpenAiChatModel
import org.springframework.ai.openai.OpenAiChatOptions
import org.springframework.ai.support.ToolCallbacks
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.core.env.StandardEnvironment
import tools.jackson.databind.json.JsonMapper

private const val API_KEY_PROPERTY = "adapters.open-router.api-key"
private const val DEFAULT_MODEL = "anthropic/claude-haiku-5.5"
private const val OPENROUTER_URL = "https://openrouter.ai/api/v1"
private val accent = AttributedStyle.BOLD.foreground(AttributedStyle.CYAN)

fun main() {
    val handoffDirectory = System.getenv("SPRING_AI_HANDOFF_DIR")
    val environment = StandardEnvironment()
    ConfigDataEnvironmentPostProcessor.applyTo(environment)
    val apiKey = Binder.get(environment).bind(API_KEY_PROPERTY, String::class.java).orElse(null)
    if (apiKey.isNullOrBlank()) {
        System.err.println("Set $API_KEY_PROPERTY before running maybe-singularity.")
        exitProcess(1)
    }

    val model = System.getenv("OPENROUTER_MODEL") ?: DEFAULT_MODEL
    val tools = ToolCallbacks.from(WorkspaceTools(Path.of(System.getenv("SPRING_AI_WORKSPACE"))))
    val chatModel =
        OpenAiChatModel.builder()
            .options(
                OpenAiChatOptions.builder()
                    .apiKey(apiKey)
                    .baseUrl(OPENROUTER_URL)
                    .model(model)
                    .build()
            )
            .build()
    val chat =
        ReloadableChat(
            chatModel,
            tools,
            Path.of(handoffDirectory),
            System.getenv("SPRING_AI_ATTEMPT"),
            conversationFile(),
        )
    val result = System.getenv("SPRING_AI_RELOAD_RESULT").orEmpty()
    try {
        if (System.console()?.isTerminal() == true) {
            runTerminalChat(chat, model, result)
        } else {
            val out = PipeOutput()
            if (result.isNotEmpty()) {
                chat.resume(result, out)
                println()
            }
            FileInputStream(FileDescriptor.`in`).use { input ->
                for (line in chatLines { readPipeLine(input) }) {
                    out.lineOpen = false
                    chat.reply(line, out)
                    println()
                }
            }
        }
    } catch (_: ReloadRequested) {
        exitProcess(RELOAD_EXIT)
    }
}

// Buffered input can consume the next turn before the replacement JVM inherits stdin.
private fun readPipeLine(input: FileInputStream): String? {
    val bytes = ByteArrayOutputStream()
    while (true) {
        when (val byte = input.read()) {
            -1 -> if (bytes.size() == 0) return null else break
            10 -> break
            else -> bytes.write(byte)
        }
    }
    return bytes.toString(Charsets.UTF_8).removeSuffix("\r")
}

private fun runTerminalChat(chat: ReloadableChat, model: String, result: String) {
    TerminalBuilder.terminal().use { terminal ->
        // Outside the launcher session directory, so it survives reloads and supervisor restarts.
        val historyFile = stateDirectory().resolve("history")
        val reader =
            LineReaderBuilder.builder()
                .terminal(terminal)
                .variable(LineReader.HISTORY_FILE, historyFile)
                .build()
        importLegacyHistory(reader, historyFile)
        // A reload resumes the same session, so the banner is shown only on a fresh start.
        if (result.isEmpty()) printHeader(terminal, model)
        val prompt = AttributedString("› ", accent).toAnsi(terminal)
        if (result.isNotEmpty()) {
            showReply(terminal) { out -> chat.resume(result, out) }
        }

        val lines = chatLines {
            try {
                terminal.puts(cursor_visible)
                reader.readLine("\n$prompt")
            } catch (_: UserInterruptException) {
                ""
            } catch (_: EndOfFileException) {
                null
            }
        }
        for (line in lines) {
            showReply(terminal) { out -> chat.reply(line, out) }
        }
        terminal.puts(cursor_visible)
    }
}

private fun printHeader(terminal: Terminal, model: String) {
    val output = terminal.writer()
    val title = AttributedString("⟁ MAYBE-SINGULARITY // SELF-EDITING AGENT", accent)
    val details = listOf("model:    $model", "provider: OpenRouter").map(::AttributedString)
    val contentWidth = (listOf(title) + details).maxOf { it.columnLength(terminal) }.coerceAtLeast(24)
    val width = minOf(terminal.columns - 5, contentWidth)

    output.println()
    if (width >= 24) {
        val rule = "─".repeat(width + 2)
        output.println("╭$rule╮")
        for (row in listOf(title) + details) {
            val visible =
                if (row.columnLength(terminal) <= width) row
                else AttributedString("${row.columnSubSequence(terminal, 0, width - 1)}…")
            val padding = " ".repeat(width - visible.columnLength(terminal))
            output.println("│ ${visible.toAnsi(terminal)}$padding │")
        }
        output.println("╰$rule╯")
    } else {
        output.println(title.toAnsi(terminal))
        details.forEach { output.println(it.toAnsi(terminal)) }
    }
    output.println("  ↑/↓ history · Ctrl+C clear · Ctrl+D exit")
    output.flush()
}

private class PipeOutput : ChatOutput {
    var lineOpen = false

    override fun text(chunk: String) {
        if (chunk.isEmpty()) return
        print(chunk)
        System.out.flush()
        lineOpen = !chunk.endsWith("\n")
    }

    override fun toolCall(name: String, arguments: String) {
        if (lineOpen) println()
        println("  ⤷ $name $arguments")
        lineOpen = false
    }

    override fun notice(text: String, isError: Boolean) {
        if (lineOpen) println()
        println("  ${if (isError) "✗" else "↻"} $text")
        lineOpen = false
    }
}

private val spinnerFrames = listOf("⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏")

private fun showReply(terminal: Terminal, reply: (ChatOutput) -> Unit) {
    val output = terminal.writer()
    val marker = AttributedString("• ", accent).toAnsi(terminal)
    val canAnimate = terminal.getStringCapability(clr_eol) != null && terminal.columns > 11
    val lock = Any()
    terminal.puts(cursor_invisible)

    // Everything below runs under `lock`, because the spinner thread also writes to the terminal.
    var spinning = false // spinner should be shown until the reply finishes
    var spinnerDrawn = false // spinner text currently sits at the cursor
    var frame = 0
    var lineOpen = false // cursor sits mid-line
    var hasText = false // a "• " marker is open for the current text block

    fun eraseSpinner() {
        if (spinnerDrawn) {
            output.print('\r')
            terminal.puts(clr_eol)
            spinnerDrawn = false
        }
    }

    fun drawSpinner() {
        if (!spinning || !canAnimate) return
        output.print('\r')
        terminal.puts(clr_eol)
        output.print(AttributedString("${spinnerFrames[frame]} thinking", accent).toAnsi(terminal))
        output.flush()
        spinnerDrawn = true
    }

    fun closeLine() {
        if (lineOpen) {
            output.println()
            lineOpen = false
        }
    }

    // Writes content above the spinner, then redraws the spinner on the line below it.
    fun emit(block: () -> Unit) =
        synchronized(lock) {
            eraseSpinner()
            block()
            closeLine()
            drawSpinner()
            output.flush()
        }

    synchronized(lock) {
        spinning = true
        drawSpinner()
    }
    val spinner =
        if (canAnimate) {
            Thread {
                    try {
                        while (true) {
                            Thread.sleep(80)
                            synchronized(lock) {
                                frame = (frame + 1) % spinnerFrames.size
                                drawSpinner()
                            }
                        }
                    } catch (_: InterruptedException) {
                        // Stopped in finally.
                    }
                }
                .apply {
                    isDaemon = true
                    start()
                }
        } else {
            null
        }

    try {
        reply(
            object : ChatOutput {
                override fun text(chunk: String) {
                    if (chunk.isEmpty()) return
                    emit {
                        if (!hasText) {
                            closeLine()
                            output.println() // blank line so each reply starts on a new line
                            output.print(marker)
                            hasText = true
                        }
                        output.print(chunk)
                        lineOpen = !chunk.endsWith("\n")
                    }
                }

                override fun toolCall(name: String, arguments: String) {
                    emit {
                        closeLine()
                        if (name == "reload") {
                            // Reload replaces the process, so the blank line after is printed here.
                            output.println()
                            output.println(
                                AttributedString("  ⟳ reloading…", accent).toAnsi(terminal)
                            )
                            output.println()
                        } else {
                            output.println("  ⤷ $name $arguments")
                        }
                        hasText = false
                    }
                }

                override fun notice(text: String, isError: Boolean) {
                    emit {
                        closeLine()
                        val style =
                            if (isError) AttributedStyle.DEFAULT.foreground(AttributedStyle.RED)
                            else AttributedStyle.DEFAULT.faint()
                        val glyph = if (isError) "✗" else "↻"
                        output.println(AttributedString("  $glyph $text", style).toAnsi(terminal))
                        hasText = false
                    }
                }
            }
        )
    } finally {
        synchronized(lock) {
            spinning = false
            eraseSpinner()
            closeLine()
            output.flush()
        }
        spinner?.interrupt()
        spinner?.join()
    }
}

private fun stateDirectory(): Path {
    val stateHome =
        System.getenv("XDG_STATE_HOME")?.takeIf { it.isNotBlank() }?.let(Path::of)
            ?: Path.of(System.getProperty("user.home"), ".local", "state")
    return stateHome.resolve("maybe-singularity")
}

// Whole conversation (system, user, assistant, tool calls and results). Resumed on every start.
private fun conversationFile(): Path = stateDirectory().resolve("conversation.jsonl")

private fun importLegacyHistory(reader: LineReader, file: Path) {
    val legacy = file.resolveSibling("history.jsonl")
    if (Files.exists(file) || !Files.isRegularFile(legacy)) return
    val json = JsonMapper.builder().build()
    reader.history.attach(reader)
    reader.unsetOpt(LineReader.Option.HISTORY_INCREMENTAL)
    Files.newBufferedReader(legacy).useLines { lines ->
        lines.filter(String::isNotBlank).forEach {
            reader.history.add(json.readTree(it).get("text").asString())
        }
    }
    reader.history.save()
    reader.setOpt(LineReader.Option.HISTORY_INCREMENTAL)
}

private fun chatLines(readLine: () -> String?) =
    generateSequence(readLine).filter(String::isNotBlank)
