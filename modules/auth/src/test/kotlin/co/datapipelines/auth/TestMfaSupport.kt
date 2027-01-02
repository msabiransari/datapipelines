package co.datapipelines.auth

import co.datapipelines.auth.oauth.SystemCeremonyRepository
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Real AES-256-GCM test [SecretSealer] and MFA ceremony helpers for `modules/auth` integration
 * suites that boot [AuthTestApplication] without `modules/web` (#1237).
 */
internal object TestMfaSupport {
    private const val KEY_VERSION: Byte = 1
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private val TEST_KEY = SecretKeySpec(ByteArray(32) { (it * 13 + 7).toByte() }, "AES")
    private val RANDOM = SecureRandom()

    val sealer: SecretSealer =
        object : SecretSealer {
            override fun seal(
                plaintext: String,
                aad: String,
            ): ByteArray {
                val iv = ByteArray(IV_BYTES).also { RANDOM.nextBytes(it) }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, TEST_KEY, GCMParameterSpec(TAG_BITS, iv))
                cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
                val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
                return ByteArray(1 + iv.size + ct.size).apply {
                    this[0] = KEY_VERSION
                    System.arraycopy(iv, 0, this, 1, iv.size)
                    System.arraycopy(ct, 0, this, 1 + iv.size, ct.size)
                }
            }

            override fun open(
                sealed: ByteArray,
                aad: String,
            ): String {
                require(sealed.size > 1 + IV_BYTES && sealed[0] == KEY_VERSION) { "Invalid test sealed payload" }
                val iv = sealed.copyOfRange(1, 1 + IV_BYTES)
                val ct = sealed.copyOfRange(1 + IV_BYTES, sealed.size)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, TEST_KEY, GCMParameterSpec(TAG_BITS, iv))
                cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
                return String(cipher.doFinal(ct), Charsets.UTF_8)
            }

            override fun currentKeyVersion(): Int = KEY_VERSION.toInt()
        }

    /** Multi-version AES-256-GCM test [SecretSealer] for key-rotation walks; fails closed on unknown versions. */
    fun versionedSealer(
        keys: Map<Int, ByteArray>,
        currentVersion: Int,
    ): SecretSealer {
        require(currentVersion in keys) { "Current key version $currentVersion is not in keys ${keys.keys}" }
        val copied = keys.mapValues { (_, bytes) -> SecretKeySpec(bytes.copyOf(), "AES") }
        return object : SecretSealer {
            override fun seal(
                plaintext: String,
                aad: String,
            ): ByteArray {
                val iv = ByteArray(IV_BYTES).also { RANDOM.nextBytes(it) }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, copied.getValue(currentVersion), GCMParameterSpec(TAG_BITS, iv))
                cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
                val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
                return ByteArray(1 + iv.size + ct.size).apply {
                    this[0] = currentVersion.toByte()
                    System.arraycopy(iv, 0, this, 1, iv.size)
                    System.arraycopy(ct, 0, this, 1 + iv.size, ct.size)
                }
            }

            override fun open(
                sealed: ByteArray,
                aad: String,
            ): String {
                require(sealed.size > 1 + IV_BYTES) { "Invalid test sealed payload" }
                val version = sealed[0].toInt() and 0xFF
                val key = copied[version] ?: error("Key version $version is not configured")
                val iv = sealed.copyOfRange(1, 1 + IV_BYTES)
                val ct = sealed.copyOfRange(1 + IV_BYTES, sealed.size)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
                cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
                return String(cipher.doFinal(ct), Charsets.UTF_8)
            }

            override fun currentKeyVersion(): Int = currentVersion
        }
    }

    /**
     * A six-digit code that none of [seeds] accepts at [step] or within the verification window
     * either side of it (#1237 r8 D13). A negative case is derived, never a literal that a random
     * seed could make valid by chance.
     */
    fun codeRejectedByAll(
        step: Long,
        vararg seeds: String,
    ): String {
        require(seeds.isNotEmpty()) { "At least one seed is required" }
        val accepted = seeds.flatMap { acceptedCodes(it, step) }.toSet()
        return (0 until CODE_SPACE).asSequence().map { it.toString().padStart(TotpEngine.DIGITS, '0') }.first { it !in accepted }
    }

    /** The codes [seed] accepts at [step]: the step itself and [TotpEngine.WINDOW_RADIUS] steps either side. */
    fun acceptedCodes(
        seed: String,
        step: Long,
    ): Set<String> = (step - TotpEngine.WINDOW_RADIUS..step + TotpEngine.WINDOW_RADIUS).map { TotpEngine.codeAt(seed, it) }.toSet()

    /**
     * The first instant from [start], moving one step at a time, at which [codeSeed]'s own code is
     * outside every code [rejectingSeed] accepts. Fails loudly after [maxSteps] steps.
     */
    fun firstInstantRejecting(
        start: Instant,
        codeSeed: String,
        rejectingSeed: String,
        maxSteps: Int = MAX_STEPS_TO_SEPARATE,
    ): Instant {
        repeat(maxSteps) { i ->
            val at = start.plusSeconds(i * TotpEngine.PERIOD_SECONDS)
            val step = TotpEngine.stepFor(at)
            if (TotpEngine.codeAt(codeSeed, step) !in acceptedCodes(rejectingSeed, step)) return at
        }
        error("The two seeds' codes collided for $maxSteps consecutive steps")
    }

    private const val CODE_SPACE = 1_000_000
    private const val MAX_STEPS_TO_SEPARATE = 32

    /** Inserts one MFA transaction row as a repository test needs it; returns its id. */
    @Suppress("LongParameterList")
    fun insertSeededChallenge(
        mfa: MfaRepository,
        memberId: UUID,
        purpose: MfaChallengePurpose,
        sealed: MfaSealer.SealedSeed?,
        authorizedFactorEpoch: Int?,
        createdAt: Instant,
        expiresAt: Instant,
    ): UUID {
        val id = UUID.randomUUID()
        mfa.insertChallenge(
            id = id,
            tokenDigest = MfaTokens.sha256Hex("challenge-$id"),
            memberId = memberId,
            purpose = purpose,
            loginMethod = LoginMethod.OIDC,
            provider = "test",
            primaryAuthenticatedAt = createdAt,
            returnTo = MfaLoginCompletion.DASHBOARD_PATH,
            handoffId = null,
            pendingSecretSealed = sealed?.ciphertext,
            pendingEncryptionKeyVersion = sealed?.keyVersion,
            authorizedFactorEpoch = authorizedFactorEpoch,
            maxAttempts = MfaTokens.MAX_CHALLENGE_ATTEMPTS,
            createdAt = createdAt,
            expiresAt = expiresAt,
        )
        return id
    }

    val permissiveLimiter: AuthAdmissionLimiter = AuthAdmissionLimiter { _, _, _ -> AuthAdmissionLimiter.Decision.Allowed }

    fun seedActiveAuthenticator(
        mfaRepository: MfaRepository,
        mfaSealer: MfaSealer,
        userId: UUID,
    ): String {
        val existing = mfaRepository.findAuthenticator(userId)
        if (existing?.status == MfaFactorStatus.ACTIVE && existing.secretSealed != null && existing.encryptionKeyVersion != null) {
            return mfaSealer.open(userId, existing.secretSealed, existing.encryptionKeyVersion)
        }
        val seed = TotpEngine.generateBase32Seed()
        val sealed = mfaSealer.seal(userId, seed)
        val now = Instant.now()
        val pastStep = (now.epochSecond / TotpEngine.PERIOD_SECONDS) - 2L
        mfaRepository.activateNewAuthenticator(userId, sealed.ciphertext, sealed.keyVersion, pastStep.coerceAtLeast(0L), now)
        return seed
    }

    /** The per-member tables a test clears before it deletes the member, in foreign-key order. */
    val MEMBER_TABLES =
        listOf(
            "member_mfa_challenges",
            "member_mfa_enrollment_authorizations",
            "member_authenticators",
            "oauth_system_ceremonies",
        )

    /** Records sign-ins the way the application does, for a fixture that builds the login completion itself (#1239). */
    fun signIns(jdbc: NamedParameterJdbcTemplate): SystemSignInOpener =
        SystemSignInOpener(SystemCeremonyRepository(jdbc), "https://dp.example", Duration.ofHours(AuthProperties().jwt.ttlHours))

    /** A session of [user] under a live sign-in of its own, as a completed sign-in leaves it (#1239). */
    fun issueAssuredSession(
        jwtService: JwtService,
        signIns: SystemSignInOpener,
        mfaRepository: MfaRepository,
        mfaSealer: MfaSealer,
        user: User,
        activeWorkspace: String? = null,
        loginMethod: LoginMethod = LoginMethod.PWD,
    ): String {
        seedActiveAuthenticator(mfaRepository, mfaSealer, user.id)
        val epoch = mfaRepository.findAuthenticator(user.id)?.epoch ?: 1
        val instant = Instant.now()
        val now = instant.epochSecond
        val signIn = signIns.open(user.id, loginMethod, null, epoch, instant)
        return jwtService.issue(
            user = user,
            activeWorkspace = activeWorkspace,
            loginMethod = loginMethod,
            mfaAtEpochSeconds = now,
            mfaEpoch = epoch,
            primaryAtEpochSeconds = now,
            expiresAtMillis = signIn.expiresAtMillis,
            ceremonyId = signIn.id,
        )
    }

    /** Completes a pre-session MFA ceremony (`LOGIN_ENROLL` or `LOGIN_CHALLENGE`) and returns the minted `dp_session` JWT. */
    fun completePreSessionMfa(
        mfaService: MfaService,
        mfaRepository: MfaRepository,
        mfaSealer: MfaSealer,
        rawTxToken: String,
        clock: () -> Instant = Instant::now,
        pause: (Duration) -> Unit = Thread::sleep,
    ): String {
        val challenge =
            checkNotNull(mfaRepository.findChallengeByDigest(MfaTokens.sha256Hex(rawTxToken))) {
                "Pre-session MFA challenge missing for token"
            }
        val now = clock()
        return when (challenge.purpose) {
            MfaChallengePurpose.LOGIN_ENROLL -> {
                val recovery =
                    checkNotNull(
                        mfaService.recoverMember(challenge.memberId, actorUserId = null, issuedVia = MfaService.ISSUED_VIA_HOST_BOOTSTRAP),
                    )
                // Recover invalidates open challenges; open a fresh LOGIN_ENROLL transaction for this same primary login.
                val fresh =
                    mfaService.beginPrimaryLogin(
                        user =
                            User(
                                id = challenge.memberId,
                                email = "",
                                displayName = "",
                                provider = challenge.provider,
                                providerSubject = "",
                                isActive = true,
                                isAdmin = false,
                                createdAt = now,
                                updatedAt = now,
                            ),
                        loginMethod = challenge.loginMethod,
                        provider = challenge.provider,
                        // The same primary login: a provider sign-in keeps its pin, or completion refuses it (#1293 P5).
                        providerPin = challenge.providerPin,
                        // Likewise the credential it proved (#1337).
                        bindingPin = challenge.bindingPin,
                    )
                val started = mfaService.startEnrollment(fresh.rawToken, recovery.enrollmentToken, "127.0.0.1")
                val display = (started as MfaService.EnrollStartResult.DisplayOnce).display
                val step = TotpStepChoice.next(null, clock, pause)
                val code = TotpEngine.codeAt(display.manualSecret, step)
                val verified = mfaService.verifyEnrollment(fresh.rawToken, code, "127.0.0.1", "127.0.0.1", "test")
                check(verified is MfaService.VerifyResult.Verified) { "Enrollment refused: $verified" }
                verified.session.jwt
            }

            MfaChallengePurpose.LOGIN_CHALLENGE -> {
                val factor = checkNotNull(mfaRepository.findAuthenticator(challenge.memberId))
                val seed = mfaSealer.open(challenge.memberId, factor.secretSealed!!, factor.encryptionKeyVersion!!)
                val nextStep = TotpStepChoice.next(factor.lastAcceptedStep, clock, pause)
                val code = TotpEngine.codeAt(seed, nextStep)
                val verified = mfaService.verifyChallenge(rawTxToken, code, null, "127.0.0.1", "127.0.0.1", "test")
                check(verified is MfaService.VerifyResult.Verified) { "Challenge refused: $verified" }
                verified.session.jwt
            }

            else -> {
                error("Unexpected MFA challenge purpose in OIDC test: ${challenge.purpose}")
            }
        }
    }
}
