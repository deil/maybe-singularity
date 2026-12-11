package com.github.uncomplexco.maybesingularity

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import org.springframework.ai.agent.serialization.MessageModule
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.Message
import org.springframework.ai.chat.messages.SystemMessage
import org.springframework.ai.chat.messages.UserMessage
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper

internal class ConversationFile(private val file: Path) {
    private val json = JsonMapper.builder().addModule(MessageModule()).build()

    fun loadCompletedTurns(): List<Message> {
        if (!Files.isRegularFile(file)) return emptyList()
        return try {
            Files.newBufferedReader(file).useLines { lines ->
                buildList {
                    // Older files were saved after each message, including unfinished turns.
                    val turn = mutableListOf<Message>()
                    for (line in lines.filter(String::isNotBlank)) {
                        val message = json.readValue(line, Message::class.java)
                        when (message) {
                            is SystemMessage -> continue
                            is UserMessage -> turn.clear()
                            else -> if (turn.isEmpty()) continue
                        }
                        turn.add(message)
                        if (message is AssistantMessage && !message.hasToolCalls()) {
                            addAll(turn)
                            turn.clear()
                        }
                    }
                }
            }
        } catch (failure: JacksonException) {
            val aside = file.resolveSibling("${file.fileName}.corrupt")
            Files.move(file, aside, REPLACE_EXISTING)
            System.err.println(
                "Conversation file was unreadable, moved to $aside: ${failure.message}"
            )
            emptyList()
        }
    }

    fun save(messages: List<Message>) {
        Files.createDirectories(file.parent)
        val staged = Files.createTempFile(file.parent, "conversation-", ".tmp")
        try {
            Files.write(staged, messages.map { json.writeValueAsString(it) })
            Files.move(staged, file, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(staged)
        }
    }
}
