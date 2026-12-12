-- =============================================================================
-- V71 — management member MFA (#1237, dp-auth-spec §§4–5)
--
-- Stores per-member TOTP authenticators, single-use enrollment authorizations
-- and short-lived MFA transactions (pre-session password change, challenge,
-- enrollment, step-up, voluntary replacement) in the public schema with
-- explicit least-privilege DML grants for ${runtimeRole}.
--
-- Every secret seed is stored AES-256-GCM sealed (AAD = member_id::text) beside
-- its unsigned leading encryption key version (1..255). Raw tokens and OTPs are
-- never persisted; opaque transaction/authorization tokens are stored only as
-- SHA-256 hex digests.
-- A new social member's notice remains pending until their first verified sign-in.
-- Voluntary replacement transactions record the authorizing authenticator's epoch.
-- =============================================================================

ALTER TABLE public.users ADD COLUMN new_user_notice_pending BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE public.member_authenticators (
    member_id              UUID        PRIMARY KEY REFERENCES public.users(id),
    status                 TEXT        NOT NULL,
    epoch                  INTEGER     NOT NULL DEFAULT 1,
    secret_sealed          BYTEA       NULL,
    encryption_key_version SMALLINT    NULL,
    last_accepted_step     BIGINT      NULL,
    enrolled_at            TIMESTAMPTZ NULL,
    reset_at               TIMESTAMPTZ NULL,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at             TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT chk_member_authenticators_status
        CHECK (status IN ('ACTIVE', 'INACTIVE')),
    CONSTRAINT chk_member_authenticators_epoch
        CHECK (epoch >= 1),
    CONSTRAINT chk_member_authenticators_last_step
        CHECK (last_accepted_step IS NULL OR last_accepted_step >= 0),
    CONSTRAINT chk_member_authenticators_active_seed
        CHECK (
            (status = 'ACTIVE'
                AND secret_sealed IS NOT NULL
                AND encryption_key_version IS NOT NULL
                AND encryption_key_version BETWEEN 1 AND 255
                AND last_accepted_step IS NOT NULL)
            OR
            (status = 'INACTIVE'
                AND secret_sealed IS NULL
                AND encryption_key_version IS NULL)
        )
);

CREATE TABLE public.member_mfa_enrollment_authorizations (
    id           UUID        PRIMARY KEY,
    token_digest TEXT        NOT NULL,
    member_id    UUID        NOT NULL REFERENCES public.users(id),
    issued_by    UUID        NULL REFERENCES public.users(id),
    issued_via   TEXT        NOT NULL,
    expires_at   TIMESTAMPTZ NOT NULL,
    consumed_at  TIMESTAMPTZ NULL,
    revoked_at   TIMESTAMPTZ NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT uq_member_mfa_enroll_auth_digest UNIQUE (token_digest),
    CONSTRAINT chk_member_mfa_enroll_auth_via
        CHECK (issued_via IN ('admin_recovery', 'host_bootstrap')),
    CONSTRAINT chk_member_mfa_enroll_auth_expiry
        CHECK (expires_at > created_at)
);

CREATE INDEX idx_member_mfa_enroll_auth_member_open
    ON public.member_mfa_enrollment_authorizations (member_id)
    WHERE consumed_at IS NULL AND revoked_at IS NULL;

CREATE INDEX idx_member_mfa_enroll_auth_expires_at
    ON public.member_mfa_enrollment_authorizations (expires_at);

CREATE TABLE public.member_mfa_challenges (
    id                             UUID        PRIMARY KEY,
    token_digest                   TEXT        NOT NULL,
    member_id                      UUID        NOT NULL REFERENCES public.users(id),
    purpose                        TEXT        NOT NULL,
    login_method                   TEXT        NOT NULL,
    provider                       TEXT        NOT NULL,
    primary_authenticated_at       TIMESTAMPTZ NOT NULL,
    return_to                      TEXT        NOT NULL DEFAULT '/dashboard',
    handoff_id                     UUID        NULL,
    enrollment_auth_id             UUID        NULL REFERENCES public.member_mfa_enrollment_authorizations(id),
    pending_secret_sealed          BYTEA       NULL,
    pending_encryption_key_version SMALLINT    NULL,
    authorized_factor_epoch        INTEGER     NULL,
    failed_attempts                INTEGER     NOT NULL DEFAULT 0,
    max_attempts                   INTEGER     NOT NULL DEFAULT 5,
    expires_at                     TIMESTAMPTZ NOT NULL,
    consumed_at                    TIMESTAMPTZ NULL,
    created_at                     TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT uq_member_mfa_challenges_digest UNIQUE (token_digest),
    CONSTRAINT chk_member_mfa_challenges_purpose
        CHECK (purpose IN ('LOGIN_PASSWORD', 'LOGIN_CHALLENGE', 'LOGIN_ENROLL', 'STEP_UP', 'REPLACE')),
    CONSTRAINT chk_member_mfa_challenges_login_method
        CHECK (login_method IN ('pwd', 'oidc')),
    CONSTRAINT chk_member_mfa_challenges_attempts
        CHECK (failed_attempts >= 0 AND max_attempts >= 1),
    CONSTRAINT chk_member_mfa_challenges_expiry
        CHECK (expires_at > created_at),
    CONSTRAINT chk_member_mfa_challenges_pending_seed
        CHECK (
            (pending_secret_sealed IS NULL AND pending_encryption_key_version IS NULL)
            OR
            (pending_secret_sealed IS NOT NULL
                AND pending_encryption_key_version IS NOT NULL
                AND pending_encryption_key_version BETWEEN 1 AND 255)
        ),
    CONSTRAINT chk_member_mfa_challenges_authorized_epoch
        CHECK (
            (purpose = 'REPLACE' AND authorized_factor_epoch IS NOT NULL AND authorized_factor_epoch >= 1)
            OR
            (purpose <> 'REPLACE' AND authorized_factor_epoch IS NULL)
        )
);

CREATE INDEX idx_member_mfa_challenges_member_open
    ON public.member_mfa_challenges (member_id)
    WHERE consumed_at IS NULL;

CREATE INDEX idx_member_mfa_challenges_expires_at
    ON public.member_mfa_challenges (expires_at);

-- The authorization purge's NOT EXISTS probes this foreign key once per candidate (#1237 r2 C7).
CREATE INDEX idx_member_mfa_challenges_enrollment_auth
    ON public.member_mfa_challenges (enrollment_auth_id);

-- Explicit least-privilege DML grants for the runtime login (#1236).
REVOKE ALL ON TABLE
    public.member_authenticators,
    public.member_mfa_enrollment_authorizations,
    public.member_mfa_challenges
FROM PUBLIC, "${runtimeRole}";

GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
    public.member_authenticators,
    public.member_mfa_enrollment_authorizations,
    public.member_mfa_challenges
TO "${runtimeRole}";
