package com.github.uncomplexco.maybesingularity

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import org.springframework.ai.agent.InteractionRequiredException
import org.springframework.ai.agent.ModelExecutionContext
import org.springframework.ai.agent.RunIdentification
import org.springframework.ai.agent.checkpoint.CheckpointStore
import org.springframework.ai.agent.graph.NodeInterceptor
import org.springframework.ai.agent.graph.NodeResumeState
import org.springframework.ai.agent.graph.builtins.ToolCallLoop
import org.springframework.ai.agent.serialization.MessageModule
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall
import org.springframework.ai.chat.messages.Message
import org.springframework.ai.chat.messages.SystemMessage
import org.springframework.ai.chat.messages.ToolResponseMessage
import org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.core.ParameterizedTypeReference
import tools.jackson.databind.json.JsonMapper

@JvmRecord
internal data class PendingReload(
    val runId: RunIdentification,
    val callId: String,
    val completed: List<ToolResponse>,
)

internal data class ReloadAnswer(val pending: PendingReload, val result: String)

@JvmRecord
private data class LegacyHandoff(val messages: List<Message>, val responses: List<ToolResponse>)

internal class ReloadHandoff(
    private val directory: Path,
    private val attempt: String,
    private val checkpoints: CheckpointStore,
) {
    private val json = JsonMapper.builder().addModule(MessageModule()).build()
    private val ready = directory.resolve("accepted-$attempt.json")
    val accepted
        get() = Files.exists(ready)

    fun publish(pending: PendingReload) = write("handoff-$attempt.json", pending)

    fun load(): PendingReload {
        val state = json.readTree(directory.resolve("handoff.json").toFile())
        if (state.has("runId")) return json.treeToValue(state, PendingReload::class.java)

        // The first reload from a pre-checkpoint worker supplies its conversation instead of a run
        // ID.
        val old = json.treeToValue(state, LegacyHandoff::class.java)
        val messages = old.messages.filterNot { it is SystemMessage }
        val assistant = messages.last() as AssistantMessage
        val input = messages.filterIsInstance<UserMessage>().last().text
        val id = RunIdentification.forSession("console")
        val snapshot =
            NodeResumeState.forLeaf(
                ToolCallLoop.SEND_INPUT,
                json.valueToTree(assistant),
                messages.map { json.valueToTree(it) },
                emptyMap(),
                null,
                json.valueToTree(input),
            )
        checkpoints.save(id, snapshot)
        return PendingReload(id, assistant.toolCalls[old.responses.size].id(), old.responses)
    }

    // Spring checkpoints the whole tool node. Split only batches containing reload, so
    // resuming the node never executes a sibling tool whose result was already obtained.
    fun toolBatchInterceptor(out: ChatOutput) = NodeInterceptor { next, node, input, context ->
        if (node.name != ToolCallLoop.EXECUTE_TOOL)
            return@NodeInterceptor next.proceed(node, input, context)
        @Suppress("UNCHECKED_CAST") val calls = input as List<ToolCall>
        if (calls.none { it.name() == "reload" })
            return@NodeInterceptor next.proceed(node, input, context)

        val responses = mutableListOf<ToolResponse>()
        val answer =
            context.consumeResumeValue(object : ParameterizedTypeReference<ReloadAnswer>() {})
        if (answer != null) {
            val pending = answer.pending
            check(
                pending.completed.map { it.id() } ==
                    calls.take(pending.completed.size).map { it.id() }
            )
            val call = calls[pending.completed.size]
            check(call.name() == "reload" && call.id() == pending.callId)
            responses.addAll(pending.completed)
            val receipt = ToolResponse(call.id(), call.name(), answer.result)
            responses.add(receipt)
            write(ready.fileName.toString(), receipt)
        }
        val remaining = calls.drop(responses.size)
        val beforeReload = remaining.takeWhile { it.name() != "reload" }
        if (beforeReload.isNotEmpty()) {
            responses.addAll(
                (context as ModelExecutionContext).executeToolCalls(beforeReload).responses
            )
        }
        val reload = remaining.getOrNull(beforeReload.size)
        if (reload != null) {
            out.toolCall("reload", "{}")
            val pending = PendingReload(context.runId, reload.id(), responses)
            throw InteractionRequiredException(pending, context.runId, context.path)
        }
        ToolResponseMessage.builder().responses(responses).build()
    }

    private fun write(name: String, value: Any) {
        val staged = directory.resolve("handoff.tmp")
        json.writeValue(staged.toFile(), value)
        Files.move(staged, directory.resolve(name), ATOMIC_MOVE)
    }
}
