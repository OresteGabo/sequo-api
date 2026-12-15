package dev.orestegabo.sequo_api.domain.notification

import org.springframework.core.io.ClassPathResource
import org.springframework.web.util.HtmlUtils
import java.util.Base64

/** Shared HTML layout and embedded artwork for Sequo's transactional mail. */
internal object SequoEmail {
    enum class Template(val file: String, val title: String, val preheader: String, val category: String) {
        ADMIN_SIGN_IN(
            "admin-sign-in.html", "Votre code de connexion Sequo Admin",
            "Votre code de connexion à usage unique. Your one-time Sequo Admin sign-in code.",
            "Sequo Admin",
        ),
        PARTNER_DECISION(
            "partner-decision.html", "Décision sur votre candidature",
            "Consultez la décision sur votre candidature Sequo. Read the decision on your Sequo application.",
            "Candidatures / Applications",
        ),
        COOPERATIVE_MEMBERSHIP(
            "cooperative-membership.html", "Votre adhésion à une coopérative",
            "Votre adhésion est en attente de validation. Your cooperative membership is pending approval.",
            "Coopératives / Cooperatives",
        ),
    }

    private val slots = Regex("""\{\{([A-Z_]+)}}""")
    private val layout by lazy { readTemplate("layout.html") }
    private val contents by lazy { Template.entries.associateWith { readTemplate(it.file) } }
    private val logoAttachment by lazy {
        val logo = ClassPathResource("email/sequo-logo.png").inputStream.use { it.readBytes() }
        listOf(mapOf(
            "filename" to "sequo-logo.png",
            "content_type" to "image/png",
            "content_id" to "sequo-logo",
            "content" to Base64.getEncoder().encodeToString(logo),
        ))
    }

    fun html(template: Template, values: Map<String, String>, preheader: String = template.preheader): String {
        // Content fields are text only. Each slot is substituted once, even if its value resembles a slot.
        val content = fill(contents.getValue(template), values.mapValues { (_, value) ->
            escape(value).replace("\r\n", "\n").replace('\r', '\n').replace("\n", "<br>")
        })
        return fill(layout, mapOf(
            "TITLE" to escape(template.title),
            "PREHEADER" to escape(preheader),
            "CATEGORY" to escape(template.category),
            "CONTENT" to content,
        ))
    }

    fun attachments(): List<Map<String, String>> = logoAttachment

    private fun fill(template: String, values: Map<String, String>): String =
        slots.replace(template) { match -> values.getValue(match.groupValues[1]) }

    private fun escape(text: String): String = HtmlUtils.htmlEscape(text, "UTF-8")

    private fun readTemplate(name: String): String =
        ClassPathResource("email/$name").inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
}
