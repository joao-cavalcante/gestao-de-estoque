package wms.backend.usuarios

import io.ktor.http.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import wms.backend.auth.ClaimsToken
import wms.backend.auth.ehGestor
import wms.backend.auth.exigirAuth
import wms.backend.auth.exigirGestor
import wms.backend.permissoes.EmpresasAcesso
import java.util.UUID

/*
 * Gestão de usuários (05/12/2026): cada perfil só vê, cria e edita perfis abaixo do seu (nivelPerfil) — o
 * administrador mexe em todos. Coordenador de unidade só gere usuários da unidade dele e só atribui ela.
 * Empresa: coordenador de unidade exige uma; administrador e coordenador da empresa ficam sem (veem todas).
 */

/** Empresas do usuário-alvo lidas na hora (o EmpresasAcesso tem cache de 30 s). */
private fun empresasDe(tenantId: UUID, usuarioId: UUID): List<Int> =
    UsuariosRepository.listar(tenantId).firstOrNull { it.id == usuarioId.toString() }?.empresas.orEmpty()

private fun podeGerir(claims: ClaimsToken, alvo: UsuarioDto): Boolean =
    GestaoUsuarios.podeGerir(claims.perfil, EmpresasAcesso.permitidas(claims), alvo.perfil, alvo.empresas)

private fun validarAtribuicao(claims: ClaimsToken, perfil: String, empresas: List<Int>): String? =
    GestaoUsuarios.validarAtribuicao(claims.perfil, EmpresasAcesso.permitidas(claims), perfil, empresas)

private fun empresasParaGravar(perfil: String, empresas: List<Int>) = GestaoUsuarios.empresasParaGravar(perfil, empresas)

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
            val claims = call.exigirGestor() ?: return@get
            call.respond(UsuariosRepository.listar(claims.tenantId).filter { podeGerir(claims, it) })
        }

        /** Empresas do Sankhya (TSIEMP) para o seletor "Empresas" do usuário (V80). */
        get("/empresas") {
            val claims = call.exigirGestor() ?: return@get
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
            val claims = call.exigirGestor() ?: return@post
            val req = call.receive<CriarUsuarioRequest>()
            validarAtribuicao(claims, req.perfil, req.empresas)?.let {
                return@post call.respond(HttpStatusCode.Forbidden, mapOf("erro" to it))
            }
            try {
                val criado = UsuariosRepository.criar(claims.tenantId, req)
                val empresas = empresasParaGravar(req.perfil, req.empresas)
                if (empresas.isNotEmpty()) {
                    wms.backend.permissoes.EmpresasAcesso.definir(claims.tenantId, UUID.fromString(criado.id), empresas)
                }
                call.respond(HttpStatusCode.Created, criado.copy(empresas = empresas.distinct().sorted()))
            } catch (e: EmailJaExisteException) {
                call.respond(HttpStatusCode.Conflict, mapOf("erro" to e.message))
            }
        }

        patch("/{id}") {
            val claims = call.exigirGestor() ?: return@patch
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
            if (req.empresas != null || req.perfil != null) {
                val perfil = req.perfil ?: alvo.perfil
                wms.backend.permissoes.EmpresasAcesso.definir(claims.tenantId, userId, empresasParaGravar(perfil, req.empresas ?: alvo.empresas))
            }
            call.respond(mapOf("ok" to true))
        }

        delete("/{id}") {
            val claims = call.exigirGestor() ?: return@delete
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
            val claims = call.exigirGestor() ?: return@post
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
            val claims = call.exigirGestor() ?: return@post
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
