package co.datapipelines.integration

import co.datapipelines.integration.FleetInstallation.Companion.REVISED_WINDOW
import co.datapipelines.web.configuration.ActivitySetting
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe

/** The peer of one damaged copy stays closed when its data is good again, and only a restart serves it. */
internal fun Fleet.latchesUntilRestart(damage: FleetDamage) {
    val site = FleetInstallation.revised.copy(damage.name.lowercase())
    val build = listOf(damage.build.option)
    val peer = start(site, build)
    peer.state()["admission"].textValue() shouldBe "normal"
    damage.inflict(site)
    val reports = site.reports()
    peer.ask("tick")
    peer.shouldBeLatched(damage.reason)
    site.reports() shouldBe reports

    damage.repair(site)
    peer.ask("tick")
    val hints = peer.reads("HINT")
    channel().publish("""{"generation":"${site.head().generation}","revision":${site.head().revision}}""".encodeToByteArray())
    FleetServer.awaitTrue("the later hint") { peer.reads("HINT") > hints }
    peer.shouldBeLatched(damage.reason)
    site.reports().keys.shouldBeEmpty()
    peer.close()
    start(site, build).use { it.active() shouldBe setOf(1) }
}

internal fun Fleet.recoversFromInvalidValue() {
    val site = FleetInstallation.revised.copy("invalid_value")
    val peer = start(site)
    val store = { value: Int ->
        site.execute(
            "UPDATE public.system_config_revisions SET values_json = values_json || '{\"${ActivitySetting.KEY}\": $value}' " +
                "WHERE revision = 2",
        )
    }
    store(0)
    peer.ask("tick")
    peer.shouldBeDegraded("invalid_value", 2, REVISED_WINDOW)
    store(REVISED_WINDOW)
    peer.ask("tick")
    peer.awaitState("normal", 2)
    peer.active() shouldBe setOf(1)
}

internal fun Fleet.recoversFromLockTimeout() {
    val site = FleetInstallation.revised.copy("lock_timeout")
    val peer = start(site)
    site.whileSingletonIsLocked { peer.ask("tick") }
    peer.shouldBeDegraded("store_unavailable", 2, REVISED_WINDOW)
    peer.ask("tick")
    peer.awaitState("normal", 2)
    peer.ready() shouldBe 200
}

internal fun Fleet.incompatibleStartExits() {
    val site = FleetInstallation.revised.copy("cold")
    FleetDamage.HIGHER_READER_FLOOR.inflict(site)
    launch(site).shouldRefuseToStart("(reader_floor_incompatible)")
}
