package wms.backend.separacao

import io.ktor.http.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import wms.backend.auth.exigirAuth
import wms.backend.permissoes.PermissoesRecurso
import wms.backend.tarefas.TarefasRepository
import wms.backend.produtos.ProdutoImagemService
import wms.backend.tenancy.TenantRepository
import wms.backend.usuarios.UsuariosRepository
import java.util.UUID

/**
 * Fluxo: POST /iniciar responde na hora (cria sessão local, dispara o
 * carregamento em background); o front dá polling em GET /sessoes/{id} até
 * status == "pronta" (mesma ideia do "sessao-pronta" do projeto base, só
 * que aqui a checagem de integridade — ver SeparacaoRepository.revalidar —
 * roda a CADA poll, de graça, sem chamada nova ao Sankhya).
 */
fun Route.separacaoRoutes() {
    route("/api/separacao") {

        post("/iniciar") {
            val claims = call.exigirAuth() ?: return@post
            val slug = call.request.queryParameters["tenant"]
            if (slug.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "query param 'tenant' é obrigatório"))
                return@post
            }
            val tenantId = resolverTenantId(slug)
            if (tenantId == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
                return@post
            }
            if (tenantId != claims.tenantId) {
                call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
                return@post
            }

            val body = call.receive<IniciarSeparacaoRequest>()
            // TOP da nota restrita a outras contas (PermissoesRecurso; admin passa sempre).
            val codtopNota = TarefasRepository.codTipOperPorNunota(tenantId, listOf(body.nunota))[body.nunota]
            if (!PermissoesRecurso.podeUsarTop(claims, codtopNota)) {
                return@post responderTopNaoAutorizada(call)
            }
            // Acesso por empresa (V80): nota de outra empresa não abre.
            if (!wms.backend.permissoes.EmpresasAcesso.podeVerNota(claims, body.nunota)) {
                return@post responderEmpresaNaoAutorizada(call)
            }
            // Pedido de entrega só pode ser conferido com Ordem de Carga vinculada (regra da Negri).
            if (TarefasRepository.entregaSemOrdemCarga(tenantId, body.nunota)) {
                return@post call.respond(
                    HttpStatusCode.Conflict,
                    mapOf("codigo" to "ENTREGA_SEM_OC", "erro" to "Pedido de entrega só pode ser conferido depois de vinculado a uma Ordem de Carga."),
                )
            }
            val resultado = SeparacaoService.iniciar(slug, tenantId, body.nunota)
            call.respond(HttpStatusCode.Accepted, mapOf("sessaoId" to resultado.sessaoId.toString(), "status" to resultado.status))
        }

        get("/sessoes/{id}") {
            val claims = call.exigirAuth() ?: return@get
            val slug = call.request.queryParameters["tenant"]
            val sessaoId = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (slug.isNullOrBlank() || sessaoId == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e id (path) são obrigatórios"))
                return@get
            }
            val tenantId = resolverTenantId(slug)
            if (tenantId == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
                return@get
            }
            if (tenantId != claims.tenantId) {
                call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
                return@get
            }
            if (!exigirTopPermitida(call, tenantId, sessaoId)) return@get

            // Revalida a cada poll — leitura 100% local (compara contra o que
            // o sync já sabe da tarefa), nunca chama o Sankhya aqui.
            val sessao = SeparacaoRepository.revalidar(tenantId, sessaoId)
            if (sessao == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "sessão não encontrada"))
                return@get
            }
            // OC atual: a releitura do Sankhya (cache do sync) ganha do espelho local, que pode estar com a OC antiga.
            val oc = wms.backend.tarefas.NotasFiscaisPedido.ocAtualDoCache(tenantId)[sessao.nunota]?.let { it.takeIf { o -> o > 0 } }
                ?: wms.backend.tarefas.TarefasRepository.buscarOrdemCargaLocal(tenantId, sessao.nunota)
            call.respond(sessao.copy(ordemCarga = oc, tipMov = wms.backend.tarefas.TarefasRepository.buscarTipMovLocal(tenantId, sessao.nunota)?.trim()))
        }

        get("/sessoes/{id}/itens") {
            val claims = call.exigirAuth() ?: return@get
            val slug = call.request.queryParameters["tenant"]
            val sessaoId = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (slug.isNullOrBlank() || sessaoId == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e id (path) são obrigatórios"))
                return@get
            }
            val tenantId = resolverTenantId(slug)
            if (tenantId == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
                return@get
            }
            if (tenantId != claims.tenantId) {
                call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
                return@get
            }
            if (!exigirTopPermitida(call, tenantId, sessaoId)) return@get

            val sessao = SeparacaoRepository.buscarSessao(tenantId, sessaoId)
            if (sessao == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "sessão não encontrada"))
                return@get
            }
            if (sessao.status != SeparacaoStatus.PRONTA) {
                call.respond(HttpStatusCode.Conflict, mapOf("erro" to "sessão ainda não está pronta (status='${sessao.status}')"))
                return@get
            }

            call.respond(SeparacaoRepository.listarItens(tenantId, sessaoId))
        }

        // Compra: tolerância de peso preenchida no cadastro do produto (prioridade sobre a do NUCCO, 05/11/2026).
        // Chamada UMA vez ao abrir a tela (o GET da sessão é poll e não pode ir ao Sankhya). Venda = lista vazia.
        get("/sessoes/{id}/tolerancia-produto") {
            val claims = call.exigirAuth() ?: return@get
            val slug = call.request.queryParameters["tenant"]
            val sessaoId = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (slug.isNullOrBlank() || sessaoId == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e id (path) são obrigatórios"))
                return@get
            }
            val tenantId = resolverTenantId(slug)
            if (tenantId == null || tenantId != claims.tenantId) {
                call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
                return@get
            }
            if (!exigirTopPermitida(call, tenantId, sessaoId)) return@get
            val sessao = SeparacaoRepository.buscarSessao(tenantId, sessaoId)
            if (sessao == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "sessão não encontrada"))
                return@get
            }
            val compra = wms.backend.tarefas.TarefasRepository.buscarTipMovLocal(tenantId, sessao.nunota.toLong())?.trim() == "C"
            // Tolerância que a tela usa por item: produto, senão NUCCO. Itens sem diferença da sessão ficam fora.
            val lista = if (!compra) emptyList() else {
                val pesaveis = SeparacaoRepository.listarItens(tenantId, sessaoId, incluirSilenciosos = true).filter { it.usaConfPeso }.map { it.codprod }.distinct()
                val prod = AjustePesoCompra.toleranciasProduto(slug, pesaveis)
                pesaveis.mapNotNull { cod ->
                    val (ta, tb) = AjustePesoCompra.toleranciaEfetiva(sessao.tolPesoAcimaPct, sessao.tolPesoAbaixoPct, prod[cod])
                    if (ta == sessao.tolPesoAcimaPct && tb == sessao.tolPesoAbaixoPct) null
                    else ToleranciaProdutoDto(cod, ta, tb, semLimiteAcima = ta == null, semLimiteAbaixo = tb == null)
                }
            }
            call.respond(lista)
        }

        get("/sessoes/{id}/codigos-barra") {
            val claims = call.exigirAuth() ?: return@get
            val slug = call.request.queryParameters["tenant"]
            val sessaoId = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (slug.isNullOrBlank() || sessaoId == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e id (path) são obrigatórios"))
                return@get
            }
            val tenantId = resolverTenantId(slug)
            if (tenantId == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
                return@get
            }
            if (tenantId != claims.tenantId) {
                call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
                return@get
            }
            if (!exigirTopPermitida(call, tenantId, sessaoId)) return@get

            val sessao = SeparacaoRepository.buscarSessao(tenantId, sessaoId)
            if (sessao == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "sessão não encontrada"))
                return@get
            }
            if (sessao.status != SeparacaoStatus.PRONTA) {
                call.respond(HttpStatusCode.Conflict, mapOf("erro" to "sessão ainda não está pronta (status='${sessao.status}')"))
                return@get
            }

            call.respond(SeparacaoRepository.listarCodigosBarra(tenantId, sessaoId))
        }

        post("/sessoes/{id}/resolver-codigo-barras") {
            val claims = call.exigirAuth() ?: return@post
            val slug = call.request.queryParameters["tenant"]
            val sessaoId = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (slug.isNullOrBlank() || sessaoId == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e id (path) são obrigatórios"))
                return@post
            }
            val tenantId = resolverTenantId(slug)
            if (tenantId == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
                return@post
            }
            if (tenantId != claims.tenantId) {
                call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
                return@post
            }
            if (!exigirTopPermitida(call, tenantId, sessaoId)) return@post

            val body = call.receive<ResolverCodigoBarraRequest>()
            val resolvido = SeparacaoRepository.resolverCodigoBarras(tenantId, sessaoId, body.codigoBarra)
            if (resolvido == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "código de barras não encontrado nos itens desta sessão"))
                return@post
            }
            call.respond(resolvido)
        }

        /**
         * Passo 1 do fluxo por Tab: identifica o produto a partir do que foi
         * bipado/digitado no primeiro campo, e já devolve como o campo de
         * controle deve se comportar (select com opções vs. lote livre) —
         * ver SeparacaoRepository.identificarProduto.
         */
        post("/sessoes/{id}/identificar") {
            val claims = call.exigirAuth() ?: return@post
            val slug = call.request.queryParameters["tenant"]
            val sessaoId = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (slug.isNullOrBlank() || sessaoId == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e id (path) são obrigatórios"))
                return@post
            }
            val tenantId = resolverTenantId(slug)
            if (tenantId == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
                return@post
            }
            if (tenantId != claims.tenantId) {
                call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
                return@post
            }
            if (!exigirTopPermitida(call, tenantId, sessaoId)) return@post
            if (!exigirOperadorSeEstacao(call, tenantId, sessaoId)) return@post

            val body = call.receive<IdentificarProdutoRequest>()
            if (!exigirLock(call, tenantId, sessaoId, body.etapa)) return@post
            val resultado = SeparacaoRepository.identificarProduto(
                tenantId, sessaoId, body.codigoBarra, body.codprod, body.etapa?.toShort(),
            )
            if (resultado == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "código não encontrado nos itens desta sessão"))
                return@post
            }

            // Imagem: SÓ o cache local aqui (leitura instantânea) — uma ida ao
            // Sankhya no caminho da bipagem atrasaria o primeiro Tab. Se não
            // estiver cacheada, dispara o sync em background e o frontend busca
            // a imagem depois via GET /produtos/{codprod}/imagem.
            val (achou, imagem) = ProdutoImagemService.buscarCacheado(tenantId, resultado.codprod)
            if (!achou) ProdutoImagemService.prefetchEmBackground(slug, tenantId, resultado.codprod)
            call.respond(resultado.copy(imagemBase64 = imagem))
        }

        /** Imagem do produto — cache-first, busca lazy no Sankhya. Chamada à parte pra não travar a bipagem. */
        get("/produtos/{codprod}/imagem") {
            val claims = call.exigirAuth() ?: return@get
            val slug = call.request.queryParameters["tenant"]
            val codprod = call.parameters["codprod"]?.toIntOrNull()
            if (slug.isNullOrBlank() || codprod == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e codprod (path) são obrigatórios"))
                return@get
            }
            val tenantId = resolverTenantId(slug)
                ?: return@get call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
            if (tenantId != claims.tenantId) {
                return@get call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
            }
            val imagem = try {
                ProdutoImagemService.buscarOuSincronizar(slug, tenantId, codprod)
            } catch (e: Exception) {
                null
            }
            call.respond(mapOf("imagemBase64" to imagem))
        }

        /**
         * Passo 2 (final) do fluxo por Tab: produto+controle já resolvidos
         * no passo anterior — só confirma a quantidade. Grava a leitura e
         * recalcula numa única transação (rápido: bipagem não pode acumular
         * latência entre um item e o próximo).
         */
        post("/sessoes/{id}/conferir") {
            val claims = call.exigirAuth() ?: return@post
            val slug = call.request.queryParameters["tenant"]
            val sessaoId = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (slug.isNullOrBlank() || sessaoId == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e id (path) são obrigatórios"))
                return@post
            }
            val tenantId = resolverTenantId(slug)
            if (tenantId == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
                return@post
            }
            if (tenantId != claims.tenantId) {
                call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
                return@post
            }
            if (!exigirTopPermitida(call, tenantId, sessaoId)) return@post
            if (!exigirOperadorSeEstacao(call, tenantId, sessaoId)) return@post

            val body = call.receive<ConferirItemRequest>()
            if (!exigirLock(call, tenantId, sessaoId, SeparacaoRepository.tipoSeparacaoDoItem(tenantId, sessaoId, body.codprod))) return@post
            val qtd = body.qtd.trim().replace(",", ".").toBigDecimalOrNull()
            if (qtd == null || qtd <= java.math.BigDecimal.ZERO) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'qtd' precisa ser um número maior que zero"))
                return@post
            }

            val peso = body.peso?.trim()?.replace(",", ".")?.takeIf { it.isNotEmpty() }?.toBigDecimalOrNull()
            val qtdComercial = body.qtdComercial?.trim()?.replace(",", ".")?.takeIf { it.isNotEmpty() }?.toBigDecimalOrNull()
                ?.takeIf { it.signum() > 0 }
            val permitirQtdMaior = SeparacaoRepository.permiteQtdMaior(tenantId, sessaoId)
            fun dec(v: String?) = v?.trim()?.replace(",", ".")?.takeIf { it.isNotEmpty() }?.toBigDecimalOrNull()?.takeIf { it.signum() >= 0 }
            // Bruto só vale com o líquido e não pode ser menor que ele (senão é lixo da tela: grava sem bruto).
            val pesoBruto = dec(body.pesoBruto)?.takeIf { peso != null && it >= peso }
            val resultado = try {
                SeparacaoRepository.conferirItem(
                    tenantId, sessaoId, body.codprod, body.controle, qtd, permitirQtdMaior, peso,
                    codvolEscanado = body.codvol, codigoBarra = body.codigoBarra,
                    qtdComercial = qtdComercial,
                    unidadeComercial = body.unidadeComercial?.trim()?.takeIf { qtdComercial != null && it.isNotEmpty() },
                    pesoBruto = pesoBruto,
                    tara = if (pesoBruto != null) dec(body.tara) else null,
                    codUma = body.codUma?.takeIf { pesoBruto != null && it > 0 },
                    qtdUma = if (pesoBruto != null && body.codUma != null) dec(body.qtdUma) else null,
                    origemPeso = body.origemPeso?.trim()?.uppercase()?.takeIf { peso != null && it in ORIGENS_PESO },
                    conferenteUserId = claims.userId,
                    conferenteNome = runCatching { wms.backend.galpao.nomeUsuario(claims) }.getOrNull(),
                )
            } catch (e: SeparacaoRepository.QuantidadeExcedeException) {
                call.respond(HttpStatusCode.Conflict, mapOf("erro" to "quantidade excede o pendente (máximo ${e.maximo})"))
                return@post
            }
            if (resultado == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "produto não encontrado nos itens desta sessão"))
                return@post
            }
            call.respond(resultado)
        }

        /**
         * Fecha a conferência DE VERDADE no Sankhya (corte de estoque +
         * financeiro) — ver SeparacaoService.finalizar pro contrato completo
         * confirmado ao vivo (ConferenciaSP.salvarItemConferido/cortar/
         * finalizarConferencia).
         */
        post("/sessoes/{id}/finalizar") {
            val claims = call.exigirAuth() ?: return@post
            val slug = call.request.queryParameters["tenant"]
            val sessaoId = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (slug.isNullOrBlank() || sessaoId == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e id (path) são obrigatórios"))
                return@post
            }
            val tenantId = resolverTenantId(slug)
            if (tenantId == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
                return@post
            }
            if (tenantId != claims.tenantId) {
                call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
                return@post
            }
            if (!exigirTopPermitida(call, tenantId, sessaoId)) return@post
            if (!exigirOperadorSeEstacao(call, tenantId, sessaoId)) return@post
            if (!exigirLock(call, tenantId, sessaoId, null)) return@post

            // Corpo opcional (versões antigas do front mandam `{}`): sem campo = com corte.
            val semCorte = runCatching { call.receive<FinalizarRequest>().semCorte }.getOrDefault(false)
            // V84 — compra com vários conferentes: só finaliza quando ninguém mais estiver conferindo, nada estiver
            // na fila da balança e todo o lido estiver em palete.
            val sessaoFin = SeparacaoRepository.buscarSessao(tenantId, sessaoId)
            if (ConferenciaParticipantes.multi(tenantId, sessaoFin)) {
                val meu = tokenDoLock(call)
                val outros = ConferenciaParticipantes.ativos(tenantId, sessaoId).filter { it.token != meu && it.userId != claims.userId }
                val naBalanca = wms.backend.pesagemfila.PesagemFila.pendentesDaSessao(tenantId, sessaoId)
                val semPalete = wms.backend.paletes.Paletes.semPaleteDeOutros(tenantId, sessaoId, claims.userId)
                val motivo = when {
                    outros.isNotEmpty() -> "${outros.mapNotNull { it.nome }.distinct().joinToString(", ").ifEmpty { "Outro conferente" }} ainda está conferindo esta compra. Peça para fechar os paletes e sair."
                    naBalanca > 0 -> "$naBalanca ${if (naBalanca == 1) "item aguarda" else "itens aguardam"} a pesagem na balança."
                    semPalete.isNotEmpty() -> semPalete.joinToString("; ") { (n, q) -> "$n tem ${q.stripTrailingZeros().toPlainString()} sem palete" } + ". Feche os paletes antes de finalizar."
                    else -> null
                }
                if (motivo != null) return@post call.respond(HttpStatusCode.Conflict, mapOf("codigo" to "OUTROS_CONFERENTES", "erro" to motivo))
            }
            // 30/11/2026 — compra com lote: "Finalizar" encerra a CONTAGEM; o envio ao Sankhya sai sozinho quando o lote
            // dos paletes ficar completo (Tempo 2 na doca). Sem produto com lote, segue direto como sempre.
            if (sessaoFin != null && wms.backend.separacao.LoteCompra.ehCompra(tenantId, sessaoFin.nunota)) {
                val pend = wms.backend.recebimentodoca.RecebimentoContagem.pendencia(slug, tenantId, sessaoId, sessaoFin.nunota)
                if (pend != null) {
                    val quem = sessaoFin.operadorId?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: claims.userId.takeIf { claims.perfil != "ESTACAO" }
                    wms.backend.recebimentodoca.RecebimentoContagem.encerrar(tenantId, sessaoId, sessaoFin.nunota, quem)
                    return@post call.respond(FinalizarResultadoDto(ok = true, aguardandoLote = true,
                        mensagem = "Contagem encerrada. Complete o lote dos paletes na doca — o envio ao Sankhya é automático. ($pend)"))
                }
            }
            try {
                // Quem finalizou: operador do crachá (estação) ou o próprio login.
                val finalizador = SeparacaoRepository.buscarSessao(tenantId, sessaoId)?.operadorId
                    ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                    ?: claims.userId.takeIf { claims.perfil != "ESTACAO" }
                val resultado = SeparacaoService.finalizar(slug, tenantId, sessaoId, semCorte = semCorte, usuarioFinalizadorId = finalizador)
                call.respond(resultado)
            } catch (e: SeparacaoService.PedidoAlteradoException) {
                call.respond(HttpStatusCode.Conflict, PedidoAlteradoDto(erro = e.message ?: "pedido alterado no Sankhya", sincronizacao = e.sincronizacao))
            } catch (e: SeparacaoService.FinalizarSeparacaoException) {
                call.respond(HttpStatusCode.Conflict, mapOf("erro" to (e.message ?: "não foi possível finalizar")))
            } catch (e: Exception) {
                println("AVISO: finalizar sessão $sessaoId falhou: ${e.message}")
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to (e.message ?: "falha ao finalizar no Sankhya")))
            }
        }

        // ─── Conferência por etapa (V29) ────────────────────────────────────

        /** Etapas da conferência segmentada (uma por tipo de separação com item). Vazio = não segmentada. */
        get("/sessoes/{id}/etapas") {
            val claims = call.exigirAuth() ?: return@get
            val slug = call.request.queryParameters["tenant"]
            val sessaoId = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (slug.isNullOrBlank() || sessaoId == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e id (path) são obrigatórios"))
                return@get
            }
            val tenantId = resolverTenantId(slug)
                ?: return@get call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
            if (tenantId != claims.tenantId) {
                return@get call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
            }
            if (!exigirTopPermitida(call, tenantId, sessaoId)) return@get
            val meuToken = tokenDoLock(call)
            val emUso = SeparacaoLockRepository.ativos(tenantId, sessaoId).filter { it.token != meuToken }
            call.respond(
                SeparacaoRepository.listarEtapas(tenantId, sessaoId).map { e ->
                    val lock = emUso.firstOrNull { it.tipo.toInt() == e.tipoSeparacao } ?: return@map e
                    e.copy(emUso = true, emUsoPor = nomeDoDono(tenantId, sessaoId, lock))
                },
            )
        }

        /**
         * Bipagem de crachá na ENTRADA da tela de conferência (V33) — não é
         * login (não gera token novo, não troca a sessão do navegador). Só
         * marca "quem assumiu esta conferência", pra distinguir de quem está
         * logado no navegador (pode ser uma conta genérica/supervisor).
         * exigirAuth() continua exigido: o navegador precisa estar logado
         * normalmente pra sequer chamar essa rota.
         *
         * "Crachá não reconhecido" responde 400, NUNCA 401 — o interceptor
         * do front desloga o navegador em qualquer 401 fora de /api/auth/
         * (mesmo raciocínio de RequireAuth.kt), e aqui é só um crachá digitado
         * errado, não sessão inválida (isso continua sendo o exigirAuth()
         * logo acima, que aí sim responde 401 de verdade).
         */
        post("/sessoes/{id}/identificar-operador") {
            val claims = call.exigirAuth() ?: return@post
            val sessaoId = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                ?: return@post call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "id inválido"))

            val req = call.receive<IdentificarOperadorRequest>()
            val usuario = UsuariosRepository.buscarParaLoginCracha(claims.tenantId, req.crachaoCodigo.trim())
            if (usuario == null || !usuario.ativo) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "crachá não reconhecido"))
                return@post
            }
            // O crachá identifica a PESSOA que confere — o de uma conta de estação (Stage) não serve.
            if (usuario.perfil == "ESTACAO") {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "este crachá pertence a uma conta de estação — use o crachá do operador"))
                return@post
            }

            if (!SeparacaoRepository.definirOperador(claims.tenantId, sessaoId, usuario.userId, claims.userId)) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "sessão não encontrada"))
                return@post
            }
            call.respond(OperadorIdentificadoDto(nome = usuario.nome))
        }

        /**
         * Conclui uma etapa. Se for a última pendente, dispara o `finalizar`
         * real (push pro Sankhya) e devolve os campos de FinalizarResultado.
         */
        post("/sessoes/{id}/concluir-etapa") {
            // exigirAuth garante que o navegador está logado. Quem CONCLUI de
            // fato é o operador que bipou o crachá pra esta sessão
            // (sessao.operadorId, ver identificar-operador acima) — MAS só é
            // obrigatório bipar quando o login do navegador é uma conta de
            // ESTAÇÃO (PC fixo, ex.: "Stage1"): aí sim o login não identifica
            // quem está de fato conferindo. Login pessoal normal (ADMINISTRADOR/
            // OPERADOR, incluindo o login por crachá direto) já identifica quem
            // está usando a tela — não tem por que bipar de novo.
            val claims = call.exigirAuth() ?: return@post

            val slug = call.request.queryParameters["tenant"]
            val sessaoId = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (slug.isNullOrBlank() || sessaoId == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e id (path) são obrigatórios"))
                return@post
            }
            val tenantId = resolverTenantId(slug)
                ?: return@post call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
            if (tenantId != claims.tenantId) {
                call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
                return@post
            }
            if (!exigirTopPermitida(call, tenantId, sessaoId)) return@post
            val sessao = SeparacaoRepository.buscarSessao(tenantId, sessaoId)
                ?: return@post call.respond(HttpStatusCode.NotFound, mapOf("erro" to "sessão não encontrada"))
            val operadorId = sessao.operadorId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                ?: (if (claims.perfil != "ESTACAO") claims.userId else null)
                ?: return@post call.respond(HttpStatusCode.Conflict, mapOf("erro" to "nenhum operador bipou o crachá nesta conferência ainda"))
            val operador = UsuariosRepository.buscarPorId(tenantId, operadorId)
                ?: return@post call.respond(HttpStatusCode.Conflict, mapOf("erro" to "operador que bipou o crachá não existe mais"))

            val body = call.receive<ConcluirEtapaRequest>()
            if (!exigirLock(call, tenantId, sessaoId, body.tipoSeparacao)) return@post
            try {
                val resultado = SeparacaoService.concluirEtapa(
                    slug, tenantId, sessaoId, body.tipoSeparacao, body.manterPendente, operador.nome,
                    finalizarSemCorte = body.finalizarSemCorte,
                    usuarioFinalizadorId = operadorId,
                    divergente = body.divergente ?: body.manterPendente,
                )
                call.respond(resultado)
            } catch (e: SeparacaoService.EtapaComPendentesException) {
                call.respond(HttpStatusCode.Conflict, EtapaComPendentesDto(pendentes = e.pendentes))
            } catch (e: SeparacaoService.PedidoAlteradoException) {
                call.respond(HttpStatusCode.Conflict, PedidoAlteradoDto(erro = e.message ?: "pedido alterado no Sankhya", sincronizacao = e.sincronizacao))
            } catch (e: SeparacaoService.ConcluirEtapaException) {
                call.respond(HttpStatusCode.Conflict, mapOf("erro" to (e.message ?: "não foi possível concluir a etapa")))
            } catch (e: SeparacaoService.FinalizarSeparacaoException) {
                call.respond(HttpStatusCode.Conflict, mapOf("erro" to (e.message ?: "não foi possível finalizar")))
            } catch (e: Exception) {
                println("AVISO: concluir etapa (sessão $sessaoId) falhou: ${e.message}")
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to (e.message ?: "falha ao concluir etapa")))
            }
        }

        /** Breakdown de tipos de separação por nunota — pro card da Fila. `{}` quando o tenant não é segmentado. */
        post("/etapas-fila") {
            val claims = call.exigirAuth() ?: return@post
            val slug = call.request.queryParameters["tenant"]
            if (slug.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "query param 'tenant' é obrigatório"))
                return@post
            }
            val tenantId = resolverTenantId(slug)
                ?: return@post call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
            if (tenantId != claims.tenantId) {
                return@post call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
            }
            val body = call.receive<FilaEtapasRequest>()
            try {
                call.respond(SeparacaoService.etapasFila(slug, tenantId, body.nunotas).mapKeys { it.key.toString() })
            } catch (e: Exception) {
                // Não deixa a fila quebrar por causa disso — degrada pra "sem etapas".
                call.respond(emptyMap<String, FilaEtapasDto>())
            }
        }

        /** Quantidade de itens por nunota — pro card da Fila ("Itens: N"). `{}` em caso de falha (degrada, não quebra a fila). */
        post("/itens-fila") {
            val claims = call.exigirAuth() ?: return@post
            val slug = call.request.queryParameters["tenant"]
            if (slug.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "query param 'tenant' é obrigatório"))
                return@post
            }
            val tenantId = resolverTenantId(slug)
                ?: return@post call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
            if (tenantId != claims.tenantId) {
                return@post call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
            }
            val body = call.receive<FilaEtapasRequest>()
            try {
                call.respond(SeparacaoService.itensFila(slug, tenantId, body.nunotas).mapKeys { it.key.toString() })
            } catch (e: Exception) {
                call.respond(emptyMap<String, Int>())
            }
        }

        /**
         * Cancela a sessão inteira (desiste do pedido) — chama
         * ConferenciaSP.excluirConferencia no Sankhya (ver SeparacaoService.cancelar).
         */
        post("/sessoes/{id}/cancelar") {
            val claims = call.exigirAuth() ?: return@post
            val slug = call.request.queryParameters["tenant"]
            val sessaoId = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (slug.isNullOrBlank() || sessaoId == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e id (path) são obrigatórios"))
                return@post
            }
            val tenantId = resolverTenantId(slug)
            if (tenantId == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
                return@post
            }
            if (tenantId != claims.tenantId) {
                call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
                return@post
            }
            if (!exigirTopPermitida(call, tenantId, sessaoId)) return@post

            try {
                SeparacaoService.cancelar(slug, tenantId, sessaoId)
                call.respond(mapOf("ok" to true))
            } catch (e: SeparacaoService.CancelarSeparacaoException) {
                call.respond(HttpStatusCode.Conflict, mapOf("erro" to (e.message ?: "não foi possível cancelar")))
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to (e.message ?: "falha ao cancelar")))
            }
        }

        /** Recontagem — reabre a sessão pra bipar tudo de novo do zero (mesmos itens/config, só zera o que foi conferido). */
        post("/sessoes/{id}/recontar") {
            val claims = call.exigirAuth() ?: return@post
            val slug = call.request.queryParameters["tenant"]
            val sessaoId = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (slug.isNullOrBlank() || sessaoId == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e id (path) são obrigatórios"))
                return@post
            }
            val tenantId = resolverTenantId(slug)
            if (tenantId == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
                return@post
            }
            if (tenantId != claims.tenantId) {
                call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
                return@post
            }
            if (!exigirTopPermitida(call, tenantId, sessaoId)) return@post

            try {
                SeparacaoService.iniciarRecontagem(slug, tenantId, sessaoId)
                call.respond(mapOf("ok" to true))
            } catch (e: SeparacaoService.RecontagemException) {
                call.respond(HttpStatusCode.Conflict, mapOf("erro" to (e.message ?: "não foi possível recontar")))
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to (e.message ?: "falha ao recontar no Sankhya")))
            }
        }

        /** "Atualizar com Sankhya" — relê a nota ao vivo e corrige quantidade/unidade/fator/pesável dos itens (ver SeparacaoService.sincronizarComSankhya). */
        post("/sessoes/{id}/sincronizar-sankhya") {
            val (slug, sessaoId, tenantId) = resolverSessao(call) ?: return@post
            if (!exigirOperadorSeEstacao(call, tenantId, sessaoId)) return@post
            if (!exigirLock(call, tenantId, sessaoId, null)) return@post
            try {
                call.respond(SeparacaoService.sincronizarComSankhya(slug, tenantId, sessaoId))
            } catch (e: SeparacaoService.SincronizarSankhyaException) {
                call.respond(HttpStatusCode.Conflict, mapOf("erro" to (e.message ?: "não foi possível atualizar")))
            } catch (e: Exception) {
                println("ERRO sincronizar-sankhya (sessão $sessaoId): ${e.message}")
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to "Falha ao ler o pedido no Sankhya: ${e.message ?: "erro desconhecido"}"))
            }
        }

        /** UMAs (Unidade de Movimentação/Armazenagem) dos produtos pesáveis da sessão — rotina de peso portada do projeto base. */
        get("/sessoes/{id}/uma") {
            val claims = call.exigirAuth() ?: return@get
            val slug = call.request.queryParameters["tenant"]
            val sessaoId = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (slug.isNullOrBlank() || sessaoId == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e id (path) são obrigatórios"))
                return@get
            }
            val tenantId = resolverTenantId(slug)
            if (tenantId == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
                return@get
            }
            if (tenantId != claims.tenantId) {
                call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
                return@get
            }
            if (!exigirTopPermitida(call, tenantId, sessaoId)) return@get
            call.respond(SeparacaoRepository.listarUma(tenantId, sessaoId))
        }

        /** Modo simplificado (sem dimensão) — só o total de volumes do pedido, gravado nativamente no Sankhya (TGFCON2.QTDVOL). */
        get("/sessoes/{id}/volume") {
            val claims = call.exigirAuth() ?: return@get
            val slug = call.request.queryParameters["tenant"]
            val sessaoId = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (slug.isNullOrBlank() || sessaoId == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e id (path) são obrigatórios"))
                return@get
            }
            val tenantId = resolverTenantId(slug)
            if (tenantId == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
                return@get
            }
            if (tenantId != claims.tenantId) {
                call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
                return@get
            }
            if (!exigirTopPermitida(call, tenantId, sessaoId)) return@get

            // ?etapa=N → contador dessa etapa (conferência segmentada); sem etapa → contador da sessão.
            val etapa = call.request.queryParameters["etapa"]?.toShortOrNull()
            val qtd = if (etapa != null) {
                SeparacaoRepository.buscarQtdVolEtapa(tenantId, sessaoId, etapa)
            } else {
                SeparacaoRepository.buscarQtdVol(tenantId, sessaoId)
            }
            call.respond(VolumeDto(qtd))
        }

        put("/sessoes/{id}/volume") {
            val claims = call.exigirAuth() ?: return@put
            val slug = call.request.queryParameters["tenant"]
            val sessaoId = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (slug.isNullOrBlank() || sessaoId == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e id (path) são obrigatórios"))
                return@put
            }
            val tenantId = resolverTenantId(slug)
            if (tenantId == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
                return@put
            }
            if (tenantId != claims.tenantId) {
                call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
                return@put
            }
            if (!exigirTopPermitida(call, tenantId, sessaoId)) return@put
            if (!exigirOperadorSeEstacao(call, tenantId, sessaoId)) return@put

            val body = call.receive<DefinirVolumeRequest>()
            if (body.quantidade < 0) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'quantidade' não pode ser negativa"))
                return@put
            }

            // Contador LOCAL (modo simplificado) — resposta imediata, sem round-trip
            // ao Sankhya. ?etapa=N grava no contador da etapa (cada operador conta
            // o seu, sem corrida); a finalização soma tudo e manda no `cortar`.
            val etapa = call.request.queryParameters["etapa"]?.toShortOrNull()
            if (!exigirLock(call, tenantId, sessaoId, etapa?.toInt())) return@put
            val gravado = if (etapa != null) {
                SeparacaoRepository.definirQtdVolEtapa(tenantId, sessaoId, etapa, body.quantidade)
            } else {
                SeparacaoRepository.definirQtdVol(tenantId, sessaoId, body.quantidade)
            }
            call.respond(VolumeDto(gravado))
        }

        /** Desfaz tudo que foi conferido pra esse produto+controle — volta a pendente do zero (corrige bipe errado). */
        post("/sessoes/{id}/devolver-item") {
            val claims = call.exigirAuth() ?: return@post
            val slug = call.request.queryParameters["tenant"]
            val sessaoId = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (slug.isNullOrBlank() || sessaoId == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e id (path) são obrigatórios"))
                return@post
            }
            val tenantId = resolverTenantId(slug)
            if (tenantId == null) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
                return@post
            }
            if (tenantId != claims.tenantId) {
                call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
                return@post
            }
            if (!exigirTopPermitida(call, tenantId, sessaoId)) return@post
            if (!exigirOperadorSeEstacao(call, tenantId, sessaoId)) return@post

            val body = call.receive<DevolverItemRequest>()
            if (!exigirLock(call, tenantId, sessaoId, SeparacaoRepository.tipoSeparacaoDoItem(tenantId, sessaoId, body.codprod))) return@post
            val ok = SeparacaoRepository.devolverItem(tenantId, sessaoId, body.codprod, body.controle)
            if (!ok) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "produto não encontrado nos itens desta sessão"))
                return@post
            }
            call.respond(HttpStatusCode.OK, mapOf("ok" to true))
        }

        // ─── Faturamento (portado do fila-de-conferencia) ────────────────────

        /** TOPs de destino possíveis pro faturamento da nota — só quando a CCO tem FATAOCONCLUIR='S'. */
        get("/sessoes/{id}/tops-faturamento") {
            val (slug, sessaoId, tenantId) = resolverSessao(call) ?: return@get
            try {
                call.respond(SeparacaoService.topsFaturamento(slug, tenantId, sessaoId))
            } catch (e: SeparacaoService.NotaSemConfirmacaoException) {
                call.respond(HttpStatusCode.Conflict, NotaSemConfirmacaoDto(erro = e.message ?: "nota não confirmada", notas = e.notas))
            } catch (e: SeparacaoService.FaturamentoException) {
                call.respond(HttpStatusCode.Conflict, mapOf("erro" to (e.message ?: "não foi possível listar TOPs")))
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to (e.message ?: "falha ao consultar TOPs no Sankhya")))
            }
        }

        /** Fatura a nota da sessão na TOP escolhida (SelecaoDocumentoSP.faturar). */
        post("/sessoes/{id}/faturar") {
            val (slug, sessaoId, tenantId) = resolverSessao(call) ?: return@post
            if (!exigirOperadorSeEstacao(call, tenantId, sessaoId)) return@post
            // Sem lock aqui: o faturamento roda DEPOIS do finalizar, que já liberou os locks da sessão concluída.
            val body = call.receive<FaturarRequest>()
            try {
                val (notas, aviso) = SeparacaoService.faturar(slug, tenantId, sessaoId, body.codTipOper, body.serie)
                call.respond(FaturarResponse(ok = true, notasGeradas = notas, aviso = aviso))
            } catch (e: SeparacaoService.NotaSemConfirmacaoException) {
                call.respond(HttpStatusCode.Conflict, NotaSemConfirmacaoDto(erro = e.message ?: "nota não confirmada", notas = e.notas))
            } catch (e: SeparacaoService.FaturamentoException) {
                println("AVISO: faturar sessao $sessaoId TOP ${body.codTipOper} bloqueado: ${e.message}")
                call.respond(HttpStatusCode.Conflict, mapOf("erro" to (e.message ?: "não foi possível faturar")))
            } catch (e: Exception) {
                println("AVISO: faturar sessao $sessaoId TOP ${body.codTipOper} recusado pelo Sankhya: ${e.message}")
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to (e.message ?: "falha ao faturar no Sankhya")))
            }
        }

        /** Nota já gerada mas sem confirmar (CACSP.confirmarNota falhou antes): só confirma, não fatura de novo. */
        post("/sessoes/{id}/confirmar-nota") {
            val (slug, sessaoId, tenantId) = resolverSessao(call) ?: return@post
            try {
                val (notas, aviso) = SeparacaoService.confirmarNotaPendente(slug, tenantId, sessaoId)
                call.respond(FaturarResponse(ok = true, notasGeradas = notas, aviso = aviso))
            } catch (e: SeparacaoService.FaturamentoException) {
                call.respond(HttpStatusCode.Conflict, mapOf("erro" to (e.message ?: "não foi possível confirmar a nota")))
            } catch (e: Exception) {
                println("AVISO: confirmar nota sessao $sessaoId falhou: ${e.message}")
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to (e.message ?: "falha ao confirmar a nota no Sankhya")))
            }
        }

        // ─── Etiquetas de volume (impressão no frontend) ─────────────────────

        get("/sessoes/{id}/etiquetas") {
            val (slug, sessaoId, tenantId) = resolverSessao(call) ?: return@get
            try {
                call.respond(SeparacaoService.dadosEtiqueta(slug, tenantId, sessaoId, call.request.queryParameters["etapa"]?.toIntOrNull()))
            } catch (e: SeparacaoService.FaturamentoException) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to (e.message ?: "sessão não encontrada")))
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to (e.message ?: "falha ao montar dados da etiqueta")))
            }
        }

        /**
         * Assume a etapa (V46). Atômico no banco. 409 ETAPA_EM_USO enquanto outro token tiver atividade
         * nos últimos 10 min. Em sessão não segmentada (e na recontagem) o escopo é a sessão inteira.
         */
        post("/sessoes/{id}/lock") {
            val (_, sessaoId, tenantId) = resolverSessao(call) ?: return@post
            val claims = call.exigirAuth() ?: return@post
            val token = tokenDoLock(call)
                ?: return@post call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "cabeçalho X-Lock-Token é obrigatório"))
            val sessao = SeparacaoRepository.buscarSessao(tenantId, sessaoId)
                ?: return@post call.respond(HttpStatusCode.NotFound, mapOf("erro" to "sessão não encontrada"))
            // 30/11/2026 — contagem da compra encerrada, aguardando lote: a conferência não reabre para leitura.
            if (wms.backend.recebimentodoca.RecebimentoContagem.encerradaSemEnvio(tenantId, sessaoId)) {
                return@post call.respond(
                    HttpStatusCode.Conflict,
                    mapOf("codigo" to "CONTAGEM_ENCERRADA", "erro" to "A contagem desta compra já foi encerrada. Complete o lote dos paletes na doca (Recebimento); o envio ao Sankhya é automático."),
                )
            }
            // Sessão concluída/cancelada não tem mais o que travar — antes o "Tentar novamente" criava lock órfão nela.
            if (sessao.status != SeparacaoStatus.PRONTA) {
                return@post call.respond(
                    HttpStatusCode.Conflict,
                    mapOf("codigo" to "SESSAO_ENCERRADA", "erro" to "Esta conferência já foi encerrada (${sessao.status}). Volte à fila."),
                )
            }
            val body = call.receive<LockRequest>()
            // V84 — compra: vários conferentes ao mesmo tempo (cada um fecha os seus paletes).
            if (ConferenciaParticipantes.multi(tenantId, sessao)) {
                ConferenciaParticipantes.entrar(tenantId, sessaoId, token, claims.userId, runCatching { wms.backend.galpao.nomeUsuario(claims) }.getOrNull())
                return@post call.respond(mapOf("ok" to true))
            }
            val tipo: Short = if (sessao.conferenciaSegmentada) {
                body.etapa?.toShort() ?: return@post call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'etapa' é obrigatória em sessão segmentada"))
            } else {
                0
            }
            val operadorId = sessao.operadorId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            // Login pessoal: o mesmo usuário assume o próprio lock de outra aba/aparelho (queda de conexão, aba
            // reaberta). Conta de estação é compartilhada entre tablets — ali o login não identifica a pessoa.
            val assumirProprio = claims.perfil != "ESTACAO"
            if (SeparacaoLockRepository.adquirir(tenantId, sessaoId, tipo, token, claims.userId, operadorId, assumirProprio)) {
                call.respond(mapOf("ok" to true))
            } else {
                val dono = SeparacaoLockRepository.donoAtivo(tenantId, sessaoId, tipo)
                val nome = dono?.let { nomeDoDono(tenantId, sessaoId, it) }
                call.respond(
                    HttpStatusCode.Conflict,
                    mapOf(
                        "codigo" to "ETAPA_EM_USO",
                        "erro" to "Esta etapa já está em uso${nome?.let { " por $it" } ?: ""}. Ela é liberada quando o operador sair ou após 10 minutos sem atividade.",
                    ),
                )
            }
        }

        /** Heartbeat: renova a atividade do lock. 409 LOCK_INVALIDO = expirou (ou foi assumido por outro). */
        post("/sessoes/{id}/heartbeat") {
            val (_, sessaoId, tenantId) = resolverSessao(call) ?: return@post
            val body = call.receive<LockRequest>()
            if (!exigirLock(call, tenantId, sessaoId, body.etapa)) return@post
            call.respond(mapOf("ok" to true))
        }

        /** Libera o lock do token ao sair da conferência (best-effort — o que vale mesmo é a expiração). */
        post("/sessoes/{id}/lock/liberar") {
            val (_, sessaoId, tenantId) = resolverSessao(call) ?: return@post
            val token = tokenDoLock(call) ?: return@post call.respond(mapOf("ok" to true))
            val body = call.receive<LockRequest>()
            val sessao = SeparacaoRepository.buscarSessao(tenantId, sessaoId)
            if (ConferenciaParticipantes.multi(tenantId, sessao)) {
                ConferenciaParticipantes.sair(tenantId, sessaoId, token)
                return@post call.respond(mapOf("ok" to true))
            }
            val tipo: Short? = if (sessao?.conferenciaSegmentada == true) body.etapa?.toShort() else 0
            SeparacaoLockRepository.liberar(tenantId, sessaoId, tipo, token)
            call.respond(mapOf("ok" to true))
        }

        /** Etapa atual do `finalizar` em andamento (em memória) — o front dá polling pra mostrar progresso. */
        get("/sessoes/{id}/finalizacao-progresso") {
            val (_, sessaoId, tenantId) = resolverSessao(call) ?: return@get
            val e = FinalizacaoProgresso.obter(sessaoId)
            // Resultado guardado em memória; se o servidor reiniciou no meio, o status da sessão ainda diz se finalizou.
            val concluido = FinalizacaoProgresso.conclusao(sessaoId)
                ?: if (e == null && SeparacaoRepository.buscarSessao(tenantId, sessaoId)?.status == SeparacaoStatus.CONCLUIDA) {
                    ConclusaoDto(etapa = null, conferenciaFinalizada = true)
                } else {
                    null
                }
            call.respond(FinalizacaoProgressoDto(fase = e?.fase, feitos = e?.feitos ?: 0, total = e?.total ?: 0, concluido = concluido))
        }

        /**
         * Etiquetas de peso (V42) — POST porque a 1ª chamada CRIA a etiqueta (número único).
         * Repetir a chamada reimprime o mesmo número; `nova=true` (com `codprod`) gera outro.
         */
        post("/sessoes/{id}/etiquetas-peso") {
            val (slug, sessaoId, tenantId) = resolverSessao(call) ?: return@post
            val qp = call.request.queryParameters
            try {
                val etiquetas = SeparacaoService.etiquetasPeso(
                    slug, tenantId, sessaoId,
                    codprod = qp["codprod"]?.toIntOrNull(),
                    controle = qp["controle"],
                    nova = qp["nova"] == "true",
                    etapa = qp["etapa"]?.toIntOrNull(),
                )
                call.respond(EtiquetasPesoResponse(etiquetas))
            } catch (e: SeparacaoService.FaturamentoException) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to (e.message ?: "sessão não encontrada")))
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to (e.message ?: "falha ao gerar a etiqueta de peso")))
            }
        }

        /** Conferências finalizadas pelo WMS — pra tela de reimpressão de etiquetas. Local, sem Sankhya. */
        get("/conferencias-finalizadas") {
            val claims = call.exigirAuth() ?: return@get
            val slug = call.request.queryParameters["tenant"]
            if (slug.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "query param 'tenant' é obrigatório"))
                return@get
            }
            val tenantId = resolverTenantId(slug)
                ?: return@get call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
            if (tenantId != claims.tenantId) {
                return@get call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
            }
            val nunota = call.request.queryParameters["nunota"]?.toLongOrNull()
            val numnota = call.request.queryParameters["numnota"]?.toLongOrNull()
            val page = call.request.queryParameters["page"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val perPage = call.request.queryParameters["perPage"]?.toIntOrNull()?.coerceIn(1, 100) ?: 15
            call.respond(SeparacaoRepository.listarConferenciasFinalizadas(tenantId, nunota, numnota, page, perPage, wms.backend.permissoes.EmpresasAcesso.nunotasDasEmpresas(claims)))
        }

        /** Reimpressão por número da nota (fora da tela de conferência). */
        get("/etiquetas") {
            val claims = call.exigirAuth() ?: return@get
            val slug = call.request.queryParameters["tenant"]
            val nunota = call.request.queryParameters["nunota"]?.toLongOrNull()
            if (slug.isNullOrBlank() || nunota == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' e 'nunota' (query) são obrigatórios"))
                return@get
            }
            val tenantId = resolverTenantId(slug)
                ?: return@get call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
            if (tenantId != claims.tenantId) {
                return@get call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
            }
            if (!wms.backend.permissoes.EmpresasAcesso.podeVerNota(claims, nunota)) {
                return@get responderEmpresaNaoAutorizada(call)
            }
            try {
                call.respond(SeparacaoService.dadosEtiquetaPorNota(slug, tenantId, nunota))
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to (e.message ?: "falha ao montar dados da etiqueta")))
            }
        }
    }
}

/**
 * Preâmbulo comum das rotas de sessão: exige token válido, valida ?tenant=slug
 * + {id}, resolve o tenantId e confere que o token pertence a este tenant.
 * Responde 400/401/403/404 e devolve null se algo faltar.
 */
/**
 * Login de estação (perfil ESTACAO, ex.: "Stage1") é comunitário — não identifica quem confere. Nessas
 * contas toda escrita na conferência exige que um operador já tenha bipado o crachá NESTA sessão
 * (`operador_id`); antes só o front travava a tela e só `concluir-etapa` conferia no backend.
 * Login pessoal (ADMINISTRADOR/OPERADOR, inclusive por crachá) passa direto.
 */
private suspend fun exigirOperadorSeEstacao(call: io.ktor.server.application.ApplicationCall, tenantId: UUID, sessaoId: UUID): Boolean {
    val claims = call.exigirAuth() ?: return false
    if (claims.perfil != "ESTACAO") return true
    val sessao = SeparacaoRepository.buscarSessao(tenantId, sessaoId)
    if (sessao?.operadorId == null) {
        call.respond(HttpStatusCode.Conflict, mapOf("erro" to "nenhum operador bipou o crachá nesta conferência ainda"))
        return false
    }
    return true
}

/** Identifica a aba/tablet (gerado no navegador). NÃO é o usuário: em conta Stage vários tablets dividem o login. */
private fun tokenDoLock(call: io.ktor.server.application.ApplicationCall): UUID? =
    call.request.headers["X-Lock-Token"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }

/** Quem está com o lock: o operador da sessão (crachá), senão o operador gravado no lock, senão a conta logada. */
private suspend fun nomeDoDono(tenantId: UUID, sessaoId: UUID, lock: SeparacaoLockRepository.Lock): String? {
    val sessao = SeparacaoRepository.buscarSessao(tenantId, sessaoId)
    val id = sessao?.operadorId?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: lock.operadorId ?: lock.userId
    return UsuariosRepository.buscarPorId(tenantId, id)?.nome
}

/**
 * Antes de toda escrita na conferência: o token do cabeçalho precisa ter um lock VÁLIDO (dentro dos 10 min)
 * na etapa. A validação também renova a atividade. Sessão não segmentada/recontagem usa o escopo da sessão
 * inteira; em segmentada, `etapa = null` aceita qualquer etapa que o token possua.
 * Rejeita com 409 LOCK_INVALIDO — o front mostra "sua sessão não é mais válida".
 */
private suspend fun exigirLock(call: io.ktor.server.application.ApplicationCall, tenantId: UUID, sessaoId: UUID, etapa: Int?): Boolean {
    if (!exigirTopPermitida(call, tenantId, sessaoId)) return false
    val token = tokenDoLock(call)
    val sessao = SeparacaoRepository.buscarSessao(tenantId, sessaoId)
    val tipo: Short? = if (sessao?.conferenciaSegmentada == true) etapa?.toShort() else 0
    val valido = token != null && if (ConferenciaParticipantes.multi(tenantId, sessao)) {
        ConferenciaParticipantes.validarETocar(tenantId, sessaoId, token)
    } else {
        SeparacaoLockRepository.validarETocar(tenantId, sessaoId, tipo, token)
    }
    if (!valido) {
        call.respond(
            HttpStatusCode.Conflict,
            mapOf(
                "codigo" to "LOCK_INVALIDO",
                "erro" to "Sua sessão nesta etapa não é mais válida (expirou por inatividade, foi aberta em outra aba/aparelho ou outro operador assumiu). Volte à fila e abra a conferência de novo.",
            ),
        )
    }
    return valido
}

private suspend fun resolverSessao(call: io.ktor.server.application.ApplicationCall): Triple<String, UUID, UUID>? {
    val claims = call.exigirAuth() ?: return null
    val slug = call.request.queryParameters["tenant"]
    val sessaoId = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
    if (slug.isNullOrBlank() || sessaoId == null) {
        call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e id (path) são obrigatórios"))
        return null
    }
    val tenantId = resolverTenantId(slug)
    if (tenantId == null) {
        call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant '$slug' não encontrado"))
        return null
    }
    if (tenantId != claims.tenantId) {
        call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
        return null
    }
    if (!exigirTopPermitida(call, tenantId, sessaoId)) return null
    return Triple(slug, sessaoId, tenantId)
}

/**
 * Toda rota da sessão de conferência passa aqui: a TOP da nota precisa estar liberada pra conta
 * logada (PermissoesRecurso — inclusive conta de estação; admin passa sempre). Sessão inexistente
 * passa (a rota responde 404 do jeito dela).
 */
private suspend fun exigirTopPermitida(call: io.ktor.server.application.ApplicationCall, tenantId: UUID, sessaoId: UUID): Boolean {
    val claims = call.exigirAuth() ?: return false
    if (PermissoesRecurso.acessoTotal(claims)) return true
    val sessao = SeparacaoRepository.buscarSessao(tenantId, sessaoId) ?: return true
    if (!wms.backend.permissoes.EmpresasAcesso.podeVerNota(claims, sessao.nunota.toLong())) {
        responderEmpresaNaoAutorizada(call)
        return false
    }
    val codtop = TarefasRepository.codTipOperPorNunota(tenantId, listOf(sessao.nunota))[sessao.nunota]
    if (PermissoesRecurso.podeUsarTop(claims, codtop)) return true
    responderTopNaoAutorizada(call)
    return false
}

private suspend fun responderEmpresaNaoAutorizada(call: io.ktor.server.application.ApplicationCall) {
    call.respond(
        HttpStatusCode.Forbidden,
        mapOf("codigo" to "EMPRESA_NAO_AUTORIZADA", "erro" to "Esta nota é de uma empresa que o seu usuário não acessa."),
    )
}

private suspend fun responderTopNaoAutorizada(call: io.ktor.server.application.ApplicationCall) {
    call.respond(
        HttpStatusCode.Forbidden,
        mapOf("codigo" to "TOP_NAO_AUTORIZADA", "erro" to "Você não tem permissão para conferir notas deste Tipo de Operação."),
    )
}

private fun resolverTenantId(slug: String): UUID? =
    TenantRepository.buscarPorSlug(slug)?.id?.let { UUID.fromString(it) }
