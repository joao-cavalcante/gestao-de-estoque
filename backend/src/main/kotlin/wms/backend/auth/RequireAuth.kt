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
    // num ponto só (toda rota protegida passa por exigirAuth).
    if (claims.perfil == PERFIL_TV && !request.local.uri.startsWith("/api/tv") && !request.local.uri.startsWith("/api/auth")) {
        respond(HttpStatusCode.Forbidden, mapOf("erro" to "conta de TV só acessa a TV de conferência"))
        return null
    }
    return claims
}

/** Perfil de conta de dispositivo da TV de expedição (tratada como estação: não é pessoa). */
const val PERFIL_TV = "TV"

/**
 * Perfis de gestão (05/12/2026, DECISÃO DE PRODUTO — substitui a DIRETORIA de 04/12):
 *   ADMINISTRADOR        — manda e configura tudo (configuração técnica é só dele), todas as unidades;
 *   COORDENADOR_EMPRESA  — gestão de todas as unidades (usuários, crachás, vínculos de balança, TV);
 *   COORDENADOR_UNIDADE  — a mesma gestão, só na unidade (CODEMP) dele.
 * Cada um só cria/edita perfis abaixo do seu ([nivelPerfil]).
 */
const val PERFIL_ADMIN = "ADMINISTRADOR"
const val PERFIL_COORD_EMPRESA = "COORDENADOR_EMPRESA"
const val PERFIL_COORD_UNIDADE = "COORDENADOR_UNIDADE"

/** Perfis com acesso às telas de gestão. */
fun ehGestor(perfil: String?): Boolean = perfil == PERFIL_ADMIN || perfil == PERFIL_COORD_EMPRESA || perfil == PERFIL_COORD_UNIDADE

/** Perfis que veem todas as unidades, sem olhar o vínculo de empresa. */
fun veTodasUnidades(perfil: String?): Boolean = perfil == PERFIL_ADMIN || perfil == PERFIL_COORD_EMPRESA

/** Hierarquia: 3 administrador, 2 coordenador da empresa, 1 coordenador de unidade, 0 operação (operador, estação, TV). */
fun nivelPerfil(perfil: String?): Int = when (perfil) {
    PERFIL_ADMIN -> 3
    PERFIL_COORD_EMPRESA -> 2
    PERFIL_COORD_UNIDADE -> 1
    else -> 0
}

/** Permissão TV_CONFERENCIA: perfil TV ou gestão (sistema de permissão atual é por perfil). */
fun podeVerTv(claims: ClaimsToken): Boolean = claims.perfil == PERFIL_TV || ehGestor(claims.perfil)

/** Telas de gestão: administrador e coordenadores. */
suspend fun ApplicationCall.exigirGestor(): ClaimsToken? {
    val claims = exigirAuth() ?: return null
    if (!ehGestor(claims.perfil)) {
        respond(HttpStatusCode.Forbidden, mapOf("erro" to "requer perfil de gestão (administrador ou coordenador)"))
        return null
    }
    return claims
}

/** Configuração técnica (TOPs/conferência, balança, planta, ressincronização): só o administrador do sistema. */
suspend fun ApplicationCall.exigirAdminSistema(): ClaimsToken? {
    val claims = exigirAuth() ?: return null
    if (claims.perfil != PERFIL_ADMIN) {
        respond(HttpStatusCode.Forbidden, mapOf("erro" to "só o administrador do sistema altera configurações"))
        return null
    }
    return claims
}
