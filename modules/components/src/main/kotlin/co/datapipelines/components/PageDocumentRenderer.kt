package co.datapipelines.components

import co.datapipelines.locale.PresentationLimitExceeded
import co.datapipelines.locale.PresentationValueMismatch
import co.datapipelines.locale.SitePresentation
import freemarker.core.Environment
import freemarker.template.TemplateDirectiveBody
import freemarker.template.TemplateDirectiveModel
import freemarker.template.TemplateException
import freemarker.template.TemplateModel
import freemarker.template.TemplateModelException
import freemarker.template.TemplateScalarModel
import java.util.Locale

/** What [PageDocumentRenderer] produced. */
sealed interface RenderOutcome {
    /** The complete document or fragment, at most the limit's bytes of UTF-8. */
    class Html(
        private val content: ByteArray,
    ) : RenderOutcome {
        val bytes: ByteArray get() = content.copyOf()
        val length: Int get() = content.size
        val text: String get() = String(content, Charsets.UTF_8)
    }

    /** A measurement: the exact UTF-8 length, the rendered bytes discarded. */
    data class Counted(
        val length: Long,
    ) : RenderOutcome

    /** The output passed its limit at the first excess byte; everything rendered was discarded. */
    data object Overflow : RenderOutcome

    /** A value could not be displayed under the presentation (`PresentationValueMismatch` or its digit limit). */
    data class ValueRejected(
        val limitExceeded: Boolean,
    ) : RenderOutcome
}

/**
 * Renders Pages documents, fragments and status documents from the packaged templates (#1347, behavior record §§4, 8
 * and 10). Every value is typed and plain; templates escape it once. The root element's `lang` and `dir` come from
 * the [SitePresentation] passed in, which also formats every value. The renderer reads no repository, request or file.
 */
class PageDocumentRenderer(
    observer: TemplateLookupObserver = TemplateLookupObserver.NONE,
) {
    private val engine = PagesTemplateEngine(observer)

    /** Renders [view] within [limit] UTF-8 bytes. [requestLocale] never selects a template or a format. */
    fun document(
        view: DocumentView,
        presentation: SitePresentation,
        limit: Long,
        requestLocale: Locale = Locale.ROOT,
        countOnly: Boolean = false,
    ): RenderOutcome {
        val model = DocumentModel(view, presentation, fragment = null)
        return run(limit, countOnly) { writer ->
            val directives = mapOf("slot" to SlotDirective(model, requestLocale), "filters" to FiltersDirective(model, requestLocale))
            val root = model.root() + directives
            engine.template(view.layout.resource, requestLocale).process(root, writer)
        }
    }

    /**
     * Renders one bound component as an htmx fragment: the component alone, no document wrapper, with the autofocus
     * target on its result heading. [view] supplies the same presentation context as the enclosing document.
     */
    fun fragment(
        view: DocumentView,
        instanceId: String,
        presentation: SitePresentation,
        limit: Long,
        requestLocale: Locale = Locale.ROOT,
    ): RenderOutcome {
        val component =
            view.slots.values
                .flatten()
                .firstOrNull { it.instanceId == instanceId }
                ?: throw IllegalArgumentException("No instance '$instanceId' in this document")
        val model = DocumentModel(view, presentation, fragment = instanceId)
        return run(limit, countOnly = false) { writer ->
            engine.template(component.template.resource, requestLocale).process(model.component(component), writer)
        }
    }

    /** Renders a standalone status document with the packaged status sheet [statusCss]. */
    fun status(
        view: StatusView,
        statusCss: String,
        presentation: SitePresentation,
        limit: Long,
        requestLocale: Locale = Locale.ROOT,
    ): RenderOutcome =
        run(limit, countOnly = false) { writer ->
            val root =
                mapOf(
                    "lang" to presentation.settings.locale.toLanguageTag(),
                    "dir" to presentation.direction,
                    "s" to
                        mapOf(
                            "title" to view.title,
                            "message" to view.message,
                            "code" to view.code,
                            "setting" to view.setting,
                            "style" to statusCss,
                        ),
                )
            engine.template(PartTemplate.STATUS.resource, requestLocale).process(root, writer)
        }

    private fun run(
        limit: Long,
        countOnly: Boolean,
        body: (BoundedUtf8Writer) -> Unit,
    ): RenderOutcome {
        require(limit > 0) { "A response limit is positive" }
        val writer = BoundedUtf8Writer(limit, keep = !countOnly)
        return try {
            body(writer)
            writer.close()
            if (countOnly) RenderOutcome.Counted(writer.count) else RenderOutcome.Html(writer.bytes())
        } catch (_: ResponseOverflow) {
            RenderOutcome.Overflow
        } catch (failure: TemplateException) {
            rejected(failure) ?: rethrow(failure)
        } catch (failure: PresentationValueMismatch) {
            rejected(failure) ?: rethrow(failure)
        } catch (failure: PresentationLimitExceeded) {
            rejected(failure) ?: rethrow(failure)
        }
    }

    private fun rethrow(failure: Throwable): Nothing = throw failure

    private fun rejected(failure: Throwable): RenderOutcome? {
        var cause: Throwable? = failure
        while (cause != null) {
            when (cause) {
                is ResponseOverflow -> return RenderOutcome.Overflow
                is PresentationValueMismatch -> return RenderOutcome.ValueRejected(limitExceeded = false)
                is PresentationLimitExceeded -> return RenderOutcome.ValueRejected(limitExceeded = true)
            }
            cause = cause.cause
        }
        return null
    }

    /** Prints the components of the slot named by `name`, each from its own fixed template, into the same output. */
    private inner class SlotDirective(
        private val model: DocumentModel,
        private val requestLocale: Locale,
    ) : TemplateDirectiveModel {
        override fun execute(
            env: Environment,
            params: MutableMap<Any?, Any?>,
            loopVars: Array<TemplateModel>,
            body: TemplateDirectiveBody?,
        ) {
            val name = (params["name"] as? TemplateScalarModel)?.asString ?: throw TemplateModelException("slot needs a name")
            for (component in model.view.slots[name].orEmpty()) {
                engine.template(component.template.resource, requestLocale).process(model.component(component), env.out)
            }
        }
    }

    /** Prints the generated filter form, or nothing for a page without query parameters. */
    private inner class FiltersDirective(
        private val model: DocumentModel,
        private val requestLocale: Locale,
    ) : TemplateDirectiveModel {
        override fun execute(
            env: Environment,
            params: MutableMap<Any?, Any?>,
            loopVars: Array<TemplateModel>,
            body: TemplateDirectiveBody?,
        ) {
            val filters = model.filters() ?: return
            engine.template(PartTemplate.FILTERS.resource, requestLocale).process(filters, env.out)
        }
    }
}
