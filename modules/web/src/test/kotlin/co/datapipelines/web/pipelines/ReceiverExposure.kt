package co.datapipelines.web.pipelines

import co.datapipelines.application.dependencies.StatementCeiling
import java.time.Duration

/** The exposure check of a receiver whose stores are doubles: no local consumer, and no statement for a ceiling to bound. */
internal fun receiverExposure() =
    PromotionExposureClassifier(
        exposureWalk = PromotionExposureWalk(null, null, PromotionExposureWalk.Bound(Duration.ofMinutes(1), StatementCeiling.NONE)),
    )
