package co.datapipelines.web.ui

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** promotion-tree-walk R9 (§F) — the route an API object row decodes to and the one key sentence a created route shows. */
class PromotionApiObjectTest {
    @Test
    fun `a route key decodes to its method and path - a bare path is GET, every other family and an unknown word is null`() {
        PromotionApiObject.route("api_endpoint", "/acme/v1/orders") shouldBe PromotionApiObject.Route("GET", "/acme/v1/orders")
        PromotionApiObject.route("api_endpoint", "POST /acme/v1/orders") shouldBe PromotionApiObject.Route("POST", "/acme/v1/orders")
        PromotionApiObject.route("api_endpoint", "GET /acme/v1/orders").shouldBeNull()
        PromotionApiObject.route("api_endpoint", "post /acme/v1/orders").shouldBeNull()
        PromotionApiObject.route("api_endpoint", null).shouldBeNull()
        PromotionApiObject.route("pipeline", "/acme/v1/orders").shouldBeNull()
    }

    @Test
    fun `the callable sentence counts the keys and says paths for a variable path`() {
        PromotionApiObject.keySentence("/a/v1/x", 1, 1) shouldBe
            PromotionApiObject.KeySentence("callable", "1 key there can call this API now")
        PromotionApiObject.keySentence("/a/v1/x", 3, 2) shouldBe
            PromotionApiObject.KeySentence("callable", "3 keys there can call this API now")
        PromotionApiObject.keySentence("/a/v1/{r}", 1, 1) shouldBe
            PromotionApiObject.KeySentence("callable", "1 key there can call at least one of its paths now")
        PromotionApiObject.keySentence("/a/v1/{r}", 2, 1) shouldBe
            PromotionApiObject.KeySentence("callable", "2 keys there can call at least one of its paths now")
    }

    @Test
    fun `no live key - nothing bound is unbound, a bound folder with no live key is no-live-key, an absent number is no sentence`() {
        PromotionApiObject.keySentence("/a/v1/x", 0, 0) shouldBe PromotionApiObject.KeySentence("unbound", PromotionApiObject.UNBOUND)
        PromotionApiObject.keySentence("/a/v1/x", 0, 1) shouldBe
            PromotionApiObject.KeySentence("no-live-key", PromotionApiObject.NO_LIVE_KEY)
        PromotionApiObject.keySentence("/a/v1/x", null, 0).shouldBeNull()
        PromotionApiObject.keySentence("/a/v1/x", 0, null).shouldBeNull()
        PromotionApiObject.UNBOUND.contains("binds a key first") shouldBe false
    }
}
