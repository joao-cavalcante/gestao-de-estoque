package wms.backend.usuarios

import wms.backend.auth.PERFIL_ADMIN
import wms.backend.auth.PERFIL_COORD_UNIDADE
import wms.backend.auth.nivelPerfil
import wms.backend.auth.veTodasUnidades

/**
 * Regras puras da gestão de usuários (05/12/2026). [minhas] = unidades de quem chama (null = todas,
 * EmpresasAcesso.permitidas).
 *  - Cada perfil só vê, cria e edita perfis abaixo do seu (nivelPerfil); o administrador mexe em todos.
 *  - Coordenador de unidade só gere usuários da unidade dele e só atribui ela.
 *  - Coordenador de unidade tem exatamente uma unidade; administrador e coordenador da empresa não guardam empresa.
 */
object GestaoUsuarios {

    val PERFIS_VALIDOS = setOf("ADMINISTRADOR", "COORDENADOR_EMPRESA", "COORDENADOR_UNIDADE", "OPERADOR", "ESTACAO", "TV")

    fun podeGerir(perfilQuemChama: String, minhas: Set<Int>?, alvoPerfil: String, alvoEmpresas: List<Int>): Boolean {
        if (perfilQuemChama == PERFIL_ADMIN) return true
        if (nivelPerfil(alvoPerfil) >= nivelPerfil(perfilQuemChama)) return false
        if (minhas == null) return true
        return alvoEmpresas.isNotEmpty() && alvoEmpresas.all { it in minhas }
    }

    /** Mensagem de erro, ou null se quem chama pode deixar o usuário com este perfil e estas empresas. */
    fun validarAtribuicao(perfilQuemChama: String, minhas: Set<Int>?, perfil: String, empresas: List<Int>): String? {
        if (perfil !in PERFIS_VALIDOS) return "perfil inválido"
        if (perfil == PERFIL_COORD_UNIDADE && empresas.distinct().size != 1) return "o coordenador de unidade precisa de uma unidade"
        if (perfilQuemChama == PERFIL_ADMIN) return null
        if (nivelPerfil(perfil) >= nivelPerfil(perfilQuemChama)) return "você não pode criar ou promover alguém a este perfil"
        if (minhas == null) return null
        if (empresas.isEmpty() || empresas.any { it !in minhas }) return "escolha uma unidade que você tem acesso"
        return null
    }

    /** Quem vê todas as unidades não guarda empresa (evita vínculo esquecido virar restrição depois). */
    fun empresasParaGravar(perfil: String, empresas: List<Int>): List<Int> = if (veTodasUnidades(perfil)) emptyList() else empresas
}
