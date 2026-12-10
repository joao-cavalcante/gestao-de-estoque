package wms.backend.tarefas

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import wms.backend.erp.LoadRecordsRequest
import wms.backend.erp.SankhyaLoadRecordsClient
import wms.backend.tenancy.TenantTx
import java.time.Instant
import java.util.UUID

/**
 * Job de sincronização Sankhya -> base local. Roda a query real da tela
 * nativa "Fila de Conferência" (DatasetSP.loadRecords, mesmo contrato
 * confirmado ao vivo contra o Modial) e reconcilia cada linha via
 * TarefasRepository.reconciliarLinhaTx.
 *
 * Sem campo de auditoria de alteração (DHALTER não existe nesta entidade
 * do Sankhya — confirmado) para filtro incremental: cada ciclo reconsulta
 * o conjunto FILTRADO inteiro (o próprio CRITERIO_BASE já restringe a
 * "precisa conferência", um recorte pequeno — não é "a base inteira" da
 * tabela de notas). Idempotência vem do upsert por (tenant_id, nunota) no
 * repositório, não de um corte incremental por data.
 *
 * Reconciliação inteira roda numa ÚNICA transação por tenant por ciclo
 * (não uma por linha) — é o "bulkhead correto": no máximo 1 conexão do
 * pool compartilhada por tenant por ciclo, não 1 por nota.
 */
object TarefaSyncService {

    // TipoOperacao.NUCCO entra aqui (não só pra exibir a nota) porque é a ÚNICA
    // fonte confiável do vínculo TOP->NUCCO: a entidade "TipoOperacao" isolada via
    // CRUDServiceProvider (usada em wms.backend.tipooperacao) não lista todo TOP
    // realmente em uso — confirmado ao vivo que CODTIPOPER 1011 (CUBAGEM DE
    // PEDIDO), que aparece normalmente aqui, nunca aparece numa varredura
    // completa daquela entidade. O espelho de Tipos de Operação é derivado
    // DESTES dados (ver TipoOperacaoSyncService), não de uma consulta própria.
    private val FIELDS = listOf(
        "NUNOTA", "NUMNOTA", "DTNEG", "CODEMP", "Empresa.NOMEFANTASIA",
        "CODTIPOPER", "TipoOperacao.DESCROPER", "TipoOperacao.NUCCO", "CODVEND", "Vendedor.APELIDO",
        "STATUSNOTA", "TIPMOV", "CODPARC", "Parceiro.NOMEPARC",
        // TGFCAB.ORDEMCARGA — número da ordem/onda de carga; base do filtro
        // "Ordem de Carga" da fila (igual ao fila-de-conferencia legado).
        "ORDEMCARGA",
        // TGFCAB.AD_TURNOENTREGA — período pro card da fila: Negri D Diurno | N Noturno (TDDOPC, 17/11/2026).
        "AD_TURNOENTREGA",
        // TGFCAB.AD_EXPRESS / AD_RETIRA / AD_ENTREGA ('S'/'N') — modalidade do pedido: pin no card da
        // fila, filtro rápido e ícones no Mapa de Separação.
        "AD_EXPRESS", "AD_RETIRA", "AD_ENTREGA",
        // TGFCAB.PESOBRUTO (KG) — "peso a separar" da TV. Conferido com a soma QTDNEG x TGFPRO.PESOBRUTO
        // dos itens em 15 pedidos com ordem de carga: bate em todos.
        "PESOBRUTO",
        // Card da fila (17/11/2026, mapeado na Negri — docs/sankhya-banco.md "Dados de expedição do pedido"):
        // QTDVOL = volumes previstos (soma das quantidades na unidade de venda, já antes da conferência);
        // AD_DHNEG = data/hora do pedido (idade); DTPREVENT = previsão de entrega; AD_OBSSEP = obs. do vendedor
        // (preenchida no pedido — horário de recebimento, dias, avisos).
        "QTDVOL", "AD_DHNEG", "DTPREVENT", "AD_OBSSEP",
        // Ponteiro pra conferência atual (NULL = nunca teve ou foi excluída —
        // fica preenchido permanentemente uma vez setado, mesmo após
        // finalização) + liberação do vendedor. Já eram usados dentro do
        // CRITERIO_BASE abaixo, mas nunca eram lidos pro resultado — agora
        // ancoram a resolução de status em StatusOperacional/reconciliarLoteTx
        // em vez de inferir "a conferência mais recente da nota".
        "NUCONFATUAL", "LIBCONF",
    )

    // Status por NUCONF exato (ver StatusOperacional/reconciliarLoteTx) — só
    // consultado pras notas com NUCONFATUAL preenchido; TGFCON2.STATUS é a
    // fonte de verdade real confirmada com o usuário (não o campo calculado
    // STATUSCONFERENCIA de CabecalhoNota).
    private val FIELDS_CONF = listOf("NUCONF", "STATUS")

    // Critério real da tela nativa "Fila de Conferência" (via
    // FilaConferenciaCrudListener), capturado do app oficial — verbatim,
    // sem nenhum campo AD_.
    private const val CRITERIO_BASE = """( (   (TipoOperacao->ConfiguracaoConferencia->APRESFILASEMPRE = 'S'      OR EXISTS(           SELECT 1                   FROM TGFITE ITE           WHERE ITE.NUNOTA = TGFCAB.NUNOTA          AND (ITE.PENDENTE = 'S' OR TipoOperacao->ConfiguracaoConferencia->MOMENTOCONFERENCIA = 'C')           AND (EXISTS(                      SELECT 1 FROM TGFPRO PROD                                 WHERE (PROD.EXCLUIRCONF IS NULL OR PROD.EXCLUIRCONF = 'N')                                  AND PROD.CODPROD = ITE.CODPROD))                          )    ) AND (      (TipoOperacao->ConfiguracaoConferencia->MOMENTOCONFERENCIA = 'F' AND this.STATUSNOTA = 'L')       OR       (TipoOperacao->ConfiguracaoConferencia->MOMENTOCONFERENCIA = 'C' AND this.LIBCONF = 'S')      )  AND (      this.NUCONFATUAL IS NULL        OR (            TipoOperacao->ConfiguracaoConferencia->MOMENTOCONFERENCIA = 'F'            AND TipoOperacao->ConfiguracaoConferencia->MULTENTREGAS = 'S' AND this.LIBCONF = 'S'            )        OR NOT EXISTS(                    SELECT 1                    FROM TGFCON2 CON2                    WHERE CON2.NUCONF = this.NUCONFATUAL                      AND CON2.STATUS IN('F','D')                   )        OR 'S' = 'N'         ) ))"""

    /** Lança exceção em caso de falha — quem chama (SyncWorkerPool) decide o backoff. */
    suspend fun sincronizarTenant(tenantSlug: String, tenantId: UUID) {
        val inicioSync = System.nanoTime()
        val raw = SankhyaLoadRecordsClient.loadRecords(
            tenantSlug,
            LoadRecordsRequest(
                entityName = "CabecalhoNota",
                fields = FIELDS,
                criteriaExpression = CRITERIO_BASE,
                orderByExpression = "NUNOTA DESC",
            ),
        )
        val rows = SankhyaLoadRecordsClient.parseRows(raw, FIELDS)
        val agora = Instant.now()

        val nuconfsAtuais = rows.mapNotNull { it["NUCONFATUAL"]?.toIntOrNull() }.distinct()
        val statusPorNuconf = buscarStatusPorNuconf(tenantSlug, nuconfsAtuais)

        val linhas = rows.mapNotNull { r ->
            val nunota = r["NUNOTA"]?.toLongOrNull() ?: return@mapNotNull null
            val nuconfAtual = r["NUCONFATUAL"]?.toIntOrNull()
            val libconf = r["LIBCONF"]
            val statusTgfcon2Raw = nuconfAtual?.let { statusPorNuconf[it] }
            val dadosJson = buildJsonObject {
                FIELDS.forEach { campo -> put(campo, r[campo]) }
            }.toString()
            LinhaSankhya(nunota, nuconfAtual, libconf, statusTgfcon2Raw, dadosJson)
        }

        println("SYNC tenant=$tenantSlug etapa=leitura-pedidos ms=${(System.nanoTime() - inicioSync) / 1_000_000}")
        val notasResetadas = withContext(Dispatchers.IO) {
            // 1 transação por tenant por ciclo, reconciliação em LOTE (1
            // SELECT + no máximo 2 lotes de escrita, não ~2 idas ao banco
            // por nota) — statement_timeout mais folgado que o da API.
            TenantTx.run(tenantId, statementTimeoutMs = 30_000) {
                TarefasRepository.reconciliarLoteTx(tenantId, linhas)
            }
        }

        // Nota que voltou pra aguardando (conferência excluída ou reaberta pra
        // recontagem no Sankhya): a sessão de separação local ficou obsoleta
        // (etapas concluídas, itens conferidos) — cancela pra o próximo
        // `iniciar` criar uma limpa.
        if (notasResetadas.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                wms.backend.separacao.SeparacaoRepository.cancelarSessoesAtivasPorNotas(tenantId, notasResetadas)
            }
        }

        medirEtapa(tenantSlug, "nao-vistas") {
            withContext(Dispatchers.IO) {
                revalidarNaoVistasNoCiclo(tenantSlug, tenantId, vistasNesteCiclo = linhas.map { it.nunota }.toSet())
            }
        }

        medirEtapa(tenantSlug, "concluidas-excluidas") {
            runCatching { withContext(Dispatchers.IO) { removerConcluidasExcluidas(tenantSlug, tenantId) } }
                .onFailure { println("AVISO: conferidas excluídas no Sankhya (tenant $tenantSlug) falhou: ${it.message}") }
        }

        // Sessão com todas as etapas concluídas mas sem finalização (processo caiu no meio): destrava.
        medirEtapa(tenantSlug, "destravar-sessoes") {
            runCatching { wms.backend.separacao.SeparacaoService.destravarSessoesSemFinalizacao(tenantSlug, tenantId) }
                .onFailure { println("AVISO: destravar sessões (tenant $tenantSlug) falhou: ${it.message}") }
        }

        // Notas de ajuste de peso da compra (nota do fornecedor já confirmada) — só com ajustePesoCompra.habilitado.
        medirEtapa(tenantSlug, "ajuste-peso") {
            runCatching { wms.backend.separacao.AjustePesoCompra.processarPendentes(tenantSlug, tenantId) }
                .onFailure { println("AVISO: ajuste de peso da compra (tenant $tenantSlug) falhou: ${it.message}") }
        }

        // Endereçamento (27/11/2026): tarefas de armazenagem das compras aprovadas com o ajuste já gerado (addon TOR).
        medirEtapa(tenantSlug, "armazenagem") {
            runCatching { wms.backend.armazenagem.Armazenagem.gerarPendentes(tenantSlug, tenantId) }
                .onFailure { println("AVISO: tarefas de armazenagem (tenant $tenantSlug) falharam: ${it.message}") }
        }


        // As três leituras abaixo são independentes — rodam juntas (10/11/2026: em sequência somavam o tempo de cada
        // uma e o sync inteiro, inclusive o resync pós liberação de corte, levava ~4,5 s).
        coroutineScope {
            launch {
                medirEtapa(tenantSlug, "situacao-ocs") {
                    // Situação (aberta/fechada) das OCs que estão na fila — reflete abrir/fechar no Sankhya em ~1 ciclo.
                    runCatching {
                        // Só OCs de pedidos ainda não conferidos ou dos últimos 15 dias — antes relia toda OC da história
                        // (>1000, 3 consultas por ciclo; 10/11/2026). As demais seguem pelo cache de transporte (10 min).
                        val ocs = withContext(Dispatchers.IO) { TarefasRepository.listar(tenantId) }
                            .filter { it.statusOperacional !in STATUS_CONFERIDA_NOTA || recente(it.dataMovimento) }
                            .mapNotNull { it.ordemCarga }
                        wms.backend.mapaseparacao.TransporteOrdemCarga.atualizarSituacoes(tenantSlug, tenantId, ocs)
                    }.onFailure { println("AVISO: situação das OCs (tenant $tenantSlug) falhou: ${it.message}") }
                }
            }
            launch {
                medirEtapa(tenantSlug, "notas-fiscais") {
                    // Nota fiscal de cada pedido conferido (número + situação) pra fila.
                    runCatching {
                        val conferidos = withContext(Dispatchers.IO) { TarefasRepository.listar(tenantId) }
                            .filter { it.statusOperacional in STATUS_CONFERIDA_NOTA && recente(it.dataMovimento) }.map { it.nunota }
                        NotasFiscaisPedido.atualizar(tenantSlug, tenantId, conferidos)
                    }.onFailure { println("AVISO: notas fiscais dos pedidos (tenant $tenantSlug) falhou: ${it.message}") }
                }
            }
            launch {
                // Motivo da divergência na observação da devolução / nota complementar que o Sankhya gerou (10/11/2026).
                medirEtapa(tenantSlug, "motivo-divergencia") {
                    runCatching {
                        val p = wms.backend.separacao.AjustePesoCompra.parametros(tenantId)
                        wms.backend.separacao.MotivoDivergenciaCompra.anotarDerivadas(tenantSlug, tenantId, listOfNotNull(p.topEntrada, p.topSaida))
                    }.onFailure { println("AVISO: motivo da divergência nas notas da compra (tenant $tenantSlug) falhou: ${it.message}") }
                }
            }
            launch {
                // Tela Entrada (19/11/2026): confirmação da compra conferida e notas de devolução/complemento.
                medirEtapa(tenantSlug, "entrada-situacao") {
                    runCatching {
                        val compras = withContext(Dispatchers.IO) { wms.backend.entrada.EntradaService.comprasParaReler(tenantId) }
                        wms.backend.entrada.EntradaSituacao.atualizar(tenantSlug, tenantId, compras)
                    }.onFailure { println("AVISO: situação das compras da Entrada (tenant $tenantSlug) falhou: ${it.message}") }
                }
            }
            launch {
                // Auditoria de Recebimento (25/11/2026): histórico das compras conferidas e o que ainda não fechou.
                medirEtapa(tenantSlug, "auditoria-recebimento") {
                    runCatching { wms.backend.entrada.AuditoriaRecebimento.sincronizar(tenantSlug, tenantId) }
                        .onFailure { println("AVISO: auditoria de recebimento (tenant $tenantSlug) falhou: ${it.message}") }
                }
            }
            launch {
                medirEtapa(tenantSlug, "aguardando-nota") {
                    // "Aguardando nota" (V58): nota faturada/confirmada direto no Sankhya, ou conferência reaberta, sai da fila.
                    runCatching { wms.backend.aguardandonota.AguardandoNotaService.revalidarTodos(tenantSlug, tenantId) }
                        .onFailure { println("AVISO: revalidação de aguardando nota (tenant $tenantSlug) falhou: ${it.message}") }
                }
            }
        }
        println("SYNC tenant=$tenantSlug etapa=total ms=${(System.nanoTime() - inicioSync) / 1_000_000}")
    }

    /** `SYNC tenant=x etapa=y ms=z` no log — pra saber qual parte do ciclo pesa. */
    private suspend fun <T> medirEtapa(tenantSlug: String, etapa: String, bloco: suspend () -> T): T {
        val inicio = System.nanoTime()
        try {
            return bloco()
        } finally {
            println("SYNC tenant=$tenantSlug etapa=$etapa ms=${(System.nanoTime() - inicio) / 1_000_000}")
        }
    }

    /**
     * Preventivo pra "nota saiu do CRITERIO_BASE e a tarefa local fica presa pra
     * sempre no último status visto" — o CRITERIO_BASE só devolve o que "precisa
     * conferência"; uma nota some da resposta por DOIS motivos bem diferentes, e
     * sem isto os dois travavam a tarefa local igual:
     *
     * 1. Excluída FISICAMENTE no Sankhya (causa raiz confirmada de uma limpeza em
     *    massa de pedidos) — não existe mais em CabecalhoNota de jeito nenhum.
     * 2. Conferência FINALIZADA/liberada direto no Sankhya (corte, liberação de
     *    corte, etc.) ENTRE dois ciclos de sync — a nota ainda existe, só que
     *    TGFCON2.STATUS virou F/D antes do sync ver esse estado, então some da
     *    fila sem o reconciliarLoteTx normal nunca ter processado essa transição
     *    (caso real confirmado: nunota 57718, ficou preso em 'aguardando_corte'
     *    mesmo já liberado/finalizado no Sankhya).
     *
     * Só investiga tarefas locais ATIVAS (não-final, ver
     * TarefasRepository.listarNunotasAtivasTx) que não vieram neste ciclo. Pra
     * cada uma, busca o estado real em CabecalhoNota SEM CRITERIO_BASE (com os
     * MESMOS FIELDS do ciclo normal, pra não gravar um `dados` incompleto) — as
     * que ainda existem são REVALIDADAS pela mesma reconciliarLoteTx do ciclo
     * principal (idêntica regra de transição/auditoria, sem duplicar lógica); as
     * que não existem mais são removidas.
     */
    /** Último varrimento de conferidas excluídas por tenant — não precisa rodar a cada ciclo. */
    private val ultimaVerificacaoConcluidas = java.util.concurrent.ConcurrentHashMap<UUID, Instant>()
    private val INTERVALO_CONCLUIDAS = java.time.Duration.ofMinutes(5)
    /** Mesma janela da fase "Nota" da fila (tarefa.model.ts: recente 15 dias). */
    private val JANELA_CONCLUIDAS = java.time.Duration.ofDays(15)

    /**
     * Conferida e depois EXCLUÍDA no Sankhya: revalidarNaoVistasNoCiclo só olha as ativas, então essas ficavam
     * na fila para sempre ("Aguardando nota" com o mesmo NUMNOTA repetido quando a entrada é relançada).
     * Existência e ORDEMCARGA (SELECT NUNOTA, ORDEMCARGA), a cada 5 min, das concluídas dos últimos 15 dias — não
     * reconcilia status; a OC é corrigida quando o pedido foi trocado de OC depois de conferido.
     */
    private suspend fun removerConcluidasExcluidas(tenantSlug: String, tenantId: UUID) {
        val agora = Instant.now()
        val ultima = ultimaVerificacaoConcluidas[tenantId]
        if (ultima != null && ultima.plus(INTERVALO_CONCLUIDAS).isAfter(agora)) return
        ultimaVerificacaoConcluidas[tenantId] = agora

        val candidatas = TenantTx.run(tenantId) {
            TarefasRepository.listarNunotasConcluidasDesdeTx(tenantId, agora.minus(JANELA_CONCLUIDAS))
        }
        if (candidatas.isEmpty()) return

        // ORDEMCARGA junto: pedido conferido e depois trocado de OC no Sankhya não volta mais pelo CRITERIO_BASE.
        val ordemCargaPorNunota = mutableMapOf<Long, String?>()
        candidatas.chunked(500).forEach { lote ->
            wms.backend.erp.SankhyaDbExplorerClient.executarQuery(
                tenantSlug,
                "SELECT NUNOTA, ORDEMCARGA FROM TGFCAB WHERE NUNOTA IN (${lote.joinToString(",")})",
            ).forEach { r ->
                val nunota = r["NUNOTA"]?.toBigDecimalOrNull()?.toLong() ?: return@forEach
                ordemCargaPorNunota[nunota] = r["ORDEMCARGA"]
            }
        }
        val existentes = ordemCargaPorNunota.keys
        if (existentes.isNotEmpty()) {
            val corrigidas = TenantTx.run(tenantId) { TarefasRepository.atualizarOrdemCargaTx(tenantId, ordemCargaPorNunota) }
            if (corrigidas.isNotEmpty()) println("Sync: OC trocada no Sankhya depois da conferência (tenant $tenantSlug): $corrigidas")
        }
        // Resposta vazia pra um lote grande é mais provável falha de leitura do que exclusão em massa — não apaga.
        if (existentes.isEmpty() && candidatas.size > 20) {
            println("AVISO: nenhuma das ${candidatas.size} conferidas recentes voltou do Sankhya (tenant $tenantSlug) — nada removido")
            return
        }
        val inexistentes = candidatas.filterNot { it in existentes }
        if (inexistentes.isNotEmpty()) {
            println("Sync: removendo conferidas excluídas no Sankhya (tenant $tenantSlug): $inexistentes")
            TenantTx.run(tenantId) { TarefasRepository.removerInexistentesNoSankhyaTx(tenantId, inexistentes) }
        }
    }

    private suspend fun revalidarNaoVistasNoCiclo(tenantSlug: String, tenantId: UUID, vistasNesteCiclo: Set<Long>) {
        val ativasLocais = TenantTx.run(tenantId) { TarefasRepository.listarNunotasAtivasTx(tenantId) }
        val candidatas = ativasLocais.filterNot { it in vistasNesteCiclo }
        if (candidatas.isEmpty()) return

        val existentes = mutableSetOf<Long>()
        val linhasRevalidadas = mutableListOf<LinhaSankhya>()

        candidatas.chunked(200).forEach { lote ->
            val raw = SankhyaLoadRecordsClient.loadRecords(
                tenantSlug,
                LoadRecordsRequest(
                    entityName = "CabecalhoNota",
                    fields = FIELDS,
                    criteriaExpression = "NUNOTA IN (${lote.joinToString(",")})",
                ),
            )
            val rows = SankhyaLoadRecordsClient.parseRows(raw, FIELDS)
            val nuconfsLote = rows.mapNotNull { it["NUCONFATUAL"]?.toIntOrNull() }.distinct()
            val statusPorNuconfLote = buscarStatusPorNuconf(tenantSlug, nuconfsLote)

            rows.forEach { r ->
                val nunota = r["NUNOTA"]?.toLongOrNull() ?: return@forEach
                existentes += nunota
                val nuconfAtual = r["NUCONFATUAL"]?.toIntOrNull()
                val libconf = r["LIBCONF"]
                val statusTgfcon2Raw = nuconfAtual?.let { statusPorNuconfLote[it] }
                val dadosJson = buildJsonObject { FIELDS.forEach { campo -> put(campo, r[campo]) } }.toString()
                linhasRevalidadas += LinhaSankhya(nunota, nuconfAtual, libconf, statusTgfcon2Raw, dadosJson)
            }
        }

        val inexistentes = candidatas.filterNot { it in existentes }
        if (inexistentes.isNotEmpty()) {
            TenantTx.run(tenantId) { TarefasRepository.removerInexistentesNoSankhyaTx(tenantId, inexistentes) }
        }

        if (linhasRevalidadas.isNotEmpty()) {
            val notasResetadas = TenantTx.run(tenantId, statementTimeoutMs = 30_000) {
                TarefasRepository.reconciliarLoteTx(tenantId, linhasRevalidadas)
            }
            if (notasResetadas.isNotEmpty()) {
                wms.backend.separacao.SeparacaoRepository.cancelarSessoesAtivasPorNotas(tenantId, notasResetadas)
            }
        }
    }

    /**
     * TGFCON2.STATUS por NUCONF exato — não mais "a mais recente por
     * NUNOTAORIG": cada nota já sabe seu NUCONF ativo via TGFCAB.NUCONFATUAL
     * (lido em FIELDS), então a busca é uma correspondência direta, sem
     * ambiguidade entre a conferência atual e uma anterior da mesma nota.
     * NUCONF sem linha correspondente fica de fora do mapa (não deveria
     * acontecer com NUCONFATUAL preenchido — anomalia defensiva, tratada
     * como "" por quem chama).
     */
    private suspend fun buscarStatusPorNuconf(tenantSlug: String, nuconfs: List<Int>): Map<Int, String> {
        if (nuconfs.isEmpty()) return emptyMap()

        val raw = SankhyaLoadRecordsClient.loadRecords(
            tenantSlug,
            LoadRecordsRequest(
                entityName = "CabecalhoConferencia",
                fields = FIELDS_CONF,
                criteriaExpression = "NUCONF IN (${nuconfs.joinToString(",")})",
            ),
        )
        val rows = SankhyaLoadRecordsClient.parseRows(raw, FIELDS_CONF)

        return rows
            .mapNotNull { r ->
                val nuconf = r["NUCONF"]?.toIntOrNull() ?: return@mapNotNull null
                nuconf to (r["STATUS"] ?: "")
            }
            .toMap()
    }
}

/** Status de tarefa conferida — só esses pedidos podem ter nota (NotasFiscaisPedido). */
private val STATUS_CONFERIDA_NOTA = setOf(
    StatusOperacional.CONCLUIDO.codigo, StatusOperacional.CONCLUIDO_DIVERGENTE.codigo,
    StatusOperacional.RECONTAGEM_CONCLUIDA.codigo, StatusOperacional.RECONTAGEM_CONCLUIDA_DIVERGENTE.codigo,
)

/** DTNEG ("dd/MM/yyyy ...") nos últimos 15 dias — o que a fila ainda mostra. Data ilegível = entra. */
private fun recente(dataMovimento: String?): Boolean {
    val m = Regex("""^(\d{2})/(\d{2})/(\d{4})""").find(dataMovimento?.trim() ?: return true) ?: return true
    val (d, mes, a) = m.destructured
    val data = runCatching { java.time.LocalDate.of(a.toInt(), mes.toInt(), d.toInt()) }.getOrNull() ?: return true
    return !data.isBefore(java.time.LocalDate.now().minusDays(15))
}
