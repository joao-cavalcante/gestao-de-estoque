package wms.backend.tarefas

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.greaterEq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inList
import org.jetbrains.exposed.sql.SqlExpressionBuilder.notInList
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.batchInsert
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.update
import wms.backend.separacao.SeparacaoRepository
import wms.backend.tenancy.TenantTx
import java.time.Instant
import java.util.UUID

/**
 * Uma linha crua vinda do loadRecords, pronta pra reconciliar.
 *
 * `nuconfAtual`/`libconf` vêm de TGFCAB (NUCONFATUAL/LIBCONF); `statusTgfcon2Raw`
 * é o STATUS de TGFCON2 pro NUCONF acima (só buscado quando `nuconfAtual` não é
 * nulo — null aqui não significa "vazio", significa "não se aplica"). A
 * resolução do status_operacional final (e a detecção de exclusão) acontece
 * dentro de `reconciliarLoteTx`, que é quem tem o valor anterior de `nuconfAtual`
 * pra comparar (ver StatusOperacional.kt).
 */
data class LinhaSankhya(
    val nunota: Long,
    val nuconfAtual: Int?,
    val libconf: String?,
    val statusTgfcon2Raw: String?,
    val dadosJson: String,
)

private data class InsercaoPendente(
    val nunotaInt: Int,
    val nuconfAtual: Int?,
    val statusSankhyaRaw: String,
    val statusOperacionalNovo: String,
    val dadosJson: String,
)

private data class AtualizacaoPendente(
    val nunotaInt: Int,
    val nuconfAtual: Int?,
    val statusSankhyaRaw: String,
    val statusOperacionalNovo: String,
    val dadosJson: String,
    val limparExecucao: Boolean,
)

private data class AuditoriaPendente(
    val nunotaInt: Int,
    val statusAnterior: String,
    val statusNovo: String,
    val motivo: String,
)

/**
 * Toda operação aqui passa por `TenantTx.run` — resolve a conexão certa
 * (compartilhada ou dedicada), seta `SET LOCAL app.tenant_id` (RLS) e
 * `SET LOCAL statement_timeout` (contenção de recurso). Funções `*Tx`
 * assumem que JÁ estão dentro de uma transação aberta por quem chama
 * (usadas pelo lote de sync — uma transação só por tenant por ciclo).
 */
object TarefasRepository {

    /**
     * Reconciliação em LOTE — 1 SELECT pra buscar todas as linhas
     * existentes do ciclo (não 1 por nota), decisão em memória (mesma
     * regra de sempre, ver StatusOperacional.kt), e gravação em lote
     * (`batchInsert` pras novas, updates individuais só pras que de fato
     * mudaram — não mais todas as N notas a cada ciclo).
     *
     * Isto é puramente uma otimização de I/O: pra 66 notas, o padrão
     * antigo (1 SELECT + 1 INSERT/UPDATE por nota) fazia ~130 idas ao
     * banco por tenant por ciclo; isto faz 1 SELECT + no máximo 2 lotes de
     * escrita — a REGRA DE NEGÓCIO (idempotência, pendente_write_back,
     * tabela de transição, auditoria condicional) é idêntica, só decidida
     * em memória em vez de round-trip por linha.
     */
    /**
     * Resolve o status_operacional (e o raw pra guardar em status_sankhya) de
     * uma linha, dado o `nuconfAtual` que a tarefa tinha ANTES deste ciclo
     * (null se é uma tarefa nova ou nunca teve conferência). Ver
     * StatusOperacional.kt pro raciocínio completo.
     */
    private fun resolverStatus(linha: LinhaSankhya, nuconfAtualAnterior: Int?): Pair<StatusOperacional, String> {
        val nuconf = linha.nuconfAtual
        if (nuconf != null) {
            val raw = linha.statusTgfcon2Raw ?: ""
            return mapearStatusTgfcon2(raw) to raw
        }
        if (nuconfAtualAnterior != null) {
            // Já teve NUCONFATUAL preenchido antes, agora não tem mais — exclusão
            // física da conferência. Sempre AGUARDANDO/AC, independente do LIBCONF
            // atual (que pode estar 'N' por causa da própria finalização anterior,
            // não por falta de liberação).
            return StatusOperacional.AGUARDANDO to "AC"
        }
        // Nunca teve conferência — LIBCONF decide se falta liberação do vendedor.
        return if (linha.libconf?.trim()?.uppercase() == "S") {
            StatusOperacional.AGUARDANDO to "AC"
        } else {
            StatusOperacional.AGUARDANDO_LIBERACAO to "AL"
        }
    }

    /**
     * Retorna as NUNOTAs deste ciclo cujo status operacional FINAL pertence à
     * família "aguardando" — quem chama usa pra invalidar a sessão de
     * separação local (uma nota nesses estados não deve ter conferência viva;
     * cobre conferência excluída/reaberta no Sankhya, com ou sem transição).
     */
    fun reconciliarLoteTx(tenantId: UUID, linhas: List<LinhaSankhya>): List<Long> {
        if (linhas.isEmpty()) return emptyList()
        val nunotasInt = linhas.map { it.nunota.toInt() }

        val existentesPorNunota = TarefasTable.selectAll()
            .where { (TarefasTable.tenantId eq tenantId) and (TarefasTable.nunota inList nunotasInt) }
            .associateBy { it[TarefasTable.nunota] }

        val agora = Instant.now()
        val paraInserir = mutableListOf<InsercaoPendente>()
        val paraAtualizar = mutableListOf<AtualizacaoPendente>()
        val paraAuditar = mutableListOf<AuditoriaPendente>()
        val exclusoesDetectadas = mutableListOf<Long>()

        for (linha in linhas) {
            val nunotaInt = linha.nunota.toInt()
            val existente = existentesPorNunota[nunotaInt]

            if (existente == null) {
                val (novoStatus, statusRaw) = resolverStatus(linha, nuconfAtualAnterior = null)
                paraInserir += InsercaoPendente(nunotaInt, linha.nuconfAtual, statusRaw, novoStatus.codigo, linha.dadosJson)
                continue
            }

            val nuconfAnterior = existente[TarefasTable.nuconfAtual]
            // Sinal inequívoco de exclusão física da conferência: tinha NUCONF,
            // agora não tem — NUCONFATUAL nunca zera numa finalização normal
            // (F/D/RF/RD ficam com ele preenchido permanentemente), então essa
            // transição só acontece quando a conferência foi excluída no
            // Sankhya. Dispara a limpeza de decisões de liberação de corte
            // obsoletas na hora — não é mais algo re-derivado depois via
            // histórico de auditoria quando uma sessão nova é criada.
            if (nuconfAnterior != null && linha.nuconfAtual == null) {
                exclusoesDetectadas += linha.nunota
            }

            val (novoStatus, statusSankhyaEfetivo) = resolverStatus(linha, nuconfAnterior)

            val statusSankhyaAnterior = existente[TarefasTable.statusSankhya]
            val dadosAnteriores = existente[TarefasTable.dados]

            // Comparação nos JSON já PARSEADOS (JsonObject == compara como
            // Map, ignora ordem de chave) — jsonb do Postgres não garante
            // preservar ordem de chave ao reler.
            val dadosSankhyaMudaram = statusSankhyaAnterior != statusSankhyaEfetivo ||
                nuconfAnterior != linha.nuconfAtual ||
                runCatching {
                    Json.parseToJsonElement(dadosAnteriores) != Json.parseToJsonElement(linha.dadosJson)
                }.getOrDefault(true)

            if (existente[TarefasTable.pendenteWriteBack]) {
                // Write-back local em voo: NÃO mexe no status operacional
                // (mantém o valor atual) — só refresca dados/statusSankhya
                // se algo mudou de verdade do lado do Sankhya.
                if (dadosSankhyaMudaram) {
                    paraAtualizar += AtualizacaoPendente(
                        nunotaInt = nunotaInt,
                        nuconfAtual = linha.nuconfAtual,
                        statusSankhyaRaw = statusSankhyaEfetivo,
                        statusOperacionalNovo = existente[TarefasTable.statusOperacional],
                        dadosJson = linha.dadosJson,
                        limparExecucao = false,
                    )
                }
                continue
            }

            val statusAtualLocal = StatusOperacional.porCodigo(existente[TarefasTable.statusOperacional])
            val transicao = TABELA_TRANSICAO.getValue(statusAtualLocal to novoStatus)

            // Idempotência real: só escreve se o Sankhya trouxe algo novo OU
            // se o status local ainda não reflete o que a reconciliação
            // exige (cobre "concluí local, mas o Sankhya já dizia aguardando
            // desde antes").
            if (!dadosSankhyaMudaram && statusAtualLocal == transicao.resultado) {
                continue
            }

            paraAtualizar += AtualizacaoPendente(
                nunotaInt = nunotaInt,
                nuconfAtual = linha.nuconfAtual,
                statusSankhyaRaw = statusSankhyaEfetivo,
                statusOperacionalNovo = transicao.resultado.codigo,
                dadosJson = linha.dadosJson,
                limparExecucao = transicao.limparExecucao,
            )

            if (statusAtualLocal != transicao.resultado) {
                paraAuditar += AuditoriaPendente(
                    nunotaInt = nunotaInt,
                    statusAnterior = statusAtualLocal.codigo,
                    statusNovo = transicao.resultado.codigo,
                    motivo = transicao.motivo(statusAtualLocal, novoStatus),
                )
            }
        }

        if (paraInserir.isNotEmpty()) {
            TarefasTable.batchInsert(paraInserir) { item ->
                this[TarefasTable.id] = UUID.randomUUID()
                this[TarefasTable.tenantId] = tenantId
                this[TarefasTable.nunota] = item.nunotaInt
                this[TarefasTable.tipo] = "conferencia"
                this[TarefasTable.nuconfAtual] = item.nuconfAtual
                this[TarefasTable.statusSankhya] = item.statusSankhyaRaw
                this[TarefasTable.statusOperacional] = item.statusOperacionalNovo
                this[TarefasTable.dados] = item.dadosJson
                this[TarefasTable.sankhyaAtualizadoEm] = agora
                this[TarefasTable.localAtualizadoEm] = agora
                this[TarefasTable.pendenteWriteBack] = false
            }
        }

        // Updates continuam parametrizados e individuais (Exposed não tem
        // um batchUpdate heterogêneo seguro sem SQL cru) — mas só pras
        // linhas que REALMENTE mudaram, não mais as N inteiras por ciclo.
        paraAtualizar.forEach { item ->
            TarefasTable.update({ (TarefasTable.tenantId eq tenantId) and (TarefasTable.nunota eq item.nunotaInt) }) {
                it[nuconfAtual] = item.nuconfAtual
                it[statusSankhya] = item.statusSankhyaRaw
                it[statusOperacional] = item.statusOperacionalNovo
                it[dados] = item.dadosJson
                it[sankhyaAtualizadoEm] = agora
                if (item.limparExecucao) {
                    it[operadorExecucao] = null
                    it[iniciadoEm] = null
                    it[concluidoEm] = null
                }
            }
        }

        // Efeito colateral da exclusão detectada no loop acima — limpa
        // decisões de liberação de corte obsoletas na hora, em vez de
        // re-derivar depois via histórico de auditoria quando uma sessão de
        // separação nova é criada (ver SeparacaoRepository.criarSessao).
        exclusoesDetectadas.forEach { nunota ->
            SeparacaoRepository.limparDecisoesLiberacao(tenantId, nunota)
        }

        if (paraAuditar.isNotEmpty()) {
            TarefasAuditoriaTable.batchInsert(paraAuditar) { item ->
                this[TarefasAuditoriaTable.id] = UUID.randomUUID()
                this[TarefasAuditoriaTable.tenantId] = tenantId
                this[TarefasAuditoriaTable.nunota] = item.nunotaInt
                this[TarefasAuditoriaTable.statusAnterior] = item.statusAnterior
                this[TarefasAuditoriaTable.statusNovo] = item.statusNovo
                this[TarefasAuditoriaTable.origem] = "sync_sankhya"
                this[TarefasAuditoriaTable.motivo] = item.motivo
                this[TarefasAuditoriaTable.criadoEm] = agora
            }
        }

        // Estado FINAL desta transação (inserts + updates + as que não mudaram) —
        // re-lê pra pegar também as notas que já estavam 'aguardando' de ciclos
        // anteriores (sessão obsoleta que nunca foi limpa).
        val familiaAguardando = listOf(
            StatusOperacional.AGUARDANDO.codigo,
            StatusOperacional.AGUARDANDO_LIBERACAO.codigo,
            StatusOperacional.AGUARDANDO_RECONTAGEM.codigo,
        )
        return TarefasTable
            .selectAll()
            .where {
                (TarefasTable.tenantId eq tenantId) and
                    (TarefasTable.nunota inList nunotasInt) and
                    (TarefasTable.statusOperacional inList familiaAguardando)
            }
            .map { it[TarefasTable.nunota].toLong() }
    }

    /**
     * NUNOTAs locais em status NÃO-final (fora de CONCLUIDO/CONCLUIDO_DIVERGENTE/
     * RECONTAGEM_CONCLUIDA*) — candidatas a "sumiu do Sankhya" quando não aparecem
     * num ciclo de sync (ver TarefaSyncService.detectarExclusõesFisicas). Notas
     * concluídas saem do CRITERIO_BASE por razão normal (conferência finalizada não
     * aparece mais na fila nativa), então não entram aqui.
     */
    fun listarNunotasAtivasTx(tenantId: UUID): List<Long> {
        val statusFinais = listOf(
            StatusOperacional.CONCLUIDO.codigo,
            StatusOperacional.CONCLUIDO_DIVERGENTE.codigo,
            StatusOperacional.RECONTAGEM_CONCLUIDA.codigo,
            StatusOperacional.RECONTAGEM_CONCLUIDA_DIVERGENTE.codigo,
        )
        return TarefasTable.selectAll()
            .where { (TarefasTable.tenantId eq tenantId) and (TarefasTable.statusOperacional notInList statusFinais) }
            .map { it[TarefasTable.nunota].toLong() }
    }

    /**
     * NUNOTAs locais CONCLUÍDAS com última mudança vinda do Sankhya desde [desde] — a outra metade da
     * detecção de exclusão: nota conferida e depois excluída no Sankhya (ex.: entrada lançada, conferida,
     * excluída e relançada com NUNOTA novo) nunca entra em listarNunotasAtivasTx e ficava na fila como
     * "Aguardando nota" (pedidos 70578/70727/70738/70751, NUMNOTA 8072895, 19/10/2026).
     */
    fun listarNunotasConcluidasDesdeTx(tenantId: UUID, desde: Instant): List<Long> {
        val statusFinais = listOf(
            StatusOperacional.CONCLUIDO.codigo,
            StatusOperacional.CONCLUIDO_DIVERGENTE.codigo,
            StatusOperacional.RECONTAGEM_CONCLUIDA.codigo,
            StatusOperacional.RECONTAGEM_CONCLUIDA_DIVERGENTE.codigo,
        )
        return TarefasTable.selectAll()
            .where {
                (TarefasTable.tenantId eq tenantId) and (TarefasTable.statusOperacional inList statusFinais) and
                    (TarefasTable.sankhyaAtualizadoEm greaterEq desde)
            }
            .map { it[TarefasTable.nunota].toLong() }
    }

    /**
     * Pedido conferido e depois trocado de OC no Sankhya: a conferência finalizada tira a nota do CRITERIO_BASE,
     * então o ORDEMCARGA do mirror ficava com a OC antiga e a OC nova não aparecia na fila (OC 2418 → 2429,
     * pedidos 99795/100043, 10/12/2026). Recebe o TGFCAB.ORDEMCARGA atual de cada nota e grava só o que mudou.
     * Devolve as notas corrigidas.
     */
    fun atualizarOrdemCargaTx(tenantId: UUID, ordemCargaSankhya: Map<Long, String?>): List<Long> {
        if (ordemCargaSankhya.isEmpty()) return emptyList()
        val agora = Instant.now()
        val corrigidas = mutableListOf<Long>()
        TarefasTable.selectAll()
            .where {
                (TarefasTable.tenantId eq tenantId) and
                    (TarefasTable.nunota inList ordemCargaSankhya.keys.map { it.toInt() })
            }
            .toList()
            .forEach { row ->
                val nunotaInt = row[TarefasTable.nunota]
                val novoDados = dadosComOrdemCarga(row[TarefasTable.dados], ordemCargaSankhya[nunotaInt.toLong()])
                    ?: return@forEach
                TarefasTable.update({ (TarefasTable.tenantId eq tenantId) and (TarefasTable.nunota eq nunotaInt) }) {
                    it[dados] = novoDados
                    it[localAtualizadoEm] = agora
                }
                corrigidas += nunotaInt.toLong()
            }
        return corrigidas
    }

    /** `dados` com ORDEMCARGA trocado pela OC do Sankhya, ou null se já é a mesma (sem OC no Sankhya = "0"). */
    fun dadosComOrdemCarga(dadosJson: String, ordemCargaSankhya: String?): String? {
        val dados = runCatching { Json.parseToJsonElement(dadosJson) as JsonObject }.getOrNull() ?: return null
        val local = normalizarOrdemCarga(dados["ORDEMCARGA"]?.jsonPrimitive?.contentOrNull)
        val sankhya = normalizarOrdemCarga(ordemCargaSankhya)
        if (local == sankhya) return null
        return JsonObject(dados + ("ORDEMCARGA" to JsonPrimitive(sankhya?.toString() ?: "0"))).toString()
    }

    /**
     * Remove tarefas cujo NUNOTA foi confirmado como fisicamente inexistente no
     * Sankhya (não apenas fora do CRITERIO_BASE da fila — verificado à parte por
     * quem chama, ver TarefaSyncService). Sem isto, uma nota excluída direto no
     * Sankhya (fora do fluxo normal de conferência) nunca mais reaparece na
     * consulta de sync e fica travada pra sempre no último status local — foi
     * exatamente o que aconteceu numa exclusão em massa de pedidos no Sankhya.
     *
     * Grava auditoria ANTES de apagar (histórico não depende da linha continuar
     * existindo) e limpa o que dependia da tarefa (sessão de separação viva,
     * decisões de liberação de corte) — mesmo efeito colateral já disparado pra
     * exclusão de CONFERÊNCIA em reconciliarLoteTx, agora também pra exclusão da
     * NOTA inteira.
     */
    fun removerInexistentesNoSankhyaTx(tenantId: UUID, nunotas: List<Long>) {
        if (nunotas.isEmpty()) return
        val nunotasInt = nunotas.map { it.toInt() }
        val agora = Instant.now()

        val existentes = TarefasTable.selectAll()
            .where { (TarefasTable.tenantId eq tenantId) and (TarefasTable.nunota inList nunotasInt) }
            .associateBy { it[TarefasTable.nunota] }

        val paraAuditar = existentes.values.map { row ->
            AuditoriaPendente(
                nunotaInt = row[TarefasTable.nunota],
                statusAnterior = row[TarefasTable.statusOperacional],
                statusNovo = "excluido_sankhya",
                motivo = "Sincronização Sankhya: NUNOTA não existe mais no Sankhya (nota excluída) — removida da base local",
            )
        }
        if (paraAuditar.isNotEmpty()) {
            TarefasAuditoriaTable.batchInsert(paraAuditar) { item ->
                this[TarefasAuditoriaTable.id] = UUID.randomUUID()
                this[TarefasAuditoriaTable.tenantId] = tenantId
                this[TarefasAuditoriaTable.nunota] = item.nunotaInt
                this[TarefasAuditoriaTable.statusAnterior] = item.statusAnterior
                this[TarefasAuditoriaTable.statusNovo] = item.statusNovo
                this[TarefasAuditoriaTable.origem] = "sync_sankhya"
                this[TarefasAuditoriaTable.motivo] = item.motivo
                this[TarefasAuditoriaTable.criadoEm] = agora
            }
        }

        SeparacaoRepository.cancelarSessoesAtivasPorNotas(tenantId, nunotas, minIdadeSegundos = 0)
        nunotas.forEach { nunota -> SeparacaoRepository.limparDecisoesLiberacao(tenantId, nunota) }

        TarefasTable.deleteWhere { (TarefasTable.tenantId eq tenantId) and (TarefasTable.nunota inList nunotasInt) }
    }

    fun listar(tenantId: UUID): List<TarefaApiDto> = TenantTx.run(tenantId) {
        val andamentos = SeparacaoRepository.andamentoAtivoPorNunotaTx(tenantId)
        TarefasTable.selectAll()
            .where { TarefasTable.tenantId eq tenantId }
            .orderBy(TarefasTable.sankhyaAtualizadoEm to SortOrder.DESC)
            // Pedido de entrega sem Ordem de Carga não aparece na Fila (ver entregaSemOrdemCarga).
            .filterNot { row -> entregaSemOrdemCarga(runCatching { Json.parseToJsonElement(row[TarefasTable.dados]) as JsonObject }.getOrNull()) }
            .map { row ->
                val dados = runCatching { Json.parseToJsonElement(row[TarefasTable.dados]) as JsonObject }
                    .getOrNull()
                val sankhyaAtualizadoEm = row[TarefasTable.sankhyaAtualizadoEm]
                TarefaApiDto(
                    nunota = row[TarefasTable.nunota].toLong(),
                    tipo = row[TarefasTable.tipo],
                    statusOperacional = row[TarefasTable.statusOperacional],
                    statusSankhya = row[TarefasTable.statusSankhya],
                    numeroNota = dados?.get("NUMNOTA")?.jsonPrimitive?.contentOrNull?.toLongOrNull(),
                    codigoParceiro = dados?.get("CODPARC")?.jsonPrimitive?.contentOrNull,
                    nomeParceiro = dados?.get("Parceiro.NOMEPARC")?.jsonPrimitive?.contentOrNull,
                    codigoVendedor = dados?.get("CODVEND")?.jsonPrimitive?.contentOrNull,
                    apelidoVendedor = dados?.get("Vendedor.APELIDO")?.jsonPrimitive?.contentOrNull,
                    dataMovimento = dados?.get("DTNEG")?.jsonPrimitive?.contentOrNull,
                    codigoTipoOperacao = dados?.get("CODTIPOPER")?.jsonPrimitive?.contentOrNull,
                    descricaoTipoOperacao = dados?.get("TipoOperacao.DESCROPER")?.jsonPrimitive?.contentOrNull,
                    // "1234"/"1234.0" do loadRecords → Long; NULL/vazio/0 = sem OC (mesma regra do Mapa S/ OC).
                    ordemCarga = normalizarOrdemCarga(dados?.get("ORDEMCARGA")?.jsonPrimitive?.contentOrNull),
                    turnoEntrega = dados?.get("AD_TURNOENTREGA")?.jsonPrimitive?.contentOrNull
                        ?.trim()?.takeIf { it.isNotEmpty() }
                        // normaliza "1"/"1.0" -> "1" (mesma razão do ordemCarga acima); código em letra (Negri: D/N)
                        // passa como veio — antes virava null e o card mostrava "—" (17/11/2026).
                        ?.let { (it.toLongOrNull() ?: it.toDoubleOrNull()?.toLong())?.toString() ?: it.uppercase() },
                    pesoBruto = texto(dados, "PESOBRUTO")?.toDoubleOrNull()?.takeIf { it > 0 },
                    volumesPrevistos = texto(dados, "QTDVOL")?.toDoubleOrNull()?.toInt()?.takeIf { it > 0 },
                    pedidoEm = texto(dados, "AD_DHNEG"),
                    previsaoEntrega = texto(dados, "DTPREVENT"),
                    obsSeparacao = texto(dados, "AD_OBSSEP"),
                    andamento = andamentos[row[TarefasTable.nunota].toLong()]?.let {
                        AndamentoDto(it.conferidos, it.total, it.operador, it.desde.toString())
                    },
                    express = modalidadeDe(dados).express,
                    retira = modalidadeDe(dados).retira,
                    entrega = modalidadeDe(dados).entrega,
                    segundosDesdeSync = Instant.now().epochSecond - sankhyaAtualizadoEm.epochSecond,
                    pendenteWriteBack = row[TarefasTable.pendenteWriteBack],
                    tipMov = dados?.get("TIPMOV")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
                    codigoEmpresa = dados?.get("CODEMP")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
                    nomeEmpresa = dados?.get("Empresa.NOMEFANTASIA")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
                )
            }
    }

    /** Campo do JSON do loadRecords como texto aparado; null se ausente ou vazio. */
    private fun texto(dados: JsonObject?, campo: String): String? =
        dados?.get(campo)?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    /** Conclusão local imediata — a escrita real no Sankhya é assíncrona (ver WriteBackQueue). */
    fun concluirLocal(tenantId: UUID, nunota: Long, operador: String): Boolean = TenantTx.run(tenantId) {
        val agora = Instant.now()
        val linhas = TarefasTable.update({
            (TarefasTable.tenantId eq tenantId) and (TarefasTable.nunota eq nunota.toInt())
        }) {
            it[statusOperacional] = StatusOperacional.CONCLUIDO.codigo
            it[operadorExecucao] = operador
            it[concluidoEm] = agora
            it[localAtualizadoEm] = agora
            it[pendenteWriteBack] = true
        }
        linhas > 0
    }

    /**
     * Conclusão local depois de um write-back SÍNCRONO já confirmado (ex.:
     * SeparacaoService.finalizar, que já chamou ConferenciaSP.cortar de
     * verdade) — diferente de [concluirLocal], não marca
     * `pendente_write_back` (não há nada pendente, já aconteceu).
     *
     * Necessário porque uma nota com TGFCON2.STATUS='F' sai do critério de
     * busca do TarefaSyncService (mesmo critério da fila nativa do Sankhya:
     * conferência finalizada não aparece mais) — sem isto, este mirror local
     * ficaria travado em 'andamento' pra sempre, já que o próximo ciclo de
     * sync nunca mais devolve essa nota pra reconciliar.
     */
    fun concluirLocalSemWriteBack(tenantId: UUID, nunota: Long): Boolean = TenantTx.run(tenantId) {
        val agora = Instant.now()
        val linhas = TarefasTable.update({
            (TarefasTable.tenantId eq tenantId) and (TarefasTable.nunota eq nunota.toInt())
        }) {
            it[statusOperacional] = StatusOperacional.CONCLUIDO.codigo
            it[concluidoEm] = agora
            it[localAtualizadoEm] = agora
        }
        linhas > 0
    }

    /** Sankhya já está em recontagem (R) mas o mirror local ficou em aguardando_corte — alinha sem esperar o sync. */
    fun marcarAguardandoRecontagemLocal(tenantId: UUID, nunota: Long): Boolean = TenantTx.run(tenantId) {
        TarefasTable.update({
            (TarefasTable.tenantId eq tenantId) and (TarefasTable.nunota eq nunota.toInt()) and
                (TarefasTable.statusOperacional eq StatusOperacional.AGUARDANDO_CORTE.codigo)
        }) {
            it[statusOperacional] = StatusOperacional.AGUARDANDO_RECONTAGEM.codigo
            it[statusSankhya] = "R"
            it[operadorExecucao] = null
            it[iniciadoEm] = null
            it[concluidoEm] = null
            it[localAtualizadoEm] = Instant.now()
        } > 0
    }

    fun marcarWriteBackConfirmado(tenantId: UUID, nunota: Long) = TenantTx.run(tenantId) {
        TarefasTable.update({ (TarefasTable.tenantId eq tenantId) and (TarefasTable.nunota eq nunota.toInt()) }) {
            it[pendenteWriteBack] = false
            it[localAtualizadoEm] = Instant.now()
        }
    }

    /** Pra retomar write-backs que ficaram pendentes de um restart do processo. */
    fun listarPendentesWriteBack(tenantId: UUID): List<Long> = TenantTx.run(tenantId) {
        TarefasTable.selectAll()
            .where { (TarefasTable.tenantId eq tenantId) and (TarefasTable.pendenteWriteBack eq true) }
            .map { it[TarefasTable.nunota].toLong() }
    }

    /**
     * NUCCO já sincronizado (ver TarefaSyncService.FIELDS) — evita a chamada
     * própria ao Sankhya que SeparacaoService.iniciar fazia só pra descobrir
     * isto (CabecalhoNota, ao vivo, toda vez). Uma tarefa só existe aqui
     * depois de já ter passado pelo CRITERIO_BASE da Fila de Tarefas, então
     * o NUCCO sempre deveria estar presente — null só em caso de corrida rara
     * (nota concluída/removida entre o clique e a leitura).
     */
    fun buscarNuccoLocal(tenantId: UUID, nunota: Long): Int? = TenantTx.run(tenantId) {
        TarefasTable.selectAll()
            .where { (TarefasTable.tenantId eq tenantId) and (TarefasTable.nunota eq nunota.toInt()) }
            .singleOrNull()
            ?.let { row ->
                val dados = runCatching { Json.parseToJsonElement(row[TarefasTable.dados]) as JsonObject }.getOrNull()
                dados?.get("TipoOperacao.NUCCO")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            }
    }

    private fun campoDosDados(tenantId: UUID, nunota: Long, campo: String): String? = TenantTx.run(tenantId) {
        TarefasTable.selectAll()
            .where { (TarefasTable.tenantId eq tenantId) and (TarefasTable.nunota eq nunota.toInt()) }
            .singleOrNull()
            ?.let { row ->
                val dados = runCatching { Json.parseToJsonElement(row[TarefasTable.dados]) as JsonObject }.getOrNull()
                dados?.get(campo)?.jsonPrimitive?.contentOrNull
            }
    }

    /** CODTIPOPER (TOP) de cada nota, do mirror local — nota fora do mirror ou sem TOP não entra no mapa. */
    fun codTipOperPorNunota(tenantId: UUID, nunotas: Collection<Long>): Map<Long, Int> = TenantTx.run(tenantId) {
        val ints = nunotas.mapNotNull { n -> n.takeIf { it in 0..Int.MAX_VALUE }?.toInt() }
        if (ints.isEmpty()) return@run emptyMap()
        TarefasTable.selectAll()
            .where { (TarefasTable.tenantId eq tenantId) and (TarefasTable.nunota inList ints) }
            .mapNotNull { row ->
                val dados = runCatching { Json.parseToJsonElement(row[TarefasTable.dados]) as JsonObject }.getOrNull()
                val top = dados?.get("CODTIPOPER")?.jsonPrimitive?.contentOrNull?.trim()
                    ?.let { it.toIntOrNull() ?: it.toDoubleOrNull()?.toInt() } ?: return@mapNotNull null
                row[TarefasTable.nunota].toLong() to top
            }
            .toMap()
    }

    /** TIPMOV da nota (já sincronizado, ver TarefaSyncService.FIELDS) — 'V' venda, 'C' compra, etc. Usado pra listar TOPs de faturamento. */
    fun buscarTipMovLocal(tenantId: UUID, nunota: Long): String? = campoDosDados(tenantId, nunota, "TIPMOV")

    /** TGFCAB.NUMNOTA e Parceiro.NOMEPARC do espelho local — pra telas de pendência. */
    fun buscarNumNotaLocal(tenantId: UUID, nunota: Long): Long? =
        campoDosDados(tenantId, nunota, "NUMNOTA")?.trim()?.substringBefore('.')?.toLongOrNull()

    fun buscarNomeParceiroLocal(tenantId: UUID, nunota: Long): String? =
        campoDosDados(tenantId, nunota, "Parceiro.NOMEPARC")?.trim()?.takeIf { it.isNotEmpty() }

    /** TGFCAB.NUCONFATUAL do espelho local ("9289" / "9289.0"). */
    fun buscarNuconfAtualLocal(tenantId: UUID, nunota: Long): Int? =
        campoDosDados(tenantId, nunota, "NUCONFATUAL")?.trim()?.substringBefore('.')?.toIntOrNull()

    /** Das [nunotas], as que têm TIPMOV = [tipMov] no espelho local — uma consulta só. */
    fun nunotasComTipMov(tenantId: UUID, nunotas: Collection<Long>, tipMov: String): Set<Long> {
        val ints = nunotas.mapNotNull { n -> n.takeIf { it in 0..Int.MAX_VALUE }?.toInt() }.distinct()
        if (ints.isEmpty()) return emptySet()
        return TenantTx.run(tenantId) {
            TarefasTable.selectAll()
                .where { (TarefasTable.tenantId eq tenantId) and (TarefasTable.nunota inList ints) }
                .mapNotNull { row ->
                    val dados = runCatching { Json.parseToJsonElement(row[TarefasTable.dados]) as JsonObject }.getOrNull()
                    row[TarefasTable.nunota].toLong().takeIf { dados?.get("TIPMOV")?.jsonPrimitive?.contentOrNull?.trim() == tipMov }
                }
                .toSet()
        }
    }

    /** CODPARC da nota (já sincronizado) — usado pra montar os dados da etiqueta de volume. */
    fun buscarCodParcLocal(tenantId: UUID, nunota: Long): Int? =
        campoDosDados(tenantId, nunota, "CODPARC")?.toIntOrNull()

    /**
     * Regra ÚNICA de "a nota tem Ordem de Carga": TGFCAB.ORDEMCARGA vem como "46" ou "46.0" do
     * loadRecords; NULL, vazio ou 0 = sem OC (null aqui). Usada também pelo Mapa de Separação
     * S/ Ordem de Carga, pra não haver duas definições de "sem vínculo".
     */
    /**
     * Regra da Negri (30/09/2026): pedido de ENTREGA (TGFCAB.AD_ENTREGA = 'S') só fica disponível
     * (Fila de Conferência, conferência, Mapa de Separação, TV) quando tem Ordem de Carga vinculada.
     * Não muda estado nenhum — só esconde/bloqueia enquanto não houver OC.
     */
    fun entregaSemOrdemCarga(dados: JsonObject?): Boolean {
        fun campo(nome: String) = dados?.get(nome)?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        return campo("AD_ENTREGA")?.uppercase() == "S" && normalizarOrdemCarga(campo("ORDEMCARGA")) == null
    }

    /** Mesma regra, por NUNOTA (mirror local) — nota fora do mirror = não bloqueia. */
    fun entregaSemOrdemCarga(tenantId: UUID, nunota: Long): Boolean = TenantTx.run(tenantId) {
        TarefasTable.selectAll()
            .where { (TarefasTable.tenantId eq tenantId) and (TarefasTable.nunota eq nunota.toInt()) }
            .singleOrNull()
            ?.let { row -> entregaSemOrdemCarga(runCatching { Json.parseToJsonElement(row[TarefasTable.dados]) as JsonObject }.getOrNull()) }
            ?: false
    }

    fun normalizarOrdemCarga(bruto: String?): Long? =
        bruto?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { it.toLongOrNull() ?: it.toDoubleOrNull()?.toLong() }
            ?.takeIf { it > 0 }

    /** TGFCAB.ORDEMCARGA da nota (mirror local) — ver [normalizarOrdemCarga]. */
    fun buscarOrdemCargaLocal(tenantId: UUID, nunota: Long): Long? =
        normalizarOrdemCarga(campoDosDados(tenantId, nunota, "ORDEMCARGA"))

    data class PedidoSemOrdemCarga(
        val nunota: Long,
        val numNota: Long?,
        val codParc: Int?,
        val nomeParceiro: String?,
        val dataMovimento: String?,
        val statusOperacional: String,
    )

    /**
     * Notas do mirror local (mesmo universo da Fila de Tarefas / barra de progresso das OCs — só nota
     * que passou pelo critério de conferência) SEM Ordem de Carga, pelo [normalizarOrdemCarga].
     */
    fun listarSemOrdemCarga(tenantId: UUID): List<PedidoSemOrdemCarga> = TenantTx.run(tenantId) {
        TarefasTable.selectAll()
            .where { TarefasTable.tenantId eq tenantId }
            .orderBy(TarefasTable.nunota to SortOrder.DESC)
            .mapNotNull { row ->
                val dados = runCatching { Json.parseToJsonElement(row[TarefasTable.dados]) as JsonObject }.getOrNull()
                fun campo(nome: String) = dados?.get(nome)?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                if (normalizarOrdemCarga(campo("ORDEMCARGA")) != null) return@mapNotNull null
                if (!ehSaida(dados)) return@mapNotNull null
                // Pedido de entrega só entra no Mapa quando tiver OC (e aí vai pelo mapa da OC).
                if (entregaSemOrdemCarga(dados)) return@mapNotNull null
                PedidoSemOrdemCarga(
                    nunota = row[TarefasTable.nunota].toLong(),
                    numNota = campo("NUMNOTA")?.let { it.toLongOrNull() ?: it.toDoubleOrNull()?.toLong() },
                    codParc = campo("CODPARC")?.let { it.toIntOrNull() ?: it.toDoubleOrNull()?.toInt() },
                    nomeParceiro = campo("Parceiro.NOMEPARC"),
                    dataMovimento = campo("DTNEG"),
                    statusOperacional = row[TarefasTable.statusOperacional],
                )
            }
    }

    /**
     * (ORDEMCARGA, status_operacional) de toda tarefa local vinculada às Ordens de Carga
     * pedidas — usado pra montar o progresso de conferência por OC (Mapa de Separação).
     *
     * Fonte é o MIRROR LOCAL (app.tarefas), não uma consulta crua ao Sankhya por NUNOTA da
     * OC: nem toda nota vinculada a uma OC precisa de conferência (depende da config do
     * TipoOperacao — CRITERIO_BASE em TarefaSyncService) — contar essas como "pendente" pra
     * sempre inflava o total e a barra nunca fechava 100% mesmo com tudo que realmente
     * precisava conferência já concluído (bug real confirmado: OC 42 e 46). O mirror local só
     * tem nota que JÁ passou pelo critério — é o denominador certo.
     */
    /**
     * Quais dessas NUNOTAs passaram pelo critério de conferência, ou seja, estão no
     * mirror local (app.tarefas). Usado pelo Mapa de Separação pra ignorar nota da OC
     * que nunca vai ser conferida — mesmo universo de [statusPorOrdemCarga].
     */
    /** Nota de SAÍDA (TIPMOV 'V' venda / 'P' pedido) — só elas entram no Mapa de Separação (compra/entrada não). */
    fun ehSaida(dados: JsonObject?): Boolean =
        dados?.get("TIPMOV")?.jsonPrimitive?.contentOrNull?.trim()?.uppercase() in TIPMOV_SAIDA

    val TIPMOV_SAIDA = setOf("V", "P")

    /** AD_EXPRESS / AD_RETIRA / AD_ENTREGA do cabeçalho (dados da tarefa) — só 'S' liga. */
    fun modalidadeDe(dados: JsonObject?): ModalidadePedido {
        fun sim(campo: String) = dados?.get(campo)?.jsonPrimitive?.contentOrNull?.trim()?.uppercase() == "S"
        return ModalidadePedido(express = sim("AD_EXPRESS"), retira = sim("AD_RETIRA"), entrega = sim("AD_ENTREGA"))
    }

    /** Modalidade por NUNOTA (mirror local) — nota fora do mirror não entra no mapa. */
    fun modalidadePorNunota(tenantId: UUID, nunotas: Collection<Long>): Map<Long, ModalidadePedido> = TenantTx.run(tenantId) {
        val ints = nunotas.mapNotNull { n -> n.takeIf { it in 0..Int.MAX_VALUE }?.toInt() }
        if (ints.isEmpty()) return@run emptyMap()
        TarefasTable.selectAll()
            .where { (TarefasTable.tenantId eq tenantId) and (TarefasTable.nunota inList ints) }
            .associate { row ->
                val dados = runCatching { Json.parseToJsonElement(row[TarefasTable.dados]) as JsonObject }.getOrNull()
                row[TarefasTable.nunota].toLong() to modalidadeDe(dados)
            }
    }

    /** Modalidade de cada nota das OCs (mirror local) — pra somar os pins no card da OC do Mapa. */
    fun modalidadePorOrdemCarga(tenantId: UUID, ordensCarga: Set<Long>): Map<Long, List<ModalidadePedido>> = TenantTx.run(tenantId) {
        if (ordensCarga.isEmpty()) return@run emptyMap()
        TarefasTable.selectAll()
            .where { TarefasTable.tenantId eq tenantId }
            .mapNotNull { row ->
                val dados = runCatching { Json.parseToJsonElement(row[TarefasTable.dados]) as JsonObject }.getOrNull()
                if (!ehSaida(dados)) return@mapNotNull null
                val oc = normalizarOrdemCarga(dados?.get("ORDEMCARGA")?.jsonPrimitive?.contentOrNull) ?: return@mapNotNull null
                if (oc !in ordensCarga) return@mapNotNull null
                oc to modalidadeDe(dados)
            }
            .groupBy({ it.first }, { it.second })
    }

    /** Pedido de saída de uma OC no mirror local — peso e identificação pro painel do Mapa de Separação. */
    data class PedidoDaOc(
        val nunota: Long,
        val numNota: Long?,
        val nomeParceiro: String?,
        val pesoKg: Double,
        val statusOperacional: String,
    )

    /** TGFCAB.PESOBRUTO (KG) do mirror — mesmo cálculo da TV. Aceita "1543.22" e "1.543,22". */
    fun pesoBrutoKg(dados: JsonObject?): Double =
        dados?.get("PESOBRUTO")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { bruto ->
            bruto.toDoubleOrNull() ?: bruto.replace(".", "").replace(',', '.').toDoubleOrNull()
        } ?: 0.0

    /** Pedidos de saída de cada OC (mirror local, todos os status) — mesmo universo do mapa da OC. */
    fun pedidosPorOrdemCarga(tenantId: UUID, ordensCarga: Set<Long>): Map<Long, List<PedidoDaOc>> = TenantTx.run(tenantId) {
        if (ordensCarga.isEmpty()) return@run emptyMap()
        TarefasTable.selectAll()
            .where { TarefasTable.tenantId eq tenantId }
            .mapNotNull { row ->
                val dados = runCatching { Json.parseToJsonElement(row[TarefasTable.dados]) as JsonObject }.getOrNull()
                if (!ehSaida(dados)) return@mapNotNull null
                val oc = normalizarOrdemCarga(dados?.get("ORDEMCARGA")?.jsonPrimitive?.contentOrNull) ?: return@mapNotNull null
                if (oc !in ordensCarga) return@mapNotNull null
                fun campo(nome: String) = dados?.get(nome)?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                oc to PedidoDaOc(
                    nunota = row[TarefasTable.nunota].toLong(),
                    numNota = campo("NUMNOTA")?.let { it.toLongOrNull() ?: it.toDoubleOrNull()?.toLong() },
                    nomeParceiro = campo("Parceiro.NOMEPARC"),
                    pesoKg = pesoBrutoKg(dados),
                    statusOperacional = row[TarefasTable.statusOperacional],
                )
            }
            .groupBy({ it.first }, { it.second })
    }

    /** Peso bruto (KG) por NUNOTA — painel S/ Ordem de Carga do Mapa. */
    fun pesoPorNunota(tenantId: UUID, nunotas: Collection<Long>): Map<Long, Double> = TenantTx.run(tenantId) {
        val ints = nunotas.mapNotNull { n -> n.takeIf { it in 0..Int.MAX_VALUE }?.toInt() }
        if (ints.isEmpty()) return@run emptyMap()
        TarefasTable.selectAll()
            .where { (TarefasTable.tenantId eq tenantId) and (TarefasTable.nunota inList ints) }
            .associate { row ->
                row[TarefasTable.nunota].toLong() to pesoBrutoKg(runCatching { Json.parseToJsonElement(row[TarefasTable.dados]) as JsonObject }.getOrNull())
            }
    }

    fun nunotasComConferencia(tenantId: UUID, nunotas: Collection<Long>): Set<Long> = TenantTx.run(tenantId) {
        val ints = nunotas.mapNotNull { n -> n.takeIf { it in 0..Int.MAX_VALUE }?.toInt() }
        if (ints.isEmpty()) return@run emptySet()
        TarefasTable.selectAll()
            .where { (TarefasTable.tenantId eq tenantId) and (TarefasTable.nunota inList ints) }
            .map { it[TarefasTable.nunota].toLong() }
            .toSet()
    }

    /**
     * Ordens de Carga com alguma nota no mirror local (fila de conferência) cujo status NÃO está em
     * [statusIgnorados] (ex.: conferência concluída) — [normalizarOrdemCarga].
     */
    fun ordensCargaNaFila(tenantId: UUID, statusIgnorados: Set<String>): Set<Long> = TenantTx.run(tenantId) {
        TarefasTable.selectAll()
            .where { TarefasTable.tenantId eq tenantId }
            .mapNotNull { row ->
                if (row[TarefasTable.statusOperacional] in statusIgnorados) return@mapNotNull null
                val dados = runCatching { Json.parseToJsonElement(row[TarefasTable.dados]) as JsonObject }.getOrNull()
                if (!ehSaida(dados)) return@mapNotNull null
                normalizarOrdemCarga(dados?.get("ORDEMCARGA")?.jsonPrimitive?.contentOrNull)
            }
            .toSet()
    }

    fun statusPorOrdemCarga(tenantId: UUID, ordensCarga: Set<Long>): List<Pair<Long, String>> = TenantTx.run(tenantId) {
        if (ordensCarga.isEmpty()) return@run emptyList()
        TarefasTable.selectAll()
            .where { TarefasTable.tenantId eq tenantId }
            .mapNotNull { row ->
                val dados = runCatching { Json.parseToJsonElement(row[TarefasTable.dados]) as JsonObject }.getOrNull()
                if (!ehSaida(dados)) return@mapNotNull null
                // vem como "46" ou "46.0" do loadRecords — mesma normalização de TarefasRepository.listar (ordemCarga).
                val ordemCarga = dados?.get("ORDEMCARGA")?.jsonPrimitive?.contentOrNull
                    ?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { it.toLongOrNull() ?: it.toDoubleOrNull()?.toLong() }
                    ?: return@mapNotNull null
                if (ordemCarga !in ordensCarga) return@mapNotNull null
                ordemCarga to row[TarefasTable.statusOperacional]
            }
    }
}
