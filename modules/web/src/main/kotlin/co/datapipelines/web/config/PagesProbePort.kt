package co.datapipelines.web.config

/**
 * Probe-readiness port bridged from `:modules:web` to `:modules:app`'s [co.datapipelines.health.HealthController]
 * (#1353 A1). Absent on stock deployments (leaving `/health` and `/ready` byte-identical to baseline); present
 * when mixed routing is active so `/ready` reflects mixed preview/ingress readiness without exposing topology.
 */
interface PagesProbePort {
    fun isReady(): Boolean
}
