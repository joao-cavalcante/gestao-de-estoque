package wms.backend.usuarios

import kotlinx.serialization.Serializable

@Serializable
data class UsuarioDto(
    val id: String,
    val nome: String,
    val email: String,
    val perfil: String,
    val ativo: Boolean,
    val crachaoCodigo: String? = null,
    /** MANHA | NOITE | null — exibido no header global ("Unidade / Turno"). */
    val turno: String? = null,
    /** TSIUSU.CODUSU do usuário no Sankhya (app.users.codigo_erp) — vira TGFCON2.CODUSUCONF ao finalizar. */
    val codusuSankhya: Int? = null,
    /** V80 — empresas (CODEMP) que o usuário vê; vazio = todas. */
    val empresas: List<Int> = emptyList(),
    /** V91 — login por e-mail cai na troca obrigatória de senha. */
    val deveRedefinirSenha: Boolean = false,
)

@Serializable
data class CriarUsuarioRequest(
    val nome: String,
    val email: String,
    val senha: String,
    val perfil: String = "OPERADOR",
    val turno: String? = null,
    val codusuSankhya: Int? = null,
    val empresas: List<Int> = emptyList(),
)

@Serializable
data class AtualizarUsuarioRequest(
    val nome: String? = null,
    val perfil: String? = null,
    val ativo: Boolean? = null,
    /** Mesma convenção dos campos acima: null = não mexe (não dá pra "limpar" o turno por aqui, só trocar). */
    val turno: String? = null,
    /** true = grava [codusuSankhya] (inclusive null, pra limpar o vínculo); false = não mexe. */
    val alterarCodusuSankhya: Boolean = false,
    val codusuSankhya: Int? = null,
    /** null = não mexe; lista (inclusive vazia = todas) substitui as empresas do usuário. */
    val empresas: List<Int>? = null,
    /** V91 — null = não mexe. */
    val deveRedefinirSenha: Boolean? = null,
)

@Serializable
data class EmpresaDto(val codemp: Int, val nome: String)

@Serializable
data class AlterarSenhaRequest(
    val senhaAtual: String? = null, // null quando quem altera é ADMINISTRADOR alterando outro usuário
    val senhaNova: String,
)

@Serializable
data class LoginRequest(val email: String, val senha: String)

@Serializable
data class LoginResponse(val token: String, val usuario: UsuarioDto, val tenantSlug: String)

@Serializable
data class DefinirCrachaRequest(val crachaoCodigo: String?)
