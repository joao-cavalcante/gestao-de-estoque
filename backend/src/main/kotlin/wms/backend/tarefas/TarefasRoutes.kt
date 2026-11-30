package wms.backend.tarefas

import io.ktor.http.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import wms.backend.auth.ClaimsToken
import wms.backend.auth.exigirAuth
import wms.backend.permissoes.PermissoesRecurso
import wms.backend.tenancy.TenantRepository
import java.util.UUID

/**
 * Único jeito do frontend enxergar tarefas — lê EXCLUSIVAMENTE a base
 * local (Postgres), nunca aciona o Sankhya na hora da requisição. Quem
 * mantém isso atualizado é o TarefaSyncScheduler, em background.
 */
fun Route.tarefasRoutes() {
    route("/api/tarefas") {

        get {
            val claims = call.exigirAuth() ?: return@get
            val slug = call.request.queryParameters["tenant"]
            if (slug.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "query param 'tenant' é obrigatório"))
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

            call.respond(comEtapaRecebimento(tenantId, comAjustePeso(tenantId, comNotaFiscal(tenantId, comNotaPendente(tenantId, comCarregamento(tenantId, comTransporte(slug, tenantId, comOcAtual(tenantId, filtrarPorTop(claims, tenantId, TarefasRepository.listar(tenantId))))))))))
        }

        // Sincronização sob demanda ("forçar sync"): roda o mesmo ciclo do job de
        // background na hora e devolve a fila já atualizada. Útil quando o operador
        // mexeu na conferência direto no Sankhya e não quer esperar o ciclo de ~60s.
        post("/sincronizar") {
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
            try {
                TarefaSyncService.sincronizarTenant(slug, tenantId)
                call.respond(comEtapaRecebimento(tenantId, comAjustePeso(tenantId, comNotaFiscal(tenantId, comNotaPendente(tenantId, comCarregamento(tenantId, comTransporte(slug, tenantId, comOcAtual(tenantId, filtrarPorTop(claims, tenantId, TarefasRepository.listar(tenantId))))))))))
            } catch (e: Exception) {
                call.respond(
                    HttpStatusCode.BadGateway,
                    mapOf("erro" to "Falha ao sincronizar com o Sankhya: ${e.message ?: e::class.simpleName ?: "erro desconhecido"}"),
                )
            }
        }

        post("/{nunota}/concluir") {
            val claims = call.exigirAuth() ?: return@post
            val slug = call.request.queryParameters["tenant"]
            val nunota = call.parameters["nunota"]?.toLongOrNull()
            if (slug.isNullOrBlank() || nunota == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e nunota (path) são obrigatórios"))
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

            val body = call.receive<ConcluirTarefaRequest>()

            // Resposta rápida ao usuário: grava local e devolve na hora.
            val encontrada = TarefasRepository.concluirLocal(tenantId, nunota, body.operador)
            if (!encontrada) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tarefa nunota=$nunota não encontrada para o tenant '$slug'"))
                return@post
            }

            // Write-back real no Sankhya é assíncrono (fila com retry) —
            // não bloqueia a resposta.
            WriteBackQueue.enfileirar(slug, tenantId, nunota)

            call.respond(HttpStatusCode.Accepted, mapOf("ok" to true, "pendenteWriteBack" to true))
        }

        // Pendências do ajuste de peso (erro / falhando / parado no meio) — tela "Pendências de integração".
        get("/ajuste-peso/pendencias") {
            val claims = call.exigirAuth() ?: return@get
            call.respond(wms.backend.separacao.AjustePesoCompra.pendencias(claims.tenantId))
        }

        // Compra: ajuste de peso que parou em erro (5 tentativas) volta pra fila do ciclo de sincronização.
        post("/{nunota}/ajuste-peso/reprocessar") {
            val claims = call.exigirAuth() ?: return@post
            val slug = call.request.queryParameters["tenant"]
            val nunota = call.parameters["nunota"]?.toLongOrNull()
            if (slug.isNullOrBlank() || nunota == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "'tenant' (query) e nunota (path) são obrigatórios"))
                return@post
            }
            val tenantId = resolverTenantId(slug)
            if (tenantId == null || tenantId != claims.tenantId) {
                call.respond(HttpStatusCode.Forbidden, mapOf("erro" to "token não pertence a este tenant"))
                return@post
            }
            val n = wms.backend.separacao.AjustePesoCompra.reprocessar(tenantId, nunota)
            call.respond(mapOf("reprocessados" to n))
        }
    }
}

private fun resolverTenantId(slug: String): UUID? =
    TenantRepository.buscarPorSlug(slug)?.id?.let { UUID.fromString(it) }

/** Fila só com as notas cuja TOP a conta logada pode conferir (PermissoesRecurso; admin vê tudo). */
/**
 * Carregamento nas notas CONFERIDAS com OC (as únicas que a fila mostra como "a carregar", e só com o filtro
 * de OC). Notas concluídas há mais de [DIAS_CARREGAMENTO] dias ficam de fora — não pesa na fila.
 */
private fun comCarregamento(tenantId: UUID, tarefas: List<TarefaApiDto>): List<TarefaApiDto> {
    val conferidas = tarefas.filter { it.ordemCarga != null && it.statusOperacional in STATUS_CONFERIDA_FILA }.map { it.nunota }
    if (conferidas.isEmpty()) return tarefas
    val resumo = wms.backend.reconferencia.ReconferenciaService.resumoCarregamento(tenantId, conferidas, DIAS_CARREGAMENTO)
    return tarefas.map { t -> resumo[t.nunota]?.let { t.copy(carregamento = it) } ?: t }
}

/** OC atual do pedido conferido (o espelho local fica com a antiga se o pedido trocou de OC depois de conferido). */
private fun comOcAtual(tenantId: UUID, tarefas: List<TarefaApiDto>): List<TarefaApiDto> {
    val atual = NotasFiscaisPedido.ocAtualDoCache(tenantId)
    if (atual.isEmpty()) return tarefas
    return tarefas.map { t ->
        val oc = atual[t.nunota] ?: return@map t
        val nova = oc.takeIf { it > 0 }
        if (nova == t.ordemCarga) t else t.copy(ordemCarga = nova)
    }
}

/** Compra: situação das notas de ajuste de peso (leitura local). */
private fun comAjustePeso(tenantId: UUID, tarefas: List<TarefaApiDto>): List<TarefaApiDto> {
    val ajustes = runCatching { wms.backend.separacao.AjustePesoCompra.situacaoPorNota(tenantId, tarefas.map { it.nunota }) }
        .getOrElse { println("AVISO: ajustes de peso da fila: ${it.message}"); emptyMap() }
    if (ajustes.isEmpty()) return tarefas
    return tarefas.map { t ->
        ajustes[t.nunota]?.let { l -> t.copy(ajustesPeso = l.map { AjustePesoDto(it.sentido, it.status, it.nunotaAjuste, it.erro) }) } ?: t
    }
}

/** Nota fiscal de cada pedido (cache do sync de fundo — ver NotasFiscaisPedido). */
private fun comNotaFiscal(tenantId: UUID, tarefas: List<TarefaApiDto>): List<TarefaApiDto> {
    val notas = NotasFiscaisPedido.doCache(tenantId)
    if (notas.isEmpty()) return tarefas
    return tarefas.map { t -> notas[t.nunota]?.let { t.copy(notaFiscal = it) } ?: t }
}

/** Pedido conferido aguardando nota fiscal confirmada (V58) — leitura local; o sync de fundo revalida no Sankhya. */
/** 30/11/2026 — compra: em que pé está o recebimento (item na balança / contagem encerrada aguardando lote). */
private fun comEtapaRecebimento(tenantId: UUID, tarefas: List<TarefaApiDto>): List<TarefaApiDto> {
    val etapas = runCatching { wms.backend.recebimentodoca.RecebimentoContagem.etapasPorNota(tenantId) }.getOrDefault(emptyMap())
    if (etapas.isEmpty()) return tarefas
    return tarefas.map { t -> etapas[t.nunota.toInt()]?.let { t.copy(etapaRecebimento = it) } ?: t }
}

private fun comNotaPendente(tenantId: UUID, tarefas: List<TarefaApiDto>): List<TarefaApiDto> {
    val pendentes = wms.backend.aguardandonota.AguardandoNotaService.pendentesLocal(tenantId)
    if (pendentes.isEmpty()) return tarefas
    return tarefas.map { t -> pendentes[t.nunota]?.let { t.copy(notaPendente = it) } ?: t }
}

private const val DIAS_CARREGAMENTO = 7L
private val STATUS_CONFERIDA_FILA = setOf(
    StatusOperacional.CONCLUIDO.codigo, StatusOperacional.CONCLUIDO_DIVERGENTE.codigo,
    StatusOperacional.RECONTAGEM_CONCLUIDA.codigo, StatusOperacional.RECONTAGEM_CONCLUIDA_DIVERGENTE.codigo,
)

/** Motorista/veículo da OC nos cards — só do cache (ver TransporteOrdemCarga.doCache), a fila continua sem esperar o Sankhya. */
private fun comTransporte(slug: String, tenantId: UUID, tarefas: List<TarefaApiDto>): List<TarefaApiDto> {
    val ocs = tarefas.mapNotNull { it.ordemCarga }
    if (ocs.isEmpty()) return tarefas
    val transporte = wms.backend.mapaseparacao.TransporteOrdemCarga.doCache(slug, tenantId, ocs)
    return tarefas.map { t ->
        t.ordemCarga?.let { transporte[it] }?.let { t.copy(
            motorista = it.motorista, placa = it.placa, veiculo = it.veiculo, ordemCargaFechada = it.situacao == "F",
            ocPesoMax = it.pesoMax, ocSaidaPrevista = it.saidaPrevista,
        ) } ?: t
    }
}

private fun filtrarPorTop(claims: ClaimsToken, tenantId: UUID, todas: List<TarefaApiDto>): List<TarefaApiDto> {
    // Acesso por empresa (V80): antes da TOP — o usuário só vê notas da(s) empresa(s) dele.
    val tarefas = wms.backend.permissoes.EmpresasAcesso.filtrar(claims, todas) { wms.backend.permissoes.EmpresasAcesso.codemp(it.codigoEmpresa) }
    if (PermissoesRecurso.acessoTotal(claims)) return tarefas
    val restritas = PermissoesRecurso.topsRestritas(tenantId)
    if (restritas.isEmpty()) return tarefas
    return tarefas.filter { PermissoesRecurso.podeUsarTop(claims, restritas, it.codigoTipoOperacao?.trim()?.toIntOrNull()) }
}
