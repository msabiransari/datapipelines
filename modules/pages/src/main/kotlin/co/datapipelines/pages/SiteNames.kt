package co.datapipelines.pages

import co.datapipelines.pages.internal.PageCompiler

/** One name rule for a page's `site` field and a site record: a lowercase ASCII slug of 1 to 63 characters. */
object SiteNames {
    fun valid(name: String): Boolean = PageCompiler.SITE.matches(name)
}
