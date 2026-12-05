package wms.backend.usuarios

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Hierarquia de perfis (05/12/2026): administrador > coordenador da empresa > coordenador de unidade > operação. */
class GestaoUsuariosTest {
    private val ADM = "ADMINISTRADOR"
    private val EMP = "COORDENADOR_EMPRESA"
    private val UNI = "COORDENADOR_UNIDADE"

    @Test
    fun `administrador gere todos e atribui qualquer perfil`() {
        assertTrue(GestaoUsuarios.podeGerir(ADM, null, ADM, emptyList()))
        assertTrue(GestaoUsuarios.podeGerir(ADM, null, EMP, emptyList()))
        assertNull(GestaoUsuarios.validarAtribuicao(ADM, null, ADM, emptyList()))
        assertNull(GestaoUsuarios.validarAtribuicao(ADM, null, UNI, listOf(2)))
    }

    @Test
    fun `coordenador da empresa gere abaixo dele em todas as unidades, mas nao outro coordenador da empresa nem administrador`() {
        assertTrue(GestaoUsuarios.podeGerir(EMP, null, UNI, listOf(2)))
        assertTrue(GestaoUsuarios.podeGerir(EMP, null, "OPERADOR", listOf(10)))
        assertFalse(GestaoUsuarios.podeGerir(EMP, null, EMP, emptyList()))
        assertFalse(GestaoUsuarios.podeGerir(EMP, null, ADM, emptyList()))
        assertNull(GestaoUsuarios.validarAtribuicao(EMP, null, UNI, listOf(10)))
        assertNotNull(GestaoUsuarios.validarAtribuicao(EMP, null, EMP, emptyList()))
        assertNotNull(GestaoUsuarios.validarAtribuicao(EMP, null, ADM, emptyList()))
    }

    @Test
    fun `coordenador de unidade so gere operacao da propria unidade`() {
        val minhas = setOf(2)
        assertTrue(GestaoUsuarios.podeGerir(UNI, minhas, "OPERADOR", listOf(2)))
        assertTrue(GestaoUsuarios.podeGerir(UNI, minhas, "ESTACAO", listOf(2)))
        assertFalse(GestaoUsuarios.podeGerir(UNI, minhas, "OPERADOR", listOf(1)))
        assertFalse(GestaoUsuarios.podeGerir(UNI, minhas, "OPERADOR", emptyList()))
        assertFalse(GestaoUsuarios.podeGerir(UNI, minhas, UNI, listOf(2)))
        assertNull(GestaoUsuarios.validarAtribuicao(UNI, minhas, "OPERADOR", listOf(2)))
        assertNotNull(GestaoUsuarios.validarAtribuicao(UNI, minhas, "OPERADOR", listOf(1)))
        assertNotNull(GestaoUsuarios.validarAtribuicao(UNI, minhas, "OPERADOR", emptyList()))
        assertNotNull(GestaoUsuarios.validarAtribuicao(UNI, minhas, UNI, listOf(2)))
    }

    @Test
    fun `coordenador de unidade precisa de exatamente uma unidade e perfil desconhecido e recusado`() {
        assertNotNull(GestaoUsuarios.validarAtribuicao(ADM, null, UNI, emptyList()))
        assertNotNull(GestaoUsuarios.validarAtribuicao(ADM, null, UNI, listOf(1, 2)))
        assertNotNull(GestaoUsuarios.validarAtribuicao(ADM, null, "DIRETORIA", listOf(1)))
    }

    @Test
    fun `quem ve todas as unidades nao guarda empresa`() {
        assertEquals(emptyList(), GestaoUsuarios.empresasParaGravar(EMP, listOf(1)))
        assertEquals(emptyList(), GestaoUsuarios.empresasParaGravar(ADM, listOf(1)))
        assertEquals(listOf(1), GestaoUsuarios.empresasParaGravar(UNI, listOf(1)))
    }
}
