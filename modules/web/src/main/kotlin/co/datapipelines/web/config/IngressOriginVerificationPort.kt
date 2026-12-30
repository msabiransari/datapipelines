package co.datapipelines.web.config

import co.datapipelines.pages.OriginVerificationPort
import co.datapipelines.pages.OriginVerificationProof
import co.datapipelines.pages.OriginVerificationResult
import co.datapipelines.pages.PagesIngressConfig
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Web-side [OriginVerificationPort] binding enforced against the active [PagesIngressConfig] allowlist
 * and fresh recorded [OriginVerificationProof] entries (B 531, P7 A2).
 */
class IngressOriginVerificationPort(
    private val ingressProvider: () -> PagesIngressConfig?,
    private val maxProofAge: Duration = DEFAULT_MAX_PROOF_AGE,
    private val clock: () -> Instant = Instant::now,
) : OriginVerificationPort {
    private val proofs = ConcurrentHashMap<Pair<UUID, String>, OriginVerificationProof>()

    /** Records a verified proof for `(siteId, origin)` against the currently enforced ingress digest. */
    fun recordProof(proof: OriginVerificationProof) {
        proofs[proof.siteId to proof.origin.authority] = proof
    }

    /** Clears proofs for [siteId] (e.g. after origin change or disablement). */
    fun invalidateSite(siteId: UUID) {
        proofs.keys.removeIf { it.first == siteId }
    }

    @Suppress("ReturnCount")
    override fun verifyForEnable(
        workspaceId: UUID,
        siteId: UUID,
        configuredAuthorities: Set<String>,
    ): OriginVerificationResult {
        if (configuredAuthorities.isEmpty()) {
            return OriginVerificationResult.Unverified("no site origin is configured")
        }
        val ingress = ingressProvider() ?: return OriginVerificationResult.Unavailable
        val now = clock()
        for (authority in configuredAuthorities) {
            val mapped = ingress.customerByAuthority[authority]
            if (mapped == null || mapped.workspaceId != workspaceId || mapped.siteId != siteId) {
                return OriginVerificationResult.Unverified("origin $authority is not in the enforced ingress allowlist")
            }
            val proof =
                proofs[siteId to authority]
                    ?: return OriginVerificationResult.Unverified("no fresh verification proof for $authority")
            if (proof.workspaceId != workspaceId || proof.ingressDigest != ingress.digest) {
                return OriginVerificationResult.Unverified("verification proof for $authority is stale for current ingress")
            }
            if (Duration.between(proof.verifiedAt, now) > maxProofAge) {
                return OriginVerificationResult.Unverified("verification proof for $authority has expired")
            }
        }
        return OriginVerificationResult.Verified
    }

    companion object {
        val DEFAULT_MAX_PROOF_AGE: Duration = Duration.ofMinutes(15)
    }
}
