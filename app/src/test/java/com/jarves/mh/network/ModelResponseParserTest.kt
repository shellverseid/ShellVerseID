package com.jarves.mh.network

import org.junit.Assert.assertEquals
import org.junit.Test

class ModelResponseParserTest {
    @Test
    fun parsesOpenAiStyleDataList() {
        val models = ModelResponseParser.parse(
            """{"data":[{"id":"model-b"},{"id":"model-a","display_name":"Model A"}]}""",
        )

        assertEquals(listOf("model-a", "model-b"), models.map { it.id })
        assertEquals("Model A", models.first().displayName)
    }

    @Test
    fun parsesModelsAndStringArrays() {
        assertEquals(
            listOf("alpha"),
            ModelResponseParser.parse("""{"models":[{"name":"alpha"}]}""").map { it.id },
        )
        assertEquals(
            listOf("alpha", "beta"),
            ModelResponseParser.parse("""["beta","alpha"]""").map { it.id },
        )
    }

    @Test
    fun marksFreeModelsFromPricingFlagsAndLabels() {
        val models = ModelResponseParser.parse(
            """{"data":[
                {"id":"paid/model"},
                {"id":"router/model:free"},
                {"id":"flag/model","free_endpoint":true},
                {"id":"label/model","labels":["Free Endpoint"]},
                {"id":"zero/model","pricing":{"prompt":"0","completion":"0","request":"0"}}
            ]}""",
        )

        assertEquals(
            setOf("router/model:free", "flag/model", "label/model", "zero/model"),
            models.filter { it.isFree }.map { it.id }.toSet(),
        )
        // Free models sort ahead of paid ones.
        assertEquals("paid/model", models.last().id)
    }

    @Test
    fun nvidiaCatalogKeysMatchApiModelIds() {
        val keys = NvidiaFreeCatalogParser.parse(
            """{"results":[{"resources":[
                {"name":"glm-5-3-flash","labels":[{"key":"publisher","values":["z-ai"]}]},
                {"name":"kimi-k3_1-pro","labels":[{"key":"publisher","values":["moonshotai"]}]}
            ]}]}""",
        )
        val models = markFreeModels(
            listOf(
                DiscoveredModel("qwen/qwen4-35b-a3b"),
                DiscoveredModel("z-ai/glm-5.3-flash"),
                DiscoveredModel("moonshotai/kimi-k3.1-pro"),
            ),
            keys,
        )

        assertEquals(
            listOf("moonshotai/kimi-k3.1-pro", "z-ai/glm-5.3-flash", "qwen/qwen4-35b-a3b"),
            models.map { it.id },
        )
        assertEquals(listOf(true, true, false), models.map { it.isFree })
    }

    @Test
    fun malformedResponseReturnsEmptyList() {
        assertEquals(emptyList<DiscoveredModel>(), ModelResponseParser.parse("not json"))
    }
}
