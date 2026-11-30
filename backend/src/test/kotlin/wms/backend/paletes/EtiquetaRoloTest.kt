package wms.backend.paletes

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse

/** 30/11/2026 — rolo de etiquetas: só "P" + 7 dígitos é etiqueta de palete (o resto segue como código de produto). */
class EtiquetaRoloTest {
    @Test
    fun `reconhece o codigo da etiqueta de palete`() {
        assertTrue(Paletes.ehEtiqueta("P0000123"))
        assertTrue(Paletes.ehEtiqueta(" p0000123 "))
        assertFalse(Paletes.ehEtiqueta("P123"))
        assertFalse(Paletes.ehEtiqueta("7891234567890"))
        assertFalse(Paletes.ehEtiqueta("P00001234"))
        assertEquals("P0000042", Paletes.uma(42))
    }
}
