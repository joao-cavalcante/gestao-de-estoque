package wms.backend.usuarios

import io.ktor.http.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import wms.backend.auth.ClaimsToken
import wms.backend.auth.PERFIL_ADMIN
import wms.backend.auth.PERFIL_DIRETORIA
import wms.backend.auth.ehGestor
import wms.backend.auth.exigirAdmin
import wms.backend.auth.exigirAuth
import wms.backend.permissoes.EmpresasAcesso
import java.util.UUID

/*
 * Diretoria (04/12/2026) administra usuários como o administrador, com três travas para não sair do próprio acesso:
 * não vê/cria/edita ADMINISTRADOR (nem promove alguém a ele), só gere usuários das empresas dela (ou sem empresa) e
 * só atribui as empresas que ela vê. Perfil DIRETORIA sempre com empresa (vazio = todas, o que anularia a restrição).
 */

/** Empresas do usuário-alvo lidas na hora (o EmpresasAcesso tem cache de 30 s). */
private fun empresasDe(tenantId: UUID, usuarioId: UUID): List<Int> =
    UsuariosRepository.listar(tenantId).firstOrNull { it.id == usuarioId.toString() }?.empresas.orEmpty()

private fun podeGerir(claims: ClaimsToken, alvo: UsuarioDto): Boolean {
    if (claims.perfil == PERFIL_ADMIN) return true
    if (alvo.perfil == PERFIL_ADMIN) return false
    val minhas = EmpresasAcesso.permitidas(claims) ?: return true
    return alvo.empresas.isEmpty() || alvo.empresas.any { it in minhas }
}

/** Mensagem de erro, ou null se quem chama pode deixar o usuário com este perfil e estas empresas. */
private fun validarAtribuicao(claims: ClaimsToken, perfil: String, empresas: List<Int>): String? {
    if (perfil == PERFIL_DIRETORIA && empresas.isEmpty()) return "o perfil Diretoria precisa de uma empresa"
    if (claims.perfil == PERFIL_ADMIN) return null
    if (perfil == PERFIL_ADMIN) return "só o administrador do sistema cria ou promove administrador"
    val minhas = EmpresasAcesso.permitidas(claims) ?: return null
    if (empresas.isEmpty() || empresas.any { it !in minhas }) return "escolha uma empresa que você tem acesso"
    return null
}

/** Alvo pelo id da rota, já com as empresas; responde 400/404/403 e devolve null quando não pode. */
private suspend fun io.ktor.server.application.ApplicationCall.alvoGerivel(claims: ClaimsToken): UsuarioDto? {
    val userId = parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        ?: run { respond(HttpStatusCode.BadRequest, mapOf("erro" to "id inválido")); return null }
    val alvo = UsuariosRepository.buscarPorId(claims.tenantId, userId)?.copy(empresas = empresasDe(claims.tenantId, userId))
        ?: run { respond(HttpStatusCode.NotFound, mapOf("erro" to "usuário não encontrado")); return null }
    if (!podeGerir(claims, alvo)) {
        respond(HttpStatusCode.Forbidden, mapOf("erro" to "sem permissão para alterar este usuário"))
        return null
    }
    return alvo
}

fun Route.usuariosRoutes() {
    route("/api/usuarios") {

        get {
            val claims = call.exigirAdmin() ?: return@get
            call.respond(UsuariosRepository.listar(claims.tenantId).filter { podeGerir(claims, it) })
        }

        /** Empresas do Sankhya (TSIEMP) para o seletor "Empresas" do usuário (V80). */
        get("/empresas") {
            val claims = call.exigirAdmin() ?: return@get
            val slug = wms.backend.tenancy.TenantRepository.buscarPorId(claims.tenantId)?.slug
                ?: return@get call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant não encontrado"))
            try {
                val linhas = wms.backend.erp.SankhyaDbExplorerClient.executarQuery(slug, "SELECT CODEMP, NOMEFANTASIA FROM TSIEMP ORDER BY CODEMP")
                val minhas = EmpresasAcesso.permitidas(claims)
                call.respond(linhas.mapNotNull { l ->
                    val cod = EmpresasAcesso.codemp(l["CODEMP"]) ?: return@mapNotNull null
                    if (minhas != null && cod !in minhas) return@mapNotNull null
                    EmpresaDto(cod, l["NOMEFANTASIA"]?.trim()?.takeIf { it.isNotEmpty() } ?: "Empresa $cod")
                })
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to (e.message ?: "falha ao ler as empresas no Sankhya")))
            }
        }

        post {
            val claims = call.exigirAdmin() ?: return@post
            val req = call.receive<CriarUsuarioRequest>()
            validarAtribuicao(claims, req.perfil, req.empresas)?.let {
                return@post call.respond(HttpStatusCode.Forbidden, mapOf("erro" to it))
            }
            try {
                val criado = UsuariosRepository.criar(claims.tenantId, req)
                if (req.empresas.isNotEmpty()) {
                    wms.backend.permissoes.EmpresasAcesso.definir(claims.tenantId, UUID.fromString(criado.id), req.empresas)
                }
                call.respond(HttpStatusCode.Created, criado.copy(empresas = req.empresas.distinct().sorted()))
            } catch (e: EmailJaExisteException) {
                call.respond(HttpStatusCode.Conflict, mapOf("erro" to e.message))
            }
        }

        patch("/{id}") {
            val claims = call.exigirAdmin() ?: return@patch
            val alvo = call.alvoGerivel(claims) ?: return@patch
            val userId = UUID.fromString(alvo.id)

            val req = call.receive<AtualizarUsuarioRequest>()
            if (req.perfil != null || req.empresas != null) {
                validarAtribuicao(claims, req.perfil ?: alvo.perfil, req.empresas ?: alvo.empresas)?.let {
                    return@patch call.respond(HttpStatusCode.Forbidden, mapOf("erro" to it))
                }
            }
            val atualizado = UsuariosRepository.atualizar(claims.tenantId, userId, req)
            if (!atualizado) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "usuário não encontrado"))
                return@patch
            }
            req.empresas?.let { wms.backend.permissoes.EmpresasAcesso.definir(claims.tenantId, userId, it) }
            call.respond(mapOf("ok" to true))
        }

        delete("/{id}") {
            val claims = call.exigirAdmin() ?: return@delete
            val userId = UUID.fromString((call.alvoGerivel(claims) ?: return@delete).id)

            when (UsuariosRepository.remover(claims.tenantId, userId)) {
                UsuariosRepository.ResultadoRemocao.NAO_ENCONTRADO ->
                    call.respond(HttpStatusCode.NotFound, mapOf("erro" to "usuário não encontrado"))
                UsuariosRepository.ResultadoRemocao.DESATIVADO ->
                    call.respond(
                        HttpStatusCode.OK,
                        mapOf(
                            "desativado" to "true",
                            "mensagem" to "O usuário tem conferências no histórico, por isso foi desativado em vez de excluído.",
                        ),
                    )
                UsuariosRepository.ResultadoRemocao.EXCLUIDO -> call.respond(HttpStatusCode.NoContent)
            }
        }

        /**
         * "Criar no Sankhya": cria o usuário na TSIUSU pela entidade Usuario (modelo e grupo do tenant, V66) e
         * grava o CODUSU no vínculo (codigo_erp). Nome que já existe no Sankhya = só vincula.
         */
        post("/{id}/criar-no-sankhya") {
            val claims = call.exigirAdmin() ?: return@post
            val usuario = call.alvoGerivel(claims) ?: return@post
            val userId = UUID.fromString(usuario.id)
            val tenant = wms.backend.tenancy.TenantRepository.buscarPorId(claims.tenantId)
                ?: return@post call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant não encontrado"))
            try {
                val r = SankhyaUsuarioService.criar(tenant.slug, usuario.nome)
                UsuariosRepository.atualizar(
                    claims.tenantId, userId, AtualizarUsuarioRequest(alterarCodusuSankhya = true, codusuSankhya = r.codusu),
                )
                call.respond(
                    mapOf(
                        "codusu" to r.codusu.toString(),
                        "nomeUsu" to r.nomeUsu,
                        "mensagem" to if (r.jaExistia) "Já existia no Sankhya (${r.codusu} ${r.nomeUsu}) — vinculado." else "Criado no Sankhya: ${r.codusu} ${r.nomeUsu} — vinculado.",
                    ),
                )
            } catch (e: SankhyaUsuarioService.CriacaoIndisponivelException) {
                call.respond(HttpStatusCode.Conflict, mapOf("erro" to "${e.message}"))
            } catch (e: SankhyaUsuarioService.SankhyaUsuarioException) {
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to "Sankhya: ${e.message}"))
            }
        }

        post("/{id}/crachao") {
            val claims = call.exigirAdmin() ?: return@post
            val userId = UUID.fromString((call.alvoGerivel(claims) ?: return@post).id)

            val req = call.receive<DefinirCrachaRequest>()
            try {
                val definido = UsuariosRepository.definirCracha(claims.tenantId, userId, req.crachaoCodigo)
                if (!definido) {
                    call.respond(HttpStatusCode.NotFound, mapOf("erro" to "usuário não encontrado"))
                    return@post
                }
                call.respond(mapOf("ok" to true))
            } catch (e: CrachaoJaExisteException) {
                call.respond(HttpStatusCode.Conflict, mapOf("erro" to e.message))
            }
        }

        post("/{id}/alterar-senha") {
            val claims = call.exigirAuth() ?: return@post
            val userId = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                ?: return@post call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "id inválido"))

            val ehProprioUsuario = claims.userId == userId
            if (!ehProprioUsuario) {
                if (!ehGestor(claims.perfil)) {
                    call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "só é possível alterar a própria senha"))
                    return@post
                }
                call.alvoGerivel(claims) ?: return@post
            }

            val req = call.receive<AlterarSenhaRequest>()
            // Admin alterando OUTRO usuário não precisa da senha atual; o
            // próprio usuário alterando a própria senha precisa informá-la.
            val senhaAtual = if (ehProprioUsuario) req.senhaAtual else null
            val sucesso = UsuariosRepository.alterarSenha(claims.tenantId, userId, senhaAtual, req.senhaNova)
            if (!sucesso) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "senha atual incorreta ou usuário não encontrado"))
                return@post
            }
            call.respond(mapOf("ok" to true))
        }
    }
}
