package wms.backend.ordemcarga

import wms.backend.mapaseparacao.TransporteOrdemCarga
import wms.backend.mapaseparacao.TransporteOrdemCarga.Transporte
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** OC = TGFORD (CODEMP + ORDEMCARGA): o número repete entre empresas (Negri: Matriz 68–2846 × Filial 1–70, 21/12/2026). */
class EmpresaDaOcTest {
    @Test
    fun `numero numa empresa so usa ela, aberta ou fechada`() {
        assertEquals(2, EmpresaDaOc.escolher(listOf(2 to "A")))
        assertEquals(1, EmpresaDaOc.escolher(listOf(1 to "F")))
    }

    @Test
    fun `numero repetido usa a unica aberta - OC 70 da Filial com a 70 da Matriz fechada`() {
        assertEquals(2, EmpresaDaOc.escolher(listOf(1 to "F", 2 to "A")))
    }

    @Test
    fun `numero repetido sem uma unica aberta nao escolhe`() {
        assertNull(EmpresaDaOc.escolher(listOf(1 to "A", 2 to "A")))
        assertNull(EmpresaDaOc.escolher(listOf(1 to "F", 2 to "F")))
        assertNull(EmpresaDaOc.escolher(emptyList()))
    }

    @Test
    fun `filtro SQL da empresa da OC`() {
        assertEquals("", EmpresaDaOc.filtroSql("C", null))
        val f = EmpresaDaOc.filtroSql("C", 2)
        assertTrue("NVL((SELECT EOC.CODEMPOC FROM TGFEMP EOC WHERE EOC.CODEMP = C.CODEMP), C.CODEMP) = 2" in f, f)
    }

    private val matriz = Transporte(motorista = "JOSE", placa = "AAA1111", veiculo = "VW", situacao = "F")
    private val filial = Transporte(motorista = "MARIA", placa = "BBB2222", veiculo = "FORD", situacao = "A")

    @Test
    fun `transporte por empresa nao mistura motorista nem situacao`() {
        val porEmpresa = mapOf(1 to matriz, 2 to filial)
        assertEquals("MARIA", TransporteOrdemCarga.escolher(porEmpresa, emptyMap(), 2)?.motorista)
        assertEquals("A", TransporteOrdemCarga.escolher(porEmpresa, mapOf(1 to "F", 2 to "A"), 2)?.situacao)
        assertEquals("F", TransporteOrdemCarga.escolher(porEmpresa, mapOf(1 to "F", 2 to "A"), 1)?.situacao)
        assertNull(TransporteOrdemCarga.escolher(porEmpresa, emptyMap(), 10))
    }

    @Test
    fun `transporte so com a situacao da empresa`() {
        val t = TransporteOrdemCarga.escolher(emptyMap(), mapOf(2 to "F"), 2)
        assertEquals("F", t?.situacao)
        assertNull(t?.motorista)
    }

    @Test
    fun `sem empresa vale a regra antiga - aberta se alguma estiver`() {
        val t = TransporteOrdemCarga.escolher(mapOf(1 to matriz, 2 to filial), mapOf(1 to "F", 2 to "A"), null)
        assertEquals("A", t?.situacao)
        assertEquals("JOSE", t?.motorista)
    }
}
