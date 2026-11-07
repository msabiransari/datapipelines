package co.datapipelines.web.ui.site

import co.datapipelines.web.ui.ShellPage
import jakarta.servlet.http.HttpServletResponse
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping

/**
 * Site v2 batch 2's intent pages (111 §A) — seven more routes in the exact shape of
 * [SitePagesController]: GET-only, anonymous, constant content, no datastore and no principal.
 * Its own controller because detekt's TooManyFunctions floor is part of the guard set, and
 * because the batch is a unit: everything the seven pages need lives beside each other.
 */
@Controller
class SiteV2Batch2Controller : ShellPage {
    // ---- Site v2 batch 2 (111): seven more intent pages. Same shape: GET, anonymous, no DB read.
    @GetMapping("/compare/fivetran-airbyte")
    fun compareFivetranAirbyte(
        model: Model,
        response: HttpServletResponse,
    ): String = PublicPage.render(model, response, SitePages.COMPARE_FIVETRAN, faq = SiteFaqsBatch2.COMPARE_FIVETRAN)

    @GetMapping("/compare/postgres-only")
    fun comparePostgresOnly(
        model: Model,
        response: HttpServletResponse,
    ): String = PublicPage.render(model, response, SitePages.COMPARE_POSTGRES_ONLY, faq = SiteFaqsBatch2.COMPARE_POSTGRES_ONLY)

    /**
     * 173 §B — the Dagster vs Airflow editorial comparison, beside the other two comparison
     * pages here rather than in [SitePagesController], which sits at detekt's function
     * ceiling. Same shape: GET, anonymous, constant, under the `/compare/` allowlist glob.
     */
    @GetMapping("/compare/dagster-vs-airflow")
    fun compareDagsterAirflow(
        model: Model,
        response: HttpServletResponse,
    ): String = PublicPage.render(model, response, SitePages.COMPARE_DAGSTER_AIRFLOW, faq = SiteFaqsCluster.COMPARE_DAGSTER_AIRFLOW)

    @GetMapping("/tableau/prep-vs-pipelines-as-code")
    fun tableauPrep(
        model: Model,
        response: HttpServletResponse,
    ): String = PublicPage.render(model, response, SitePages.TABLEAU_PREP, faq = SiteFaqsBatch2.TABLEAU_PREP)

    @GetMapping("/tableau/extracts-alerts-dashboards")
    fun tableauRoadmap(
        model: Model,
        response: HttpServletResponse,
    ): String = PublicPage.render(model, response, SitePages.TABLEAU_ROADMAP, faq = SiteFaqsBatch2.TABLEAU_ROADMAP)

    @GetMapping("/for/agencies")
    fun forAgencies(
        model: Model,
        response: HttpServletResponse,
    ): String = PublicPage.render(model, response, SitePages.FOR_AGENCIES, faq = SiteFaqsBatch2.FOR_AGENCIES)

    @GetMapping("/for/saas-teams")
    fun forSaasTeams(
        model: Model,
        response: HttpServletResponse,
    ): String = PublicPage.render(model, response, SitePages.FOR_SAAS_TEAMS, faq = SiteFaqsBatch2.FOR_SAAS_TEAMS)

    @GetMapping("/for/analysts")
    fun forAnalysts(
        model: Model,
        response: HttpServletResponse,
    ): String = PublicPage.render(model, response, SitePages.FOR_ANALYSTS, faq = SiteFaqsBatch2.FOR_ANALYSTS)

    // ---- 119: the pricing page (§C.4) and the learned-semantic-layer page (§B) joined this
    // controller for the same reason the batch-2 pages did: SitePagesController sits at the
    // detekt function ceiling, and these are the same shape — GET, anonymous, constant.
    @GetMapping("/pricing")
    fun pricing(
        model: Model,
        response: HttpServletResponse,
    ): String = PublicPage.render(model, response, SitePages.PRICING, faq = SiteFaqs.PRICING)

    // 855: the services page, same shape — GET, anonymous, constant; FAQ from SiteFaqs.SERVICES.
    @GetMapping("/services")
    fun services(
        model: Model,
        response: HttpServletResponse,
    ): String = PublicPage.render(model, response, SitePages.SERVICES, faq = SiteFaqs.SERVICES)

    @GetMapping("/semantic-layer")
    fun semanticLayer(
        model: Model,
        response: HttpServletResponse,
    ): String = PublicPage.render(model, response, SitePages.SEMANTIC_LAYER, faq = SiteFaqs.SEMANTIC_LAYER)
}
