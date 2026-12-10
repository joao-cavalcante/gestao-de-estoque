package wms.backend.tarefas

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Pedido conferido e depois trocado de OC no Sankhya (OC 2418 → 2429, 10/12/2026). */
class OrdemCargaTrocadaTest {

    private fun oc(json: String?) = (Json.parseToJsonElement(json!!) as JsonObject)["ORDEMCARGA"]!!.jsonPrimitive.content

    @Test
    fun `troca a OC e mantem os outros campos`() {
        val novo = TarefasRepository.dadosComOrdemCarga("""{"NUNOTA":"99795","ORDEMCARGA":"2418","CODEMP":"1"}""", "2429")
        assertEquals("2429", oc(novo))
        assertEquals("1", (Json.parseToJsonElement(novo!!) as JsonObject)["CODEMP"]!!.jsonPrimitive.content)
    }

    @Test
    fun `mesma OC em formatos diferentes nao grava`() {
        assertNull(TarefasRepository.dadosComOrdemCarga("""{"ORDEMCARGA":"2418"}""", "2418.0"))
        assertNull(TarefasRepository.dadosComOrdemCarga("""{"ORDEMCARGA":"0"}""", null))
        assertNull(TarefasRepository.dadosComOrdemCarga("""{"ORDEMCARGA":""}""", "0"))
    }

    @Test
    fun `pedido tirado da OC fica sem OC`() {
        assertEquals("0", oc(TarefasRepository.dadosComOrdemCarga("""{"ORDEMCARGA":"2418"}""", "0")))
    }

    @Test
    fun `dados invalidos nao gravam`() {
        assertNull(TarefasRepository.dadosComOrdemCarga("nao-e-json", "2429"))
    }
}
