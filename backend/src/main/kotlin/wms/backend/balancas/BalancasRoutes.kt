package wms.backend.balancas

import io.ktor.http.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import wms.backend.auth.exigirAdminSistema
import wms.backend.auth.exigirGestor
import wms.backend.auth.exigirAuth
import wms.backend.permissoes.PermissoesRecurso
import java.util.UUID

/** V89: empresa que quem chama pode dar à balança (quem tem restrição só as dele; null = todas, só sem restrição). */
private fun empresaPermitida(claims: wms.backend.auth.ClaimsToken, codemp: Int?): Boolean {
    val minhas = wms.backend.permissoes.EmpresasAcesso.permitidas(claims) ?: return true
    return codemp != null && codemp in minhas
}

/** Balança pelo id da rota, só se for de uma empresa que quem chama vê; responde 400/404 e devolve null. */
private suspend fun io.ktor.server.application.ApplicationCall.balancaVisivel(claims: wms.backend.auth.ClaimsToken): BalancaDto? {
    val id = parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        ?: run { respond(HttpStatusCode.BadRequest, mapOf("erro" to "id inválido")); return null }
    val b = BalancasRepository.buscarPorId(claims.tenantId, id)?.takeIf { BalancasRepository.daEmpresa(claims, it) }
        ?: run { respond(HttpStatusCode.NotFound, mapOf("erro" to "balança não encontrada")); return null }
    return b
}

fun Route.balancasRoutes() {
    route("/api/balancas") {

        get {
            val claims = call.exigirGestor() ?: return@get
            call.respond(BalancasRepository.listar(claims.tenantId).filter { BalancasRepository.daEmpresa(claims, it) })
        }

        get("/ativas") {
            val claims = call.exigirGestor() ?: return@get
            call.respond(BalancasRepository.listarAtivas(claims.tenantId).filter { BalancasRepository.daEmpresa(claims, it) })
        }

        /** Balanças que a conta logada pode usar na conferência (PermissoesRecurso; admin vê todas). */
        get("/minhas") {
            val claims = call.exigirAuth() ?: return@get
            call.respond(BalancasRepository.listarParaUsuario(claims))
        }

        /** Usuários autorizados da balança (admin). Lista vazia = sem restrição. */
        get("/{id}/usuarios") {
            val claims = call.exigirGestor() ?: return@get
            val id = UUID.fromString((call.balancaVisivel(claims) ?: return@get).id)
            call.respond(UsuariosAutorizadosDto(BalancasRepository.listarUsuarios(claims.tenantId, id)))
        }

        put("/{id}/usuarios") {
            val claims = call.exigirGestor() ?: return@put
            val id = UUID.fromString((call.balancaVisivel(claims) ?: return@put).id)
            val req = call.receive<UsuariosAutorizadosDto>()
            val ids = req.usuarioIds.mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
            BalancasRepository.definirUsuarios(claims.tenantId, id, ids.distinct())
            call.respond(UsuariosAutorizadosDto(ids.distinct().map { it.toString() }))
        }

        post {
            val claims = call.exigirAdminSistema() ?: return@post
            val req = call.receive<SalvarBalancaRequest>()
            if (!empresaPermitida(claims, req.codemp)) {
                return@post call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "escolha uma empresa que você tem acesso"))
            }
            call.respond(HttpStatusCode.Created, BalancasRepository.criar(claims.tenantId, req))
        }

        patch("/{id}") {
            val claims = call.exigirAdminSistema() ?: return@patch
            val id = UUID.fromString((call.balancaVisivel(claims) ?: return@patch).id)
            val req = call.receive<SalvarBalancaRequest>()
            if (!empresaPermitida(claims, req.codemp)) {
                return@patch call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "escolha uma empresa que você tem acesso"))
            }
            if (!BalancasRepository.atualizar(claims.tenantId, id, req)) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "balança não encontrada"))
                return@patch
            }
            call.respond(mapOf("ok" to true))
        }

        get("/{id}/capturar-peso") {
            val claims = call.exigirAuth() ?: return@get
            val id = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                ?: return@get call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "id inválido"))

            val balanca = BalancasRepository.buscarPorId(claims.tenantId, id)?.takeIf { BalancasRepository.daEmpresa(claims, it) }
                ?: return@get call.respond(HttpStatusCode.NotFound, mapOf("erro" to "balança não encontrada"))
            if (!PermissoesRecurso.podeUsarBalanca(claims, id)) {
                return@get call.respond(
                    HttpStatusCode.Forbidden,
                    mapOf("codigo" to "BALANCA_NAO_AUTORIZADA", "erro" to "Você não tem permissão para usar esta balança."),
                )
            }

            if (balanca.tipoComunicacao != "HTTP") {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "captura via servidor só é suportada para tipoComunicacao=HTTP (demais tipos são lidos pelo agente local, no navegador)"))
                return@get
            }

            try {
                val peso = BalancaHttpClient.lerPeso(balanca)
                call.respond(PesoCapturadoDto(peso))
            } catch (e: BalancaHttpException) {
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to e.message))
            }
        }

        delete("/{id}") {
            val claims = call.exigirAdminSistema() ?: return@delete
            val id = UUID.fromString((call.balancaVisivel(claims) ?: return@delete).id)
            if (!BalancasRepository.remover(claims.tenantId, id)) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "balança não encontrada"))
                return@delete
            }
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

