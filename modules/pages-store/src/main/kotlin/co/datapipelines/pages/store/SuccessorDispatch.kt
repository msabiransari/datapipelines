package co.datapipelines.pages.store

import co.datapipelines.pages.witness.BindingTuple

/** Keep login material local to dispatch and out of exception messages and generated toString methods. */
internal class DatabaseLogin(
    val username: String,
    val password: String,
)

/** P4 supplies the verified participant list under exclusion and consumes the entire set in one call. */
internal class SuccessorDispatch(
    private val credentials: MountedCredentials,
    private val execute: (StoreAction.Successor, Map<String, DatabaseLogin>) -> Unit = { _, _ ->
        error("Pages storage participant unavailable")
    },
) {
    fun dispatch(
        argv: Array<String>,
        profile: StoreProfile,
        participants: Set<BindingTuple>,
    ) {
        val command = StoreArguments.parse(argv) as StoreAction.Successor
        require(participants.all { it.installationId == profile.installation })
        val logins =
            when (command) {
                is StoreAction.Migrate -> migration(command, profile, participants)
                is StoreAction.Backup -> capture(command, profile, participants)
                is StoreAction.Evidence -> emptyMap()
            }
        execute(command, logins)
    }

    private fun migration(
        command: StoreAction.Migrate,
        profile: StoreProfile,
        participants: Set<BindingTuple>,
    ): Map<String, DatabaseLogin> {
        val registered = participants.filter { it.bindingId == command.binding }
        val target =
            if (command.target == null) {
                resolve(profile, registered.single()).value
            } else {
                val configured = profile.targets.getValue(command.target)
                require(registered.isEmpty() || (registered.size == 1 && registered.single().target.server == configured.database))
                configured
            }
        val reader = login(CredentialPurpose.READER, target.readerRef)
        val writer = login(CredentialPurpose.WRITER, target.writerRef)
        require(reader.username == target.reader && writer.username == target.writer)
        return mapOf(
            "reader" to reader,
            "writer" to writer,
            "migrator" to login(CredentialPurpose.MIGRATOR, command.migrator),
        )
    }

    private fun capture(
        command: StoreAction.Backup,
        profile: StoreProfile,
        participants: Set<BindingTuple>,
    ): Map<String, DatabaseLogin> =
        buildMap {
            put("metadata", login(CredentialPurpose.REPLICATION, profile.metadata.replication))
            participants.filter { it.workspaceId == command.workspace }.forEach { tuple ->
                val target = resolve(profile, tuple)
                val key = "content/${target.key}"
                require(key !in this)
                put(key, login(CredentialPurpose.REPLICATION, target.value.replication))
            }
        }

    private fun resolve(
        profile: StoreProfile,
        tuple: BindingTuple,
    ): Map.Entry<String, StoreEndpoint> = profile.targets.entries.single { it.value.database == tuple.target.server }

    private fun login(
        purpose: CredentialPurpose,
        reference: String?,
    ): DatabaseLogin = credentials.login(purpose, requireNotNull(reference), ::DatabaseLogin)
}
