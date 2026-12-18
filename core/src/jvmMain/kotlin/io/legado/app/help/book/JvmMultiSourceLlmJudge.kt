package io.legado.app.help.book

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL

/**
 * Local LLM judge implementation for JVM / Desktop using Ollama `/api/chat` or
 * OpenAI-compatible `/v1/chat/completions` over `Proxy.NO_PROXY` for localhost.
 */
object JvmMultiSourceLlmJudge : MultiSourceLlmJudge {

    private val jsonParser = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    override suspend fun evaluate(
        baseUrl: String,
        model: String,
        bookName: String,
        author: String,
        targetChapterHint: String,
        sourceName: String,
        chapterTitle: String,
        excerpt: String,
    ): MultiSourceLlmJudgment = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trim().trimEnd('/')
        require(cleanBase.isNotEmpty()) { "LLM baseUrl 不能为空" }
        require(model.isNotBlank()) { "LLM model 不能为空" }

        val systemPrompt = """
            你是网络小说章节文本质量与真实性审计助手。请根据书名、作者、目标章节和书源返回的正文片段，判断该书源返回的内容是否正确、完整且属于目标作品。
            你必须只输出一个合法 JSON 对象，字段如下：
            {"verdict":"PASS|SUSPECT|REJECT","score":0到10的整数,"reason":"一句话中文理由"}
            判定标准：
            - REJECT (0-3分): 明显张冠李戴(别的书)、网站错误页/404/Cloudflare拦截页、全篇广告/引导下载App/防盗提示、严重乱码、正文为空或仅有一两句无关提示。
            - SUSPECT (4-6分): 怀疑缺段截断、章节明显错位、夹杂较多广告或内容与目标章节存疑。
            - PASS (7-10分): 通顺连贯的小说正文，符合目标书名/设定或目标章节，无明显防盗/垃圾/乱码污染。
        """.trimIndent()

        val userPrompt = buildString {
            appendLine("目标书名: $bookName")
            if (author.isNotBlank()) appendLine("目标作者: $author")
            if (targetChapterHint.isNotBlank()) appendLine("目标章节: $targetChapterHint")
            appendLine("当前书源: $sourceName")
            appendLine("抓取章节标题: $chapterTitle")
            appendLine("正文样本:")
            appendLine(excerpt)
        }

        val isOpenAiUrl = cleanBase.endsWith("/v1/chat/completions") || cleanBase.endsWith("/v1")
        val endpoint = when {
            cleanBase.endsWith("/api/chat") || cleanBase.endsWith("/v1/chat/completions") -> cleanBase
            cleanBase.endsWith("/v1") -> "$cleanBase/chat/completions"
            else -> "$cleanBase/api/chat"
        }

        val responseBody = if (isOpenAiUrl) {
            postOpenAiChat(endpoint, model, systemPrompt, userPrompt)
        } else {
            try {
                postOllamaChat(endpoint, model, systemPrompt, userPrompt)
            } catch (e: HttpStatusException) {
                if (e.code == 404 && !cleanBase.endsWith("/api/chat")) {
                    postOpenAiChat("$cleanBase/v1/chat/completions", model, systemPrompt, userPrompt)
                } else {
                    throw e
                }
            }
        }

        parseJudgment(responseBody)
    }

    private fun postOllamaChat(
        endpoint: String,
        model: String,
        systemPrompt: String,
        userPrompt: String,
    ): String {
        val payload = buildJsonObject {
            put("model", model)
            put("stream", false)
            put("format", "json")
            put("options", buildJsonObject {
                put("temperature", 0.1)
                put("num_predict", 256)
            })
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", userPrompt)
                })
            })
        }
        val raw = postJson(endpoint, payload.toString())
        val root = jsonParser.parseToJsonElement(raw).jsonObject
        return root["message"]?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
            ?: root["response"]?.jsonPrimitive?.contentOrNull
            ?: raw
    }

    private fun postOpenAiChat(
        endpoint: String,
        model: String,
        systemPrompt: String,
        userPrompt: String,
    ): String {
        val payload = buildJsonObject {
            put("model", model)
            put("temperature", 0.1)
            put("max_tokens", 256)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", userPrompt)
                })
            })
        }
        val raw = postJson(endpoint, payload.toString())
        val root = jsonParser.parseToJsonElement(raw).jsonObject
        val choices = root["choices"]?.jsonArray
        val first = choices?.firstOrNull()?.jsonObject
        return first?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
            ?: raw
    }

    private fun postJson(endpoint: String, jsonBody: String): String {
        val url = URL(endpoint)
        val host = url.host.lowercase()
        val isLocal = host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"
        val conn = (if (isLocal) url.openConnection(Proxy.NO_PROXY) else url.openConnection()) as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 5_000
        conn.readTimeout = 90_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.setRequestProperty("Accept", "application/json")
        try {
            conn.outputStream.use { os ->
                os.write(jsonBody.toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (code !in 200..299) {
                throw HttpStatusException(code, "LLM HTTP $code: ${text.take(240)}")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }

    private fun parseJudgment(rawText: String): MultiSourceLlmJudgment {
        val cleaned = rawText.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val jsonStart = cleaned.indexOf('{')
        val jsonEnd = cleaned.lastIndexOf('}')
        val candidateJson = if (jsonStart >= 0 && jsonEnd > jsonStart) {
            cleaned.substring(jsonStart, jsonEnd + 1)
        } else {
            cleaned
        }
        return runCatching {
            val obj = jsonParser.parseToJsonElement(candidateJson).jsonObject
            val rawVerdict = obj["verdict"]?.jsonPrimitive?.contentOrNull?.trim()?.uppercase().orEmpty()
            val score = (obj["score"]?.jsonPrimitive?.intOrNull ?: when (rawVerdict) {
                "PASS" -> 8
                "SUSPECT" -> 5
                else -> 2
            }).coerceIn(0, 10)
            val verdict = when (rawVerdict) {
                "PASS", "SUSPECT", "REJECT" -> rawVerdict
                else -> when {
                    score >= 7 -> "PASS"
                    score >= 4 -> "SUSPECT"
                    else -> "REJECT"
                }
            }
            val reason = obj["reason"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                .ifEmpty { "本地模型评分 $score/10" }
            MultiSourceLlmJudgment(verdict = verdict, score = score, reason = reason)
        }.getOrElse {
            MultiSourceLlmJudgment(
                verdict = "SUSPECT",
                score = 5,
                reason = "模型返回非JSON格式: ${cleaned.take(80)}",
            )
        }
    }

    private class HttpStatusException(val code: Int, message: String) : RuntimeException(message)
}
