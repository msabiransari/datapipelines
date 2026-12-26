package co.datapipelines.application.configuration

/** Stable, payload-free reasons. Callers may map these to their own error envelopes. */
enum class ConfigurationReason(
    override val wire: String,
) : CatalogToken {
    MISSING_SINGLETON("missing_singleton"),
    UNEXPECTED_FIRST_RUN("unexpected_first_run"),
    INVALID_STATE("invalid_state"),
    MISSING_MANAGED_VALUE("missing_managed_value"),
    GENERATION_CHANGED("generation_changed"),
    REVISION_REGRESSED("revision_regressed"),
    READER_FLOOR_INCOMPATIBLE("reader_floor_incompatible"),
    INCOMPATIBLE("incompatible"),
    ALTERED_ENTRY("altered_entry"),
    VERSION_GAP("version_gap"),
    MIXED_HISTORY("mixed_history"),
    INPUT_UNAVAILABLE("input_unavailable"),
    INVALID_ALIAS("invalid_alias"),
    MISSING_REQUIRED_INPUT("missing_required_input"),
    UNRESOLVED_DERIVED_DEFAULT("unresolved_derived_default"),
    UNRESOLVED_PROFILE_DEFAULT("unresolved_profile_default"),
    INVALID_VALUE("invalid_value"),
    VALIDATION_FAILED("validation_failed"),
    CROSS_FIELD("cross_field"),
    ADAPTER_REJECTED("adapter_rejected"),
    EMPTY_BATCH("empty_batch"),
    DUPLICATE_KEY("duplicate_key"),
    UNKNOWN_KEY("unknown_key"),
    READ_ONLY("read_only"),
    NO_CHANGE("no_change"),
    STALE("stale"),
    KEY_ABSENT_AT_REVISION("key_absent_at_revision"),
    REVISION_MISSING("revision_missing"),
    BIND_FAILED("bind_failed"),
    READBACK_MISMATCH("readback_mismatch"),
    COMMIT_FAILED("commit_failed"),
    STORE_UNAVAILABLE("store_unavailable"),
    NOT_INITIALIZED("not_initialized"),
    DENIED("denied"),
    PRECONDITION_REQUIRED("precondition_required"),
    MALFORMED_TAG("malformed_tag"),
    MALFORMED_OPERATION_ID("malformed_operation_id"),
    MALFORMED_PROPOSAL("malformed_proposal"),
    MALFORMED_CURSOR("malformed_cursor"),
    LIMIT_OUT_OF_RANGE("limit_out_of_range"),
    COMMAND_CONFLICT("command_conflict"),
    AUDIT_FAILED("audit_failed"),
}

/** The engine's decision, separate from input data or exception text. */
sealed interface ConfigurationOutcome {
    class Applied(
        val snapshot: ConfigurationSnapshot,
        internal val imported: Boolean = false,
        internal val upgrade: ConfigurationUpgrade? = null,
    ) : ConfigurationOutcome {
        /** Whether this start wrote the target, rather than loading one that was already committed. */
        internal val committed: Boolean get() = imported || upgrade != null
    }

    class Preview(
        val target: ConfigurationRevision,
    ) : ConfigurationOutcome

    /** A checked and bound target that nobody has stored yet. [snapshot] may be published only after its commit. */
    class Prepared(
        val snapshot: ConfigurationSnapshot,
    ) : ConfigurationOutcome

    /** [prepared] describes this committed target. The provider may already hold a later revision. */
    class Saved(
        val prepared: ConfigurationSnapshot,
    ) : ConfigurationOutcome {
        val target: ConfigurationRevision get() = prepared.target
    }

    data object Unchanged : ConfigurationOutcome

    /** [key] is populated only with a catalog-approved ID, and [version] with the release step that was refused. */
    data class Refused(
        val reason: ConfigurationReason,
        val key: String? = null,
        val requiresFence: Boolean = false,
        val version: Int? = null,
    ) : ConfigurationOutcome
}
