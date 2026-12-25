package co.datapipelines.integration

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.ResultSetExtractor
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.io.File
import java.util.UUID
import javax.sql.DataSource

/**
 * The repair of docs/metadata-db.md §7.17, executed from the document itself: each call runs one marked SQL block with its
 * `psql` variables bound, and [decide] is the one transaction the document asks for. [dataSource] is the migration login.
 */
internal class DirectoryRepairRunbook(
    dataSource: DataSource,
) {
    private val jdbc = JdbcTemplate(dataSource)
    private val transaction = TransactionTemplate(DataSourceTransactionManager(dataSource))

    fun decide(steps: Decision.() -> Unit) = transaction.executeWithoutResult { Decision().steps() }

    /** Runs the §7.17 read-only query listing unresolved witnesses by registration ID (never selecting a subject). */
    fun unresolvedWitnesses(): Map<String, Long> =
        jdbc.query(
            sqlOf("unresolved-witnesses").trimEnd().removeSuffix(";"),
            ResultSetExtractor { rs ->
                val columns = (1..rs.metaData.columnCount).map { rs.metaData.getColumnLabel(it) }
                withClue("unresolved-witnesses columns") { columns shouldBe listOf("registration_id", "unresolved_witnesses") }
                buildMap {
                    while (rs.next()) {
                        put(requireNotNull(rs.getString(1)), rs.getLong(2))
                    }
                }
            },
        )

    inner class Decision {
        private val ticket = UUID.randomUUID().toString()

        /** Block A. */
        fun address(
            person: UUID,
            email: String,
        ) = run("address", "source_id" to person, "email" to email)

        /** Block B. */
        fun stagedCredential(
            person: UUID,
            provider: String,
            subject: String,
        ) = run("staged-credential", "source_id" to person, "provider" to provider, "subject" to subject)

        /** Block C: the System person loses the external credential. */
        fun awardToBusiness(person: UUID) = run("award-business", "source_id" to person)

        /** Block D: the losing Business link is deleted. */
        fun awardToSystem(link: UUID) = run("award-system", "source_id" to link)

        /** Block E, for a person. The witnessed pair differs from the staged one only after block B. */
        fun restorePerson(
            person: UUID,
            email: String,
            provider: String,
            subject: String,
            witnessed: Pair<String, String> = provider to subject,
        ) = restore("system_user", "system", person, person, email, provider to subject, witnessed)

        /** Block E, for a Business link, whose staged pair no block rewrites. */
        fun restoreLink(
            link: UUID,
            principal: UUID,
            issuer: String,
            subject: String,
        ) = restore("business_identity_link", "business", link, principal, "", issuer to subject, issuer to subject)

        /** Block E, for a V1 link restored after V2 has matched providers. */
        fun restoreV1Link(checkpointRow: String): Int = updateRepairBlock("restore-v1-link", "link_row" to checkpointRow)

        /** Block F. */
        fun release(
            sourceKind: String,
            sourceId: UUID,
            outcome: String = RELEASED,
        ) = run(
            "release",
            "source_kind" to sourceKind,
            "source_id" to sourceId,
            "outcome" to outcome,
            "ticket" to ticket,
            "evidence" to "synthetic evidence",
        )

        /** Block G, for a Business link: release it, accepting exactly the credential it names now (#1337 r11 D4). */
        fun acceptLinkCredential(
            link: UUID,
            issuer: String,
            subject: String,
        ) = acceptCredential("business_identity_link", link, issuer, subject)

        /** Block G, for a person: the pair is the registration and subject their own row names now (#1337 r13 M2). */
        fun acceptPersonCredential(
            person: UUID,
            provider: String,
            subject: String,
        ) = acceptCredential("system_user", person, provider, subject)

        /** Block H: record a legacy registration ID against a verified provider UUID (#1337 r16 W1). */
        fun recordLegacyRegistration(
            registrationId: String,
            providerId: UUID,
        ) = run(
            "legacy-registration",
            "registration_id" to registrationId,
            "provider_id" to providerId,
            "ticket" to ticket,
            "evidence" to "synthetic evidence",
        )

        /** Block H, returning the inserted row count (0 when refused, 1 when recorded) (#1337 r16 H10). */
        fun tryRecordLegacyRegistration(
            registrationId: String,
            providerId: UUID,
        ): Int =
            updateRepairBlock(
                "legacy-registration",
                "registration_id" to registrationId,
                "provider_id" to providerId,
                "ticket" to ticket,
                "evidence" to "synthetic evidence",
            )

        private fun acceptCredential(
            sourceKind: String,
            sourceId: UUID,
            issuer: String,
            subject: String,
        ) = run(
            "accept-link-credential",
            "source_kind" to sourceKind,
            "source_id" to sourceId,
            "issuer" to issuer,
            "subject" to subject,
            "ticket" to ticket,
            "evidence" to "synthetic evidence",
        )

        private fun restore(
            sourceKind: String,
            side: String,
            sourceId: UUID,
            owner: UUID,
            email: String,
            staged: Pair<String, String>,
            witnessed: Pair<String, String>,
        ) = run(
            "restore-row",
            "source_kind" to sourceKind,
            "side" to side,
            "source_id" to sourceId,
            "owner_id" to owner,
            "email" to email,
            "raw_issuer" to staged.first,
            "raw_subject" to staged.second,
            "witnessed_issuer" to witnessed.first,
            "witnessed_subject" to witnessed.second,
        )
    }

    /** Runs the block `v78-repair-[block]`; every variable must be used and none may stay unset. */
    private fun run(
        block: String,
        vararg variables: Pair<String, Any>,
    ) {
        withClue(block) { updateRepairBlock(block, *variables) shouldBe 1 }
    }

    private fun updateRepairBlock(
        block: String,
        vararg variables: Pair<String, Any>,
    ): Int {
        val bound =
            variables.fold(sqlOf(block)) { sql, (name, value) ->
                withClue("$block uses $name") { sql.contains(":'$name'") shouldBe true }
                sql.replace(":'$name'", "'${value.toString().replace("'", "''")}'")
            }
        withClue("$block leaves no variable unset") { VARIABLE.find(bound)?.value shouldBe null }
        return jdbc.update(bound.trimEnd().removeSuffix(";"))
    }

    private fun sqlOf(name: String): String =
        document
            .substringAfter("<!-- v78-repair-$name:start -->", "")
            .substringBefore("<!-- v78-repair-$name:end -->")
            .substringAfter("```sql")
            .substringBefore("```")
            .trim()
            .also { withClue("the document's block $name") { it.isNotEmpty() shouldBe true } }

    companion object {
        const val RELEASED = "released"
        const val SOURCE_REMOVED = "source_removed"
        private val VARIABLE = Regex(""":'[a-z_]+'""")
        private val document: String by lazy {
            val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
            File(root, "docs/metadata-db.md").readText()
        }
    }
}
