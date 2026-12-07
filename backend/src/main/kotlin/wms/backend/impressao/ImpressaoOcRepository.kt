package wms.backend.impressao

import kotlinx.serialization.Serializable
import org.jetbrains.exposed.sql.Op
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SqlExpressionBuilder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inList
import org.jetbrains.exposed.sql.SqlExpressionBuilder.isNull
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.or
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.javatime.timestamp
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.update
import wms.backend.tenancy.TenantTx
import java.time.Instant
import java.util.UUID

object ImpressaoOcTable : Table("app.impressao_oc") {
    val id = uuid("id")
    val tenantId = uuid("tenant_id")
    val ordemCarga = long("ordem_carga")
    val status = text("status")
    val motivo = text("motivo")
    val notas = integer("notas")
    val pdf = binary("pdf").nullable()
    val erro = text("erro").nullable()
    val tentativas = integer("tentativas")
    val agente = text("agente").nullable()
    val solicitadoPor = text("solicitado_por").nullable()
    val nunotas = text("nunotas").nullable()
    /** TGFORD.CODEMP da OC (V92); null = job antigo ou OC em mais de uma empresa. */
    val codemp = integer("codemp").nullable()
    val criadoEm = timestamp("criado_em")
    val atualizadoEm = timestamp("atualizado_em")
    val entregueEm = timestamp("entregue_em").nullable()
    val impressoEm = timestamp("impresso_em").nullable()
    override val primaryKey = PrimaryKey(id)
}

object StatusImpressao {
    const val AGUARDANDO_SEFAZ = "aguardando_sefaz"
    const val PRONTO = "pronto"
    const val IMPRIMINDO = "imprimindo"
    const val IMPRESSO = "impresso"
    const val ERRO = "erro"
}

@Serializable
data class ImpressaoOcDto(
    val id: String,
    val ordemCarga: Long,
    val status: String,
    val motivo: String,
    val notas: Int,
    val erro: String? = null,
    val agente: String? = null,
    val solicitadoPor: String? = null,
    val criadoEm: String,
    val impressoEm: String? = null,
    val atualizadoEm: String? = null,
    /** NUNOTAs que o job imprime (só o DANFE delas); null = OC inteira com romaneio. */
    val nunotas: String? = null,
    /** Empresa da OC; null = job antigo ou OC em mais de uma empresa (qualquer agente imprime). */
    val codemp: Int? = null,
)

/** Regras puras da fila de impressão por empresa (testadas em ImpressaoOcRegrasTest). */
object ImpressaoOcRegras {
    /**
     * O agente logado com [permitidas] (null = sem restrição) pode imprimir o job da empresa [codemp]?
     * Job sem empresa (antigo ou OC em mais de uma empresa) sai em qualquer agente.
     */
    fun agentePodePegar(permitidas: Set<Int>?, codemp: Int?): Boolean =
        permitidas == null || codemp == null || codemp in permitidas

    /** Empresa do job a partir das empresas da OC na TGFORD: só quando é uma só. */
    fun codempDaOc(empresas: Collection<Int>): Int? = empresas.distinct().singleOrNull()

    /** Mesmo job em andamento? Mesma OC (já filtrada), mesmas notas e mesma empresa (null casa com qualquer uma). */
    fun mesmoJob(chaveNotas: String?, notasDoJob: String?, codemp: Int?, codempDoJob: Int?): Boolean =
        notasDoJob?.split(',')?.sorted()?.joinToString(",") == chaveNotas &&
            (codemp == null || codempDoJob == null || codemp == codempDoJob)
}

object ImpressaoOcRepository {
    /** Devolve o pedido de reentrega se o agente não confirmar a impressão nesse tempo. */
    private const val LIMITE_IMPRIMINDO_SEG = 5 * 60L

    /**
     * Cria o pedido de impressão — a não ser que já exista um igual (mesma OC e mesmas notas) ainda em andamento
     * (aguardando SEFAZ / na fila / imprimindo): aí devolve esse. Evita imprimir de novo por clique repetido ou por
     * reimpressão pedida enquanto o Fechar OC ainda imprime (21/10/2026: OC 709 saiu 4 vezes).
     */
    fun enfileirar(
        tenantId: UUID, oc: Long, motivo: String, solicitadoPor: String?, nunotas: Collection<Long>? = null, codemp: Int? = null,
    ): UUID = TenantTx.run(tenantId) {
        // Serializa por OC: dois cliques simultâneos não criam dois jobs.
        exec("SELECT pg_advisory_xact_lock(hashtext('impressao_oc:$tenantId:$oc'))")
        val chaveNotas = nunotas?.takeIf { it.isNotEmpty() }?.sorted()?.joinToString(",")
        val emAndamento = ImpressaoOcTable.select(ImpressaoOcTable.id, ImpressaoOcTable.nunotas, ImpressaoOcTable.codemp)
            .where {
                (ImpressaoOcTable.tenantId eq tenantId) and (ImpressaoOcTable.ordemCarga eq oc) and
                    (ImpressaoOcTable.status inList listOf(StatusImpressao.AGUARDANDO_SEFAZ, StatusImpressao.PRONTO, StatusImpressao.IMPRIMINDO))
            }
            .firstOrNull { linha -> ImpressaoOcRegras.mesmoJob(chaveNotas, linha[ImpressaoOcTable.nunotas], codemp, linha[ImpressaoOcTable.codemp]) }
        if (emAndamento != null) return@run emAndamento[ImpressaoOcTable.id]
        val novo = UUID.randomUUID()
        ImpressaoOcTable.insert {
            it[id] = novo
            it[ImpressaoOcTable.tenantId] = tenantId
            it[ordemCarga] = oc
            it[status] = StatusImpressao.AGUARDANDO_SEFAZ
            it[ImpressaoOcTable.motivo] = motivo
            it[notas] = 0
            it[tentativas] = 0
            it[ImpressaoOcTable.solicitadoPor] = solicitadoPor
            it[ImpressaoOcTable.nunotas] = chaveNotas
            it[ImpressaoOcTable.codemp] = codemp
            it[criadoEm] = Instant.now()
            it[atualizadoEm] = Instant.now()
        }
        novo
    }

    fun aguardandoSefaz(tenantId: UUID): List<ImpressaoOcDto> = TenantTx.run(tenantId) {
        ImpressaoOcTable.selectAll()
            .where { (ImpressaoOcTable.tenantId eq tenantId) and (ImpressaoOcTable.status eq StatusImpressao.AGUARDANDO_SEFAZ) }
            .orderBy(ImpressaoOcTable.criadoEm to SortOrder.ASC)
            .map { it.dto() }
    }

    /** [aviso]: nota(s) que ficaram de fora (saem num job separado quando a SEFAZ autorizar). */
    fun marcarPronto(tenantId: UUID, id: UUID, pdf: ByteArray, notas: Int, aviso: String? = null) = TenantTx.run(tenantId) {
        ImpressaoOcTable.update({ (ImpressaoOcTable.tenantId eq tenantId) and (ImpressaoOcTable.id eq id) }) {
            it[status] = StatusImpressao.PRONTO
            it[ImpressaoOcTable.pdf] = pdf
            it[ImpressaoOcTable.notas] = notas
            it[erro] = aviso
            it[atualizadoEm] = Instant.now()
        }
    }

    /** Ainda esperando a SEFAZ: só registra a tentativa e o motivo (aparece no card da Fila). */
    fun registrarEspera(tenantId: UUID, id: UUID, notas: Int, motivo: String) = TenantTx.run(tenantId) {
        ImpressaoOcTable.update({ (ImpressaoOcTable.tenantId eq tenantId) and (ImpressaoOcTable.id eq id) }) {
            it[ImpressaoOcTable.notas] = notas
            it[erro] = motivo
            it[tentativas] = with(SqlExpressionBuilder) { ImpressaoOcTable.tentativas + 1 }
            it[atualizadoEm] = Instant.now()
        }
    }

    fun marcarErro(tenantId: UUID, id: UUID, motivo: String) = TenantTx.run(tenantId) {
        ImpressaoOcTable.update({ (ImpressaoOcTable.tenantId eq tenantId) and (ImpressaoOcTable.id eq id) }) {
            it[status] = StatusImpressao.ERRO
            it[erro] = motivo.take(1000)
            it[atualizadoEm] = Instant.now()
        }
    }

    /**
     * Entrega o job pronto mais antigo ao agente (vira 'imprimindo'). Job 'imprimindo' há mais de 5 min
     * sem confirmação (agente caiu no meio) volta pra fila antes da escolha.
     */
    fun proximoParaAgente(tenantId: UUID, agente: String, empresas: Set<Int>? = null): ImpressaoOcDto? = TenantTx.run(tenantId) {
        val limite = Instant.now().minusSeconds(LIMITE_IMPRIMINDO_SEG)
        ImpressaoOcTable.update({
            (ImpressaoOcTable.tenantId eq tenantId) and (ImpressaoOcTable.status eq StatusImpressao.IMPRIMINDO) and
                (ImpressaoOcTable.entregueEm lessEq limite)
        }) { it[status] = StatusImpressao.PRONTO }
        val linha = ImpressaoOcTable.selectAll()
            .where { (ImpressaoOcTable.tenantId eq tenantId) and (ImpressaoOcTable.status eq StatusImpressao.PRONTO) and daEmpresa(empresas) }
            .orderBy(ImpressaoOcTable.criadoEm to SortOrder.ASC)
            .limit(1)
            .forUpdate()
            .firstOrNull() ?: return@run null
        val id = linha[ImpressaoOcTable.id]
        ImpressaoOcTable.update({ (ImpressaoOcTable.tenantId eq tenantId) and (ImpressaoOcTable.id eq id) }) {
            it[status] = StatusImpressao.IMPRIMINDO
            it[ImpressaoOcTable.agente] = agente
            it[entregueEm] = Instant.now()
            it[atualizadoEm] = Instant.now()
        }
        linha.dto().copy(status = StatusImpressao.IMPRIMINDO, agente = agente)
    }

    fun buscar(tenantId: UUID, id: UUID): ImpressaoOcDto? = TenantTx.run(tenantId) {
        ImpressaoOcTable.select(ImpressaoOcTable.columns - ImpressaoOcTable.pdf)
            .where { (ImpressaoOcTable.tenantId eq tenantId) and (ImpressaoOcTable.id eq id) }
            .firstOrNull()?.dto()
    }

    fun contarProntos(tenantId: UUID, empresas: Set<Int>? = null): Long = TenantTx.run(tenantId) {
        ImpressaoOcTable.selectAll()
            .where { (ImpressaoOcTable.tenantId eq tenantId) and (ImpressaoOcTable.status eq StatusImpressao.PRONTO) and daEmpresa(empresas) }
            .count()
    }

    fun pdf(tenantId: UUID, id: UUID): ByteArray? = TenantTx.run(tenantId) {
        ImpressaoOcTable.select(ImpressaoOcTable.pdf)
            .where { (ImpressaoOcTable.tenantId eq tenantId) and (ImpressaoOcTable.id eq id) }
            .firstOrNull()?.get(ImpressaoOcTable.pdf)
    }

    /** Resultado do agente: ok = impresso; senão erro com a mensagem da impressora. */
    fun registrarResultado(tenantId: UUID, id: UUID, ok: Boolean, mensagem: String?): Boolean = TenantTx.run(tenantId) {
        ImpressaoOcTable.update({
            (ImpressaoOcTable.tenantId eq tenantId) and (ImpressaoOcTable.id eq id) and (ImpressaoOcTable.status eq StatusImpressao.IMPRIMINDO)
        }) {
            it[status] = if (ok) StatusImpressao.IMPRESSO else StatusImpressao.ERRO
            // Impresso mantém o aviso da nota que ficou de fora (se houver).
            if (ok) it[impressoEm] = Instant.now() else it[erro] = (mensagem ?: "falha na impressora").take(1000)
            it[atualizadoEm] = Instant.now()
        } > 0
    }

    /** Painel de impressão: jobs das últimas [horas] horas, mais recentes primeiro (sem o PDF). */
    fun recentes(tenantId: UUID, horas: Long, limite: Int): List<ImpressaoOcDto> = TenantTx.run(tenantId) {
        val desde = Instant.now().minusSeconds(horas * 3600)
        ImpressaoOcTable.select(ImpressaoOcTable.columns - ImpressaoOcTable.pdf)
            .where { (ImpressaoOcTable.tenantId eq tenantId) and (ImpressaoOcTable.criadoEm greaterEq desde) }
            .orderBy(ImpressaoOcTable.criadoEm to SortOrder.DESC)
            .limit(limite)
            .map { it.dto() }
    }

    /** Último job de cada OC pedida — pro card da Fila. */
    fun ultimosPorOc(tenantId: UUID, ocs: Collection<Long>): Map<Long, ImpressaoOcDto> {
        if (ocs.isEmpty()) return emptyMap()
        return TenantTx.run(tenantId) {
            ImpressaoOcTable.select(ImpressaoOcTable.columns - ImpressaoOcTable.pdf)
                .where { (ImpressaoOcTable.tenantId eq tenantId) and (ImpressaoOcTable.ordemCarga inList ocs) }
                .orderBy(ImpressaoOcTable.criadoEm to SortOrder.DESC)
                .map { it.dto() }
                .groupBy { it.ordemCarga }
                .mapValues { it.value.first() }
        }
    }

    /** Mesma regra de [ImpressaoOcRegras.agentePodePegar] em SQL: sem restrição, sem empresa ou empresa do agente. */
    private fun daEmpresa(empresas: Set<Int>?): Op<Boolean> =
        if (empresas == null) Op.TRUE
        else if (empresas.isEmpty()) ImpressaoOcTable.codemp.isNull()
        else ImpressaoOcTable.codemp.isNull() or (ImpressaoOcTable.codemp inList empresas)

    private fun ResultRow.dto() = ImpressaoOcDto(
        id = this[ImpressaoOcTable.id].toString(),
        ordemCarga = this[ImpressaoOcTable.ordemCarga],
        status = this[ImpressaoOcTable.status],
        motivo = this[ImpressaoOcTable.motivo],
        notas = this[ImpressaoOcTable.notas],
        erro = this[ImpressaoOcTable.erro],
        agente = this[ImpressaoOcTable.agente],
        solicitadoPor = this[ImpressaoOcTable.solicitadoPor],
        criadoEm = this[ImpressaoOcTable.criadoEm].toString(),
        impressoEm = this[ImpressaoOcTable.impressoEm]?.toString(),
        atualizadoEm = this[ImpressaoOcTable.atualizadoEm].toString(),
        nunotas = this[ImpressaoOcTable.nunotas],
        codemp = this[ImpressaoOcTable.codemp],
    )
}

@Serializable
data class AgenteImpressaoDto(val nome: String, val vistoEm: String, val online: Boolean)

@Serializable
data class PainelImpressaoDto(val agentes: List<AgenteImpressaoDto>, val jobs: List<ImpressaoOcDto>)

/**
 * Última vez que cada agente consultou a fila (em memória — some no restart do backend até o agente
 * consultar de novo, ~5 s). O agente pergunta a cada 5 s; sem notícia há 30 s = offline.
 */
object AgentesImpressao {
    private const val ONLINE_SEG = 30L
    private val vistos = java.util.concurrent.ConcurrentHashMap<UUID, java.util.concurrent.ConcurrentHashMap<String, Instant>>()

    fun visto(tenantId: UUID, agente: String) {
        vistos.computeIfAbsent(tenantId) { java.util.concurrent.ConcurrentHashMap() }[agente] = Instant.now()
    }

    fun listar(tenantId: UUID): List<AgenteImpressaoDto> {
        val limite = Instant.now().minusSeconds(ONLINE_SEG)
        return (vistos[tenantId] ?: emptyMap<String, Instant>()).entries
            .sortedByDescending { it.value }
            .map { (nome, em) -> AgenteImpressaoDto(nome, em.toString(), em.isAfter(limite)) }
    }
}
