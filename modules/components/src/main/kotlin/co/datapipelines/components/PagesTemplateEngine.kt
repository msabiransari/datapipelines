package co.datapipelines.components

import freemarker.cache.ClassTemplateLoader
import freemarker.cache.TemplateLoader
import freemarker.core.HTMLOutputFormat
import freemarker.core.TemplateClassResolver
import freemarker.template.Configuration
import freemarker.template.SimpleObjectWrapper
import freemarker.template.Template
import freemarker.template.TemplateExceptionHandler
import java.io.Reader
import java.util.Locale

/** Sees every template name the engine asks its loader for, in order. The packaged-archive suite records them. */
fun interface TemplateLookupObserver {
    fun lookedUp(name: String)

    companion object {
        /** Records nothing. */
        val NONE: TemplateLookupObserver = TemplateLookupObserver { }
    }
}

/**
 * The dedicated classpath-only FreeMarker configuration of behavior record §10: one loader rooted at
 * [PagesTemplates.ROOT], HTML output with auto-escaping enforced, no localized lookup, no `?api` and no `?new`, plain
 * maps and lists only (no bean wrapper), exceptions rethrown. It is separate from the workspace template engine.
 */
internal class PagesTemplateEngine(
    observer: TemplateLookupObserver,
) {
    private val configuration =
        Configuration(Configuration.VERSION_2_3_35).apply {
            templateLoader = ObservingLoader(ClassTemplateLoader(PagesTemplateEngine::class.java, PagesTemplates.ROOT), observer)
            recognizeStandardFileExtensions = false
            outputFormat = HTMLOutputFormat.INSTANCE
            autoEscapingPolicy = Configuration.ENABLE_IF_SUPPORTED_AUTO_ESCAPING_POLICY
            localizedLookup = false
            isAPIBuiltinEnabled = false
            newBuiltinClassResolver = TemplateClassResolver.ALLOWS_NOTHING_RESOLVER
            objectWrapper = SimpleObjectWrapper(Configuration.VERSION_2_3_35)
            templateExceptionHandler = TemplateExceptionHandler.RETHROW_HANDLER
            logTemplateExceptions = false
            wrapUncheckedExceptions = true
            fallbackOnNullLoopVariable = false
            defaultEncoding = "UTF-8"
            locale = Locale.ROOT
            numberFormat = "computer"
            booleanFormat = "c"
            whitespaceStripping = true
        }

    /**
     * The template at [resource], a fixed path from the catalog. [requestLocale] is the caller's locale: with localized
     * lookup off it selects nothing, which is the point (behavior record S6).
     */
    fun template(
        resource: String,
        requestLocale: Locale,
    ): Template = configuration.getTemplate(resource, requestLocale)

    private class ObservingLoader(
        private val delegate: TemplateLoader,
        private val observer: TemplateLookupObserver,
    ) : TemplateLoader by delegate {
        override fun findTemplateSource(name: String): Any? {
            observer.lookedUp(name)
            return delegate.findTemplateSource(name)
        }

        override fun getReader(
            templateSource: Any,
            encoding: String,
        ): Reader = delegate.getReader(templateSource, encoding)
    }
}
