package co.datapipelines.application.business

import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessError
import org.junit.jupiter.api.BeforeEach
import java.util.UUID

/** Every Business port suite of this module: one real PostgreSQL database, emptied before each test (#1292). */
internal abstract class BusinessPortSuite {
    protected val bed: BusinessTestBed = BusinessTestBed.shared
    protected val biz = BusinessScenario(bed)

    @BeforeEach
    fun emptyDatabase() {
        bed.reset()
    }

    /** The first administrator, who also holds the definition authority. */
    protected fun administrator(): UUID = biz.bootstrapAdmin().also(biz::definer)

    protected fun holds(
        kind: BusinessControlledAuthorityKind,
        vararg principals: UUID,
    ) = bed.controlled.configure(kind, *principals)

    protected fun denied(reason: String) = Refusal(BusinessError.DENIED, reason)

    protected fun concealed(reason: String) = Refusal(BusinessError.CONCEALED, reason)

    protected fun conflict(reason: String) = Refusal(BusinessError.CONFLICT, reason)

    protected fun impaired(reason: String) = Refusal(BusinessError.IMPAIRED, reason)

    protected fun invalid(reason: String) = Refusal(BusinessError.INVALID_INPUT, reason)
}
