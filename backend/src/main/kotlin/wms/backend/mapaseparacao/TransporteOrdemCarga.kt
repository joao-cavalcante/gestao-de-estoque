package wms.backend.mapaseparacao

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import wms.backend.erp.LoadRecordsRequest
import wms.backend.erp.SankhyaLoadRecordsClient
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Motorista e veículo da Ordem de Carga (TGFORD.CODPARCMOTORISTA → Parceiro, TGFORD.CODVEICULO →
 * Veiculo) pros cards da fila, cabeçalho da conferência e etiqueta de volume. Mesmas entidades do
 * Mapa de Separação. Cache em memória por OC ([TTL]): a fila (GET /api/tarefas) é só leitura local,
 * então ela usa [doCache] — devolve o que já tem e busca o resto em segundo plano (aparece no
 * próximo poll). A etiqueta usa [buscar], que espera a consulta. Falha no Sankhya nunca derruba quem
 * chama — fica sem motorista/veículo.
 *
 * Por empresa (21/12/2026): a OC é TGFORD (CODEMP + ORDEMCARGA) e o número repete entre empresas (Matriz 68–2846 ×
 * Filial 1–70). O cache guarda cada empresa do número; quem sabe a empresa pede por [ChaveOc]. Sem a empresa
 * (codemp null, telas ainda não migradas) vale a regra antiga: motorista da primeira que tiver, aberta se alguma estiver.
 */
object TransporteOrdemCarga {
    /** [situacao] = TGFORD.SITUACAO ('A' aberta, 'F' fechada) — a fila esconde a OC fechada. */
    data class Transporte(val motorista: String?, val placa: String?, val veiculo: String?, val situacao: String? = null)

    /** OC de uma empresa; [codemp] null = qualquer empresa com o número (regra antiga). */
    data class ChaveOc(val codemp: Int?, val oc: Long)

    private val TTL: Duration = Duration.ofMinutes(10)
    private val escopo = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** (tenant, OC) → (lido em, transporte por empresa). */
    private val cache = ConcurrentHashMap<Pair<UUID, Long>, Pair<Instant, Map<Int, Transporte>>>()
    private val emVoo = ConcurrentHashMap.newKeySet<Pair<UUID, Long>>()

    /**
     * TGFORD.SITUACAO relida a cada ciclo de sync (~60s) — o cache de motorista/veículo vale 10 min, curto
     * demais pra "aberta/fechada": OC reaberta no Sankhya sumia da fila até o cache vencer (OC 317, 08/10/2026).
     * (tenant, OC) → situação por empresa.
     */
    private val situacoes = ConcurrentHashMap<Pair<UUID, Long>, Map<Int, String>>()

    /** Transporte da OC na empresa (ou, sem empresa, a regra antiga) a partir do que o Sankhya tem por empresa. */
    fun escolher(porEmpresa: Map<Int, Transporte>, situacaoPorEmpresa: Map<Int, String>, codemp: Int?): Transporte? {
        if (codemp != null) {
            val t = porEmpresa[codemp]
            val sit = situacaoPorEmpresa[codemp]
            return when {
                t != null -> if (sit != null) t.copy(situacao = sit) else t
                sit != null -> Transporte(motorista = null, placa = null, veiculo = null, situacao = sit)
                else -> null
            }
        }
        val t = porEmpresa.entries.sortedBy { it.key }.map { it.value }
            .let { ts -> ts.firstOrNull { it.motorista != null || it.placa != null } ?: ts.firstOrNull() }
        val sit = (situacaoPorEmpresa.values.takeIf { it.isNotEmpty() } ?: porEmpresa.values.mapNotNull { it.situacao })
            .minOrNull()
        return when {
            t != null -> if (sit != null) t.copy(situacao = sit) else t
            sit != null -> Transporte(motorista = null, placa = null, veiculo = null, situacao = sit)
            else -> null
        }
    }

    /** Relê a situação (A/F) das [ocs] numa consulta só. Chamado pelo ciclo de sync de fundo. */
    suspend fun atualizarSituacoes(tenantSlug: String, tenantId: UUID, ocs: Collection<Long>) {
        val distintas = ocs.distinct()
        if (distintas.isEmpty()) return
        for (lote in distintas.chunked(500)) {
            wms.backend.erp.SankhyaDbExplorerClient.executarQuery(
                tenantSlug,
                "SELECT ORDEMCARGA, CODEMP, NVL(SITUACAO, 'A') AS SITUACAO FROM TGFORD WHERE ORDEMCARGA IN (${lote.joinToString()})",
            ).mapNotNull { r ->
                val oc = r["ORDEMCARGA"]?.toBigDecimalOrNull()?.toLong() ?: return@mapNotNull null
                val codemp = r["CODEMP"]?.toBigDecimalOrNull()?.toInt() ?: return@mapNotNull null
                val sit = r["SITUACAO"]?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                Triple(oc, codemp, sit)
            }.groupBy { it.first }.forEach { (oc, linhas) ->
                situacoes[tenantId to oc] = linhas.associate { it.second to it.third }
            }
        }
    }

    private val FIELDS_ORDEM = listOf("ORDEMCARGA", "CODEMP", "CODVEICULO", "CODPARCMOTORISTA", "SITUACAO")
    private val FIELDS_VEICULO = listOf("CODVEICULO", "MARCAMODELO", "PLACA")
    private val FIELDS_PARCEIRO = listOf("CODPARC", "NOMEPARC")

    private fun fresco(tenantId: UUID, oc: Long): Map<Int, Transporte>? =
        cache[tenantId to oc]?.takeIf { it.first.isAfter(Instant.now().minus(TTL)) }?.second

    /** Sem empresa (regra antiga, por número) — telas que ainda não mandam a empresa da OC. */
    fun doCache(tenantSlug: String, tenantId: UUID, ocs: Collection<Long>): Map<Long, Transporte> =
        doCachePorEmpresa(tenantSlug, tenantId, ocs.distinct().map { ChaveOc(null, it) }).mapKeys { it.key.oc }

    /** Só o que está em cache; o que faltar é buscado em segundo plano (sem esperar). */
    fun doCachePorEmpresa(tenantSlug: String, tenantId: UUID, chaves: Collection<ChaveOc>): Map<ChaveOc, Transporte> {
        val distintas = chaves.map { it.oc }.distinct()
        val faltando = distintas.filter { fresco(tenantId, it) == null }.filter { emVoo.add(tenantId to it) }
        if (faltando.isNotEmpty()) {
            escopo.launch {
                try {
                    carregar(tenantSlug, tenantId, faltando)
                } catch (e: Exception) {
                    println("AVISO: falha ao buscar motorista/veículo das OCs $faltando (tenant $tenantSlug): ${e.message}")
                } finally {
                    faltando.forEach { emVoo.remove(tenantId to it) }
                }
            }
        }
        // Valor vencido ainda serve enquanto o novo não chega (motorista raramente muda). A situação
        // (aberta/fechada) vem do ciclo de sync quando já lida — é mais recente que o cache de 10 min.
        return chaves.distinct().mapNotNull { chave ->
            escolher(cache[tenantId to chave.oc]?.second.orEmpty(), situacoes[tenantId to chave.oc].orEmpty(), chave.codemp)
                ?.let { chave to it }
        }.toMap()
    }

    /** Grava a situação já sabida (ex.: o WMS acabou de fechar a OC) — a fila reflete na hora, sem esperar o sync. */
    fun marcarSituacao(tenantId: UUID, oc: Long, codemp: Int, situacao: String) {
        situacoes.compute(tenantId to oc) { _, atual -> atual.orEmpty() + (codemp to situacao) }
        cache[tenantId to oc]?.let { (em, porEmpresa) ->
            porEmpresa[codemp]?.let { t -> cache[tenantId to oc] = em to (porEmpresa + (codemp to t.copy(situacao = situacao))) }
        }
    }

    /** Esquece a OC (ex.: acabou de ser fechada) — o próximo poll da fila busca de novo. */
    fun invalidar(tenantId: UUID, oc: Long) {
        cache.remove(tenantId to oc)
        situacoes.remove(tenantId to oc)
    }

    /** Espera a consulta (etiqueta). [codemp] null = regra antiga. Null se a OC não existe ou o Sankhya falhou. */
    suspend fun buscar(tenantSlug: String, tenantId: UUID, oc: Long, codemp: Int? = null): Transporte? {
        val porEmpresa = fresco(tenantId, oc)
            ?: runCatching { carregar(tenantSlug, tenantId, listOf(oc))[oc] }
                .onFailure { println("AVISO: falha ao buscar motorista/veículo da OC $oc (tenant $tenantSlug): ${it.message}") }
                .getOrNull()
            ?: cache[tenantId to oc]?.second
            ?: return null
        return escolher(porEmpresa, emptyMap(), codemp)
    }

    /** Oracle aceita no máximo 1000 itens num IN (ORA-01795) — a fila com muitas OCs passava disso e falhava todo poll. */
    private const val LOTE_IN = 500

    private suspend fun carregar(tenantSlug: String, tenantId: UUID, ocs: List<Long>): Map<Long, Map<Int, Transporte>> =
        ocs.distinct().chunked(LOTE_IN).fold(emptyMap()) { acc, lote -> acc + carregarLote(tenantSlug, tenantId, lote) }

    private suspend fun carregarLote(tenantSlug: String, tenantId: UUID, ocs: List<Long>): Map<Long, Map<Int, Transporte>> {
        if (ocs.isEmpty()) return emptyMap()
        val ordens = SankhyaLoadRecordsClient.parseRows(
            SankhyaLoadRecordsClient.loadRecords(
                tenantSlug,
                LoadRecordsRequest(entityName = "OrdemCarga", fields = FIELDS_ORDEM, criteriaExpression = "ORDEMCARGA IN (${ocs.joinToString(",")})"),
            ),
            FIELDS_ORDEM,
        )
        // OC repete por empresa (chave ORDEMCARGA+CODEMP): guarda cada empresa.
        val codVeiculos = ordens.mapNotNull { it["CODVEICULO"]?.toIntOrNull() }.distinct()
        val codMotoristas = ordens.mapNotNull { it["CODPARCMOTORISTA"]?.toIntOrNull() }.distinct()

        val veiculos = if (codVeiculos.isEmpty()) emptyMap() else SankhyaLoadRecordsClient.parseRows(
            SankhyaLoadRecordsClient.loadRecords(
                tenantSlug,
                LoadRecordsRequest(entityName = "Veiculo", fields = FIELDS_VEICULO, criteriaExpression = "CODVEICULO IN (${codVeiculos.joinToString(",")})"),
            ),
            FIELDS_VEICULO,
        ).mapNotNull { r -> r["CODVEICULO"]?.toIntOrNull()?.let { it to r } }.toMap()
        val motoristas = if (codMotoristas.isEmpty()) emptyMap() else SankhyaLoadRecordsClient.parseRows(
            SankhyaLoadRecordsClient.loadRecords(
                tenantSlug,
                LoadRecordsRequest(entityName = "Parceiro", fields = FIELDS_PARCEIRO, criteriaExpression = "CODPARC IN (${codMotoristas.joinToString(",")})"),
            ),
            FIELDS_PARCEIRO,
        ).mapNotNull { r -> r["CODPARC"]?.toIntOrNull()?.let { cp -> r["NOMEPARC"]?.trim()?.takeIf { it.isNotEmpty() }?.let { cp to it } } }.toMap()

        val agora = Instant.now()
        val porOc = ordens.groupBy { it["ORDEMCARGA"]?.toLongOrNull() }
        val resultado = ocs.associateWith { oc ->
            porOc[oc].orEmpty().mapNotNull { ordem ->
                val codemp = ordem["CODEMP"]?.toIntOrNull() ?: return@mapNotNull null
                val veiculo = ordem["CODVEICULO"]?.toIntOrNull()?.let { veiculos[it] }
                codemp to Transporte(
                    motorista = ordem["CODPARCMOTORISTA"]?.toIntOrNull()?.let { motoristas[it] },
                    placa = veiculo?.get("PLACA")?.trim()?.takeIf { it.isNotEmpty() },
                    veiculo = veiculo?.get("MARCAMODELO")?.trim()?.takeIf { it.isNotEmpty() },
                    situacao = ordem["SITUACAO"]?.trim()?.takeIf { it.isNotEmpty() },
                )
            }.toMap()
        }
        resultado.forEach { (oc, t) -> cache[tenantId to oc] = agora to t }
        return resultado
    }
}
