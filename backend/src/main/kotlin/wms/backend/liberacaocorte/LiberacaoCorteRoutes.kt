package wms.backend.liberacaocorte

import io.ktor.http.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import wms.backend.auth.exigirAuth
import wms.backend.tenancy.TenantRepository

/**
 * Liberação de corte — tela de supervisor + endpoints usados também pelo
 * modal inline no fim da conferência. JWT-auth (tenant vem do claim); o slug
 * é resolvido só pras chamadas Sankhya.
 *
 * A autorização de verdade da MUTAÇÃO é o usuário/senha do liberador validado
 * no Sankhya (LiberacaoLimitesSP.validarSenhaUsuario) — igual ao legado.
 */
fun Route.liberacaoCorteRoutes() {
    route("/api/liberacao-corte") {

        /**
         * Conferências travadas em TGFCON2.STATUS='C'. Revalida cada uma contra
         * o Sankhya — as que já não estão mais em corte (ou estão presas sem
         * itens) são fechadas localmente e não aparecem.
         */
        get {
            val claims = call.exigirAuth() ?: return@get
            val slug = TenantRepository.buscarPorId(claims.tenantId)?.slug
            try {
                if (slug == null) {
                    call.respond(wms.backend.permissoes.EmpresasAcesso.filtrar(claims, LiberacaoCorteRepository.listarAguardandoCorte(claims.tenantId)) { codempNota(claims, it.nunota) })
                } else {
                    call.respond(wms.backend.permissoes.EmpresasAcesso.filtrar(claims, LiberacaoCorteService.listarRevalidando(slug, claims.tenantId)) { codempNota(claims, it.nunota) })
                }
            } catch (e: Exception) {
                // Falha ao revalidar (Sankhya fora) — devolve a lista local crua, sem travar a tela.
                call.respond(wms.backend.permissoes.EmpresasAcesso.filtrar(claims, LiberacaoCorteRepository.listarAguardandoCorte(claims.tenantId)) { codempNota(claims, it.nunota) })
            }
        }

        /** Itens pendentes de liberação de uma conferência. */
        get("/pendentes") {
            val claims = call.exigirAuth() ?: return@get
            val nuconf = call.request.queryParameters["nuconf"]?.toIntOrNull()
                ?: return@get call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'nuconf' precisa ser um número"))
            if (!conferenciaPermitida(claims, nuconf)) {
                return@get call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "Esta conferência é de uma empresa que o seu usuário não acessa."))
            }
            val slug = TenantRepository.buscarPorId(claims.tenantId)?.slug
                ?: return@get call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant não encontrado"))
            try {
                call.respond(LiberacaoCorteService.listarPendentes(slug, claims.tenantId, nuconf))
            } catch (e: LiberacaoCorteService.LiberacaoCorteException) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to (e.message ?: "falha")))
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to (e.message ?: "falha ao consultar o Sankhya")))
            }
        }

        /** Etapa 1 do modal: valida usuário/senha do liberador no Sankhya. */
        post("/validar-liberador") {
            val claims = call.exigirAuth() ?: return@post
            val body = call.receive<ValidarLiberadorRequest>()
            val slug = TenantRepository.buscarPorId(claims.tenantId)?.slug
                ?: return@post call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant não encontrado"))
            try {
                LiberacaoCorteService.validarLiberador(slug, body.usuario, body.senha)
                call.respond(mapOf("ok" to true))
            } catch (e: LiberacaoCorteService.LiberacaoCorteException) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to (e.message ?: "usuário ou senha inválidos")))
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to (e.message ?: "falha ao validar no Sankhya")))
            }
        }

        /** Etapa 2 do modal: libera ('S') ou nega ('N') os itens selecionados. */
        post("/liberar") {
            val claims = call.exigirAuth() ?: return@post
            val body = call.receive<LiberarCorteRequest>()
            if (!conferenciaPermitida(claims, body.nuconf)) {
                return@post call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "Esta conferência é de uma empresa que o seu usuário não acessa."))
            }
            val slug = TenantRepository.buscarPorId(claims.tenantId)?.slug
                ?: return@post call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant não encontrado"))
            try {
                val n = LiberacaoCorteService.liberarOuNegar(
                    slug, claims.tenantId, body.nuconf, body.usuario, body.senha, body.liberar, body.sequencias, body.obs,
                    usuarioTorre = runCatching { wms.backend.usuarios.UsuariosRepository.buscarPorId(claims.tenantId, claims.userId)?.nome }.getOrNull(),
                )
                val sessao = runCatching {
                    wms.backend.separacao.SeparacaoRepository.buscarNunotaPorNuconf(claims.tenantId, body.nuconf)
                        ?.let { wms.backend.separacao.SeparacaoRepository.buscarSessaoMaisRecentePorNota(claims.tenantId, it) }
                }.getOrNull()
                // Compra/venda que já é nota (TIPMOV C/V): nada a faturar depois da liberação (10/11/2026).
                val jaENota = sessao?.let {
                    wms.backend.tarefas.TarefasRepository.buscarTipMovLocal(claims.tenantId, it.nunota)?.trim()?.uppercase() in setOf("C", "V")
                } == true
                call.respond(LiberarCorteResponse(ok = true, itensProcessados = n, sessaoId = sessao?.id, fatAoConcluir = if (jaENota) null else sessao?.fatAoConcluir))
            } catch (e: LiberacaoCorteService.LiberacaoCorteException) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to (e.message ?: "falha na liberação")))
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to (e.message ?: "falha ao processar no Sankhya")))
            }
        }
    }
}

/** CODEMP da nota pela base local (acesso por empresa, V80). */
private fun codempNota(claims: wms.backend.auth.ClaimsToken, nunota: Long): Int? =
    wms.backend.permissoes.EmpresasAcesso.codempPorNunota(claims.tenantId, listOf(nunota))[nunota]

/** A conferência (NUCONF) é de uma nota que o usuário vê? Sem nota local: só quem não tem restrição. */
private fun conferenciaPermitida(claims: wms.backend.auth.ClaimsToken, nuconf: Int): Boolean {
    val nunota = wms.backend.separacao.SeparacaoRepository.buscarNunotaPorNuconf(claims.tenantId, nuconf)
        ?: return wms.backend.permissoes.EmpresasAcesso.permitidas(claims) == null
    return wms.backend.permissoes.EmpresasAcesso.podeVerNota(claims, nunota)
}
