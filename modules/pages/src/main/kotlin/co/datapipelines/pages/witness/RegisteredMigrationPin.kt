package co.datapipelines.pages.witness

import java.util.UUID

/** Level-2 journal entry pinning a verified F02 writer-settlement installation to one binding generation (A1). */
data class RegisteredMigrationPin(
    val installationId: UUID,
    val workspaceId: UUID,
    val bindingId: UUID,
    val bindingGeneration: Long,
    val operationId: UUID,
    val installedAt: String,
    val writerContractVersion: Int,
    val dedicatedLogin: String,
) {
    init {
        require(bindingGeneration > 0)
        require(installedAt.isNotBlank())
        require(writerContractVersion == 1)
        require(dedicatedLogin.isNotBlank())
    }

    fun encode(): ByteArray =
        WitnessCoordinates.encode(
            mapOf(
                "format" to 2L,
                "kind" to KIND,
                "installation_id" to installationId.toString(),
                "workspace_id" to workspaceId.toString(),
                "binding_id" to bindingId.toString(),
                "binding_generation" to bindingGeneration,
                "operation_id" to operationId.toString(),
                "installed_at" to installedAt,
                "writer_contract_version" to writerContractVersion.toLong(),
                "dedicated_login" to dedicatedLogin,
            ),
        )

    companion object {
        const val KIND = "registered-migration-pin"
        private val FIELDS =
            setOf(
                "format",
                "kind",
                "installation_id",
                "workspace_id",
                "binding_id",
                "binding_generation",
                "operation_id",
                "installed_at",
                "writer_contract_version",
                "dedicated_login",
            )

        fun decode(entry: WitnessEntry): RegisteredMigrationPin? {
            if (entry.format != WitnessFrames.MAX_FORMAT || entry.kind != WitnessKind.MEMBERSHIP) return null
            return decodePayload(entry.payload).also { require(it.installationId == entry.head.identity.installation) }
        }

        fun decodePayload(payload: ByteArray): RegisteredMigrationPin {
            val fields = WitnessCoordinates.document(payload)
            require(fields.keys == FIELDS)
            require(fields["format"] == 2L && fields["kind"] == KIND)
            val version = requireNotNull(fields["writer_contract_version"] as? Long)
            require(version == 1L)
            val pin =
                RegisteredMigrationPin(
                    installationId = UUID.fromString(requireNotNull(fields["installation_id"] as? String)),
                    workspaceId = UUID.fromString(requireNotNull(fields["workspace_id"] as? String)),
                    bindingId = UUID.fromString(requireNotNull(fields["binding_id"] as? String)),
                    bindingGeneration = requireNotNull(fields["binding_generation"] as? Long),
                    operationId = UUID.fromString(requireNotNull(fields["operation_id"] as? String)),
                    installedAt = requireNotNull(fields["installed_at"] as? String),
                    writerContractVersion = version.toInt(),
                    dedicatedLogin = requireNotNull(fields["dedicated_login"] as? String),
                )
            require(pin.encode().contentEquals(payload))
            return pin
        }
    }
}
