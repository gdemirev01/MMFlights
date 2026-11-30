package mmflights.notify

import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.client.HttpClient
import io.ktor.client.plugins.retry
import io.ktor.client.plugins.timeout
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mmflights.config.NotifierSettings
import mmflights.domain.DiscordMarkdown
import mmflights.domain.Message
import mmflights.domain.Messages
import mmflights.domain.Renderer
import mmflights.domain.SlackMrkdwn
import mmflights.domain.TelegramHtml

/** Somewhere to send a text message (a group chat, a channel, the terminal…). */
interface Notifier {
    val name: String

    /** Whether a successful send means a person actually got the message (not just a log line). */
    val reachesPeople: Boolean get() = true
    suspend fun send(message: Message): Either<String, Unit>
}

fun notifiersFrom(settings: List<NotifierSettings>, client: HttpClient): List<Notifier> = settings.map {
    when (it) {
        is NotifierSettings.Telegram -> TelegramNotifier(client, it)
        is NotifierSettings.Slack -> WebhookNotifier("slack", client, it.webhookUrl, "text", 39_000, SlackMrkdwn)
        is NotifierSettings.Discord -> WebhookNotifier("discord", client, it.webhookUrl, "content", 2_000, DiscordMarkdown)
        is NotifierSettings.Messenger -> MessengerNotifier(client, it)
        NotifierSettings.Console -> ConsoleNotifier
    }
}

/** Sends to every notifier; one failing channel doesn't stop the others. Returns failures. */
suspend fun List<Notifier>.broadcast(message: Message): List<String> =
    mapNotNull { n -> n.send(message).leftOrNull()?.let { "${n.name}: $it" } }

object ConsoleNotifier : Notifier {
    override val name = "console"
    override val reachesPeople = false
    override suspend fun send(message: Message): Either<String, Unit> = Either.Right(println("\n${message.plain}\n"))
}

/**
 * Telegram bot → group chat. Add the bot to the group, then use the group's chat id
 * (negative number, e.g. -1001234567890) as `chatId`.
 */
class TelegramNotifier(private val client: HttpClient, private val s: NotifierSettings.Telegram) : Notifier {
    override val name = "telegram"

    override suspend fun send(message: Message): Either<String, Unit> = either {
        Messages.chunk(TelegramHtml.render(message), 4_000).forEach { part ->
            val r = Either.catch {
                client.post("https://api.telegram.org/bot${s.botToken}/sendMessage") {
                    retry { noRetry() }  // a retried send can post the same message twice
                    timeout { requestTimeoutMillis = 30_000 }
                    contentType(ContentType.Application.Json)
                    setBody(TelegramMessage(s.chatId, part))
                }
            }.mapLeft { "request failed: ${it.message}" }.bind()
            ensure(r.status.isSuccess()) { "HTTP ${r.status.value}: ${r.bodyAsText().take(200)}" }
        }
    }
}

/** Incoming-webhook style chats: Slack (`text`), Discord (`content`), Mattermost, Google Chat (`text`)… */
class WebhookNotifier(
    override val name: String,
    private val client: HttpClient,
    private val url: String,
    private val field: String,
    private val maxLength: Int,
    private val renderer: Renderer,
) : Notifier {
    override suspend fun send(message: Message): Either<String, Unit> = either {
        Messages.chunk(renderer.render(message), maxLength).forEach { part ->
            val r = Either.catch {
                client.post(url) {
                    retry { noRetry() }  // a retried send can post the same message twice
                    timeout { requestTimeoutMillis = 30_000 }
                    contentType(ContentType.Application.Json)
                    setBody(buildJsonObject { put(field, part) })
                }
            }.mapLeft { "request failed: ${it.message}" }.bind()
            ensure(r.status.isSuccess()) { "HTTP ${r.status.value}: ${r.bodyAsText().take(200)}" }
        }
    }
}

@Serializable
data class TelegramMessage(
    @SerialName("chat_id") val chatId: String,
    val text: String,
    @SerialName("parse_mode") val parseMode: String = "HTML",
    @SerialName("disable_web_page_preview") val disablePreview: Boolean = true,
)

