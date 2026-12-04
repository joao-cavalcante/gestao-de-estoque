package wms.backend.auth

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*

/** Extrai e valida o Bearer token, sem responder nada — só checagem. */
fun ApplicationCall.autenticado(): ClaimsToken? {
    val header = request.headers[HttpHeaders.Authorization] ?: return null
    val token = header.removePrefix("Bearer ").trim()
    if (token.isBlank()) return null
    return JwtService.validar(token)
}

/**
 * Usar como `val claims = call.exigirAuth() ?: return@get` no início de
 * toda rota protegida — já responde 401 e a chamada `return@get` na rota
 * interrompe o handler.
 */
suspend fun ApplicationCall.exigirAuth(): ClaimsToken? {
    val claims = autenticado()
    if (claims == null) {
        respond(HttpStatusCode.Unauthorized, mapOf("erro" to "token ausente ou inválido"))
        return null
    }
    // Tenant suspenso/cancelado pelo Painel Master: o token (ainda dentro das 8h) para de valer. 401 = o front encerra
    // a sessão e volta pro login, que mostra "instalação desativada".
    if (!EstadoTenant.permiteAcesso(claims.tenantId)) {
        respond(HttpStatusCode.Unauthorized, mapOf("erro" to "instalação desativada — fale com o suporte do WMS", "codigo" to "TENANT_DESATIVADO"))
        return null
    }
    // Conta de TV (perfil TV, ex.: "TV Expedição") só enxerga a TV — qualquer outra rota é barrada aqui,
    // num ponto só (toda rota protegida passa por exigirAuth/exigirAdmin).
    if (claims.perfil == PERFIL_TV && !request.local.uri.startsWith("/api/tv") && !request.local.uri.startsWith("/api/auth")) {
        respond(HttpStatusCode.Forbidden, mapOf("erro" to "conta de TV só acessa a TV de conferência"))
        return null
    }
    return claims
}

/** Perfil de conta de dispositivo da TV de expedição (tratada como estação: não é pessoa). */
const val PERFIL_TV = "TV"

/** Administrador do sistema: tudo, todas as empresas, e o único que cria/edita outro administrador. */
const val PERFIL_ADMIN = "ADMINISTRADOR"

/**
 * Diretoria (04/12/2026): as mesmas telas e funções do administrador (menu Administração, TV, Planta, sem restrição
 * de TOP/balança), mas presa às empresas vinculadas (EmpresasAcesso) e sem poder mexer em administrador.
 */
const val PERFIL_DIRETORIA = "DIRETORIA"

/** Perfis com acesso de administração (telas e funções). Quem vê todas as empresas é só o [PERFIL_ADMIN]. */
fun ehGestor(perfil: String?): Boolean = perfil == PERFIL_ADMIN || perfil == PERFIL_DIRETORIA

/** Permissão TV_CONFERENCIA: perfil TV, administrador ou diretoria (sistema de permissão atual é por perfil). */
fun podeVerTv(claims: ClaimsToken): Boolean = claims.perfil == PERFIL_TV || ehGestor(claims.perfil)

/** Mesma coisa, mas também exige perfil de administração (ADMINISTRADOR ou DIRETORIA). */
suspend fun ApplicationCall.exigirAdmin(): ClaimsToken? {
    val claims = exigirAuth() ?: return null
    if (!ehGestor(claims.perfil)) {
        respond(HttpStatusCode.Forbidden, mapOf("erro" to "requer perfil ADMINISTRADOR ou DIRETORIA"))
        return null
    }
    return claims
}
