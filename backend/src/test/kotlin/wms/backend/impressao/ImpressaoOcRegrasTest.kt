package wms.backend.impressao

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Fila de impressão por empresa (V92): a impressora da empresa 2 não pode pegar OC da empresa 1 (07/12/2026). */
class ImpressaoOcRegrasTest {

    @Test
    fun `agente da empresa 2 nao pega job da empresa 1`() {
        assertFalse(ImpressaoOcRegras.agentePodePegar(setOf(2), 1))
        assertTrue(ImpressaoOcRegras.agentePodePegar(setOf(2), 2))
        assertTrue(ImpressaoOcRegras.agentePodePegar(setOf(1, 2), 1))
    }

    @Test
    fun `agente sem restricao pega tudo e job sem empresa sai em qualquer agente`() {
        assertTrue(ImpressaoOcRegras.agentePodePegar(null, 1))
        assertTrue(ImpressaoOcRegras.agentePodePegar(null, null))
        assertTrue(ImpressaoOcRegras.agentePodePegar(setOf(2), null))
        assertTrue(ImpressaoOcRegras.agentePodePegar(emptySet(), null))
        assertFalse(ImpressaoOcRegras.agentePodePegar(emptySet(), 1))
    }

    @Test
    fun `empresa do job so quando a OC e de uma empresa`() {
        assertEquals(2, ImpressaoOcRegras.codempDaOc(listOf(2)))
        assertEquals(2, ImpressaoOcRegras.codempDaOc(listOf(2, 2)))
        assertNull(ImpressaoOcRegras.codempDaOc(listOf(1, 2)))
        assertNull(ImpressaoOcRegras.codempDaOc(emptyList()))
    }

    @Test
    fun `mesma OC de empresas diferentes nao e o mesmo job`() {
        assertFalse(ImpressaoOcRegras.mesmoJob(null, null, 2, 1))
        assertTrue(ImpressaoOcRegras.mesmoJob(null, null, 2, 2))
        assertTrue(ImpressaoOcRegras.mesmoJob(null, null, 2, null))
        assertTrue(ImpressaoOcRegras.mesmoJob("10,20", "20,10", 1, 1))
        assertFalse(ImpressaoOcRegras.mesmoJob("10", "20", 1, 1))
    }
}
