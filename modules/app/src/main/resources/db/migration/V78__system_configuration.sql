-- #1360. Installation-local settings history. The server imports only after guarded migration.
-- The numeric-form map keeps exact decimal representations that JSONB normalizes.

CREATE TABLE public.system_config_settings (
    key TEXT NOT NULL,
    version INTEGER NOT NULL,
    policy TEXT NOT NULL,
    release_json JSONB NOT NULL,
    descriptor_json JSONB NOT NULL,
    exact_numbers_json JSONB NOT NULL DEFAULT '{}',
    CONSTRAINT pk_system_config_settings PRIMARY KEY (key, version),
    CONSTRAINT chk_system_config_settings_version CHECK (version > 0),
    CONSTRAINT chk_system_config_settings_policy CHECK (policy IN ('DEFINITION_ONLY', 'VALUE_ONLY', 'BOTH')),
    CONSTRAINT chk_system_config_settings_payload CHECK (
        jsonb_typeof(release_json) = 'object' AND jsonb_typeof(descriptor_json) = 'object'
        AND jsonb_typeof(exact_numbers_json) = 'object'
    )
);

CREATE TABLE public.system_config_revisions (
    generation UUID NOT NULL,
    revision BIGINT NOT NULL,
    versions_json JSONB NOT NULL,
    minimum_reader_version INTEGER NOT NULL,
    values_json JSONB NOT NULL,
    origins_json JSONB NOT NULL,
    exact_numbers_json JSONB NOT NULL DEFAULT '{}',
    parent_generation UUID,
    parent_revision BIGINT,
    actor TEXT NOT NULL,
    action TEXT NOT NULL,
    saved_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_system_config_revisions PRIMARY KEY (generation, revision),
    CONSTRAINT fk_system_config_revision_parent FOREIGN KEY (parent_generation, parent_revision)
        REFERENCES public.system_config_revisions (generation, revision) MATCH FULL,
    CONSTRAINT chk_system_config_revision_floor CHECK (revision > 0 AND minimum_reader_version > 0),
    CONSTRAINT chk_system_config_revision_action CHECK (action IN ('import', 'upgrade', 'save', 'repair', 'rotate')),
    CONSTRAINT chk_system_config_revision_actor CHECK (btrim(actor) <> ''),
    CONSTRAINT chk_system_config_revision_json CHECK (
        jsonb_typeof(versions_json) = 'object' AND jsonb_typeof(values_json) = 'object'
        AND jsonb_typeof(origins_json) = 'object' AND jsonb_typeof(exact_numbers_json) = 'object'
    ),
    CONSTRAINT chk_system_config_revision_lineage CHECK (
        (action = 'import' AND revision = 1 AND parent_generation IS NULL AND parent_revision IS NULL)
        OR (action = 'rotate' AND revision = 1 AND parent_generation IS NOT NULL AND parent_generation <> generation
            AND parent_revision IS NOT NULL)
        OR (action IN ('upgrade', 'save', 'repair') AND revision > 1 AND parent_generation IS NOT NULL
            AND parent_generation = generation AND parent_revision IS NOT NULL AND parent_revision = revision - 1)
    )
);

CREATE TABLE public.system_config_state (
    singleton_key SMALLINT NOT NULL,
    first_run BOOLEAN NOT NULL,
    generation UUID,
    head_revision BIGINT,
    initialized_at TIMESTAMPTZ,
    CONSTRAINT pk_system_config_state PRIMARY KEY (singleton_key),
    CONSTRAINT chk_system_config_state_singleton CHECK (singleton_key = 1),
    CONSTRAINT fk_system_config_state_head FOREIGN KEY (generation, head_revision)
        REFERENCES public.system_config_revisions (generation, revision) MATCH FULL,
    CONSTRAINT chk_system_config_state_initialization CHECK (
        (first_run AND generation IS NULL AND head_revision IS NULL AND initialized_at IS NULL)
        OR (NOT first_run AND generation IS NOT NULL AND head_revision IS NOT NULL AND initialized_at IS NOT NULL)
    )
);

INSERT INTO public.system_config_state (singleton_key, first_run) VALUES (1, TRUE);

CREATE TABLE public.system_config_commands (
    request_generation UUID NOT NULL,
    operation_id UUID NOT NULL,
    base_revision BIGINT NOT NULL,
    actor TEXT NOT NULL,
    action TEXT NOT NULL,
    command_json JSONB NOT NULL,
    result_generation UUID NOT NULL,
    result_revision BIGINT NOT NULL,
    receipt_json JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_system_config_commands PRIMARY KEY (request_generation, operation_id),
    CONSTRAINT fk_system_config_command_base FOREIGN KEY (request_generation, base_revision)
        REFERENCES public.system_config_revisions (generation, revision),
    CONSTRAINT fk_system_config_command_result FOREIGN KEY (result_generation, result_revision)
        REFERENCES public.system_config_revisions (generation, revision),
    CONSTRAINT chk_system_config_command_action CHECK (action IN ('save', 'repair', 'rotate')),
    CONSTRAINT chk_system_config_command_actor CHECK (btrim(actor) <> ''),
    CONSTRAINT chk_system_config_command_json CHECK (jsonb_typeof(command_json) = 'object' AND jsonb_typeof(receipt_json) = 'object'),
    CONSTRAINT chk_system_config_command_result CHECK (
        (action = 'rotate' AND result_generation <> request_generation AND result_revision = 1)
        OR (action IN ('save', 'repair') AND result_generation = request_generation AND result_revision > base_revision)
    )
);

CREATE TABLE public.system_config_audit (
    event_id UUID NOT NULL DEFAULT gen_random_uuid(),
    actor TEXT NOT NULL,
    action TEXT NOT NULL,
    generation UUID,
    revision BIGINT,
    changes_json JSONB NOT NULL,
    outcome TEXT NOT NULL,
    reason_code TEXT,
    correlation_id UUID NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_system_config_audit PRIMARY KEY (event_id),
    CONSTRAINT fk_system_config_audit_target FOREIGN KEY (generation, revision)
        REFERENCES public.system_config_revisions (generation, revision) MATCH FULL,
    CONSTRAINT chk_system_config_audit_actor CHECK (btrim(actor) <> ''),
    CONSTRAINT chk_system_config_audit_action CHECK (
        action IN ('import', 'upgrade', 'save', 'repair', 'rotate') OR (action = 'preview' AND outcome = 'failure')
    ),
    CONSTRAINT chk_system_config_audit_outcome CHECK (
        (outcome = 'success' AND generation IS NOT NULL AND revision IS NOT NULL AND reason_code IS NULL)
        OR (outcome = 'failure' AND reason_code IS NOT NULL AND reason_code IN (
            'denied', 'stale', 'conflict', 'invalid', 'incompatible', 'audit_failed', 'unavailable'
        ))
    ),
    CONSTRAINT chk_system_config_audit_changes CHECK (
        jsonb_typeof(changes_json) = 'array' AND NOT jsonb_path_exists(
            changes_json,
            '$[*] ? (@.type() != "object" || !(exists(@.action)) ||
                !(@.action == "set" || @.action == "reset" || @.action == "restore" || @.action == "define" || @.action == "both"))'
        )
    )
);

CREATE TABLE public.system_config_instances (
    generation UUID NOT NULL,
    boot_id UUID NOT NULL,
    instance_id TEXT NOT NULL,
    build_id TEXT NOT NULL,
    report_sequence BIGINT NOT NULL,
    applied_revision BIGINT,
    attempted_revision BIGINT,
    observations_json JSONB NOT NULL,
    health TEXT NOT NULL,
    reason_code TEXT,
    observed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    sampled_at TIMESTAMPTZ,
    attempted_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ NOT NULL,
    prune_at TIMESTAMPTZ NOT NULL,
    retired_at TIMESTAMPTZ,
    generation_root BIGINT GENERATED ALWAYS AS (1::BIGINT) STORED,
    CONSTRAINT pk_system_config_instances PRIMARY KEY (generation, boot_id),
    CONSTRAINT fk_system_config_instance_generation FOREIGN KEY (generation, generation_root)
        REFERENCES public.system_config_revisions (generation, revision),
    CONSTRAINT fk_system_config_instance_applied FOREIGN KEY (generation, applied_revision)
        REFERENCES public.system_config_revisions (generation, revision),
    CONSTRAINT fk_system_config_instance_attempted FOREIGN KEY (generation, attempted_revision)
        REFERENCES public.system_config_revisions (generation, revision),
    CONSTRAINT chk_system_config_instance_sequence CHECK (report_sequence > 0),
    CONSTRAINT chk_system_config_instance_health CHECK (health IN ('applied', 'pending', 'failed', 'unknown')),
    CONSTRAINT chk_system_config_instance_labels CHECK (btrim(instance_id) <> '' AND btrim(build_id) <> ''),
    CONSTRAINT chk_system_config_instance_observations CHECK (jsonb_typeof(observations_json) = 'object'),
    CONSTRAINT chk_system_config_instance_times CHECK (
        (sampled_at IS NULL OR (sampled_at <= observed_at AND expires_at > sampled_at))
        AND (attempted_at IS NULL OR attempted_at <= observed_at)
        AND ((retired_at IS NULL AND prune_at >= expires_at) OR (retired_at IS NOT NULL AND prune_at >= retired_at))
    )
);

CREATE INDEX idx_system_config_instances_prune ON public.system_config_instances (generation, prune_at);

REVOKE ALL ON TABLE public.system_config_state, public.system_config_settings, public.system_config_revisions,
    public.system_config_commands, public.system_config_audit, public.system_config_instances
FROM PUBLIC, "${runtimeRole}";

GRANT SELECT, UPDATE ON TABLE public.system_config_state TO "${runtimeRole}";
GRANT SELECT, INSERT ON TABLE public.system_config_settings, public.system_config_revisions,
    public.system_config_commands, public.system_config_audit TO "${runtimeRole}";
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.system_config_instances TO "${runtimeRole}";
