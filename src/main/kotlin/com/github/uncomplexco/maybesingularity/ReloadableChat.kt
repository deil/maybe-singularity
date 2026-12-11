package com.github.uncomplexco.maybesingularity

import java.nio.file.Path
import org.springframework.ai.agent.AgentRunResult
import org.springframework.ai.agent.InteractionRequiredException
import org.springframework.ai.agent.RunException
import org.springframework.ai.agent.RunIdentification
import org.springframework.ai.agent.checkpoint.CheckpointFeature
import org.springframework.ai.agent.checkpoint.FileCheckpointStore
import org.springframework.ai.agent.graph.ModelGraphAgent
import org.springframework.ai.agent.graph.builtins.ToolCallLoop
import org.springframework.ai.agent.model.ModelCallInterceptor
import org.springframework.ai.agent.session.SessionFeature
import org.springframework.ai.agent.tools.ToolCallInterceptor
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.session.CreateSessionRequest
import org.springframework.ai.session.DefaultSessionService
import org.springframework.ai.session.InMemorySessionRepository
import org.springframework.ai.tool.ToolCallback
import tools.jackson.databind.json.JsonMapper

internal class ReloadRequested : RuntimeException(null, null, false, false)

internal interface ChatOutput {
    fun text(chunk: String)

    fun toolCall(name: String, arguments: String)

    fun notice(text: String, isError: Boolean)
}

private const val SESSION = "console"
private const val SYSTEM_PROMPT =
    "You are the maybe-singularity CLI. Your Kotlin source and build file are in the tools' " +
        "working directory. Use glob to find files, grep to search contents, read to inspect files or " +
        "directories, edit for targeted changes, and write for new files or full replacements. " +
        "Use bash for Git, builds, and operations the dedicated tools cannot perform. " +
        "After implementing a requested " +
        "change, call reload to build and run it. Inspect the result before claiming success."

internal class ReloadableChat(
    private val model: ChatModel,
    private val callbacks: Array<ToolCallback>,
    directory: Path,
    attempt: String,
    conversation: Path,
) {
    private val history = ConversationFile(conversation)
    private val checkpoints = FileCheckpointStore(directory.resolve("checkpoints").toFile())
    private val reload = ReloadHandoff(directory, attempt, checkpoints)
    private val sessions =
        DefaultSessionService.builder()
            .sessionRepository(InMemorySessionRepository.builder().build())
            .build()
    private val json = JsonMapper.builder().build()

    init {
        sessions.create(CreateSessionRequest.builder().id(SESSION).build())
        history.loadCompletedTurns().forEach { sessions.appendMessage(SESSION, it) }
    }

    private fun agent(out: ChatOutput) =
        ModelGraphAgent.builder(ToolCallLoop.create(), model)
            .instructions(SYSTEM_PROMPT)
            .toolCallbacks(*callbacks)
            .enable(SessionFeature(sessions))
            .interceptor(
                ModelCallInterceptor { next, prompt, context ->
                    next.proceed(prompt, context).also { response ->
                        response.result?.output?.text?.takeIf(String::isNotEmpty)?.let(out::text)
                    }
                }
            )
            .interceptor(
                ToolCallInterceptor { next, name, arguments, context ->
                    val compact =
                        runCatching { json.writeValueAsString(json.readTree(arguments)) }
                            .getOrDefault(arguments)
                    out.toolCall(name, compact)
                    next.proceed(name, arguments, context)
                }
            )
            .interceptor(reload.toolBatchInterceptor(out))
            .enable(CheckpointFeature(checkpoints))
            .build()

    fun reply(line: String, out: ChatOutput) {
        runTurn(out) { agent(out).result(line, RunIdentification.forSession(SESSION)) }
    }

    fun resume(result: String, out: ChatOutput) {
        val pending = reload.load()
        runTurn(out, resuming = true) {
            agent(out).resumeResult(pending.runId, ReloadAnswer(pending, result))
        }
    }

    private fun runTurn(
        out: ChatOutput,
        resuming: Boolean = false,
        run: () -> AgentRunResult<String>,
    ) {
        val completed =
            try {
                run()
            } catch (pause: InteractionRequiredException) {
                reload.publish(pause.payload as PendingReload)
                throw ReloadRequested()
            } catch (failure: RunException) {
                if (resuming && !reload.accepted) throw failure
                checkpoints.delete(failure.runId)
                val reason = generateSequence<Throwable>(failure) { it.cause }.last()
                out.notice(
                    "failed: ${reason.message.orEmpty().lineSequence().first().take(160)}",
                    true,
                )
                return
            }
        history.save(completed.messages())
    }
}
