package wms.backend.recebimentodoca

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.javatime.timestamp
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.update
import wms.backend.separacao.LoteCompra
import wms.backend.separacao.SeparacaoRepository
import wms.backend.separacao.SeparacaoService
import wms.backend.separacao.SeparacaoStatus
import wms.backend.tenancy.TenantTx
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object RecebimentoContagemTable : Table("app.recebimento_contagem") {
    val tenantId = uuid("tenant_id")
    val sessaoId = uuid("sessao_id")
    val nunota = integer("nunota")
    val encerradaEm = timestamp("encerrada_em")
    val encerradaPor = uuid("encerrada_por").nullable()
    val enviadoEm = timestamp("enviado_em").nullable()
    val envioErro = text("envio_erro").nullable()
    override val primaryKey = PrimaryKey(tenantId, sessaoId)
}

/**
 * Conferência de compra em dois tempos (30/11/2026): "Finalizar" no coletor encerra a CONTAGEM (o conferente segue para
 * a próxima compra); o envio ao Sankhya — que exige o lote no item da nota antes de conferir e as datas antes de
 * confirmar — sai sozinho quando o último palete recebe lote no Tempo 2. Compra sem produto com lote vai na hora.
 */
object RecebimentoContagem {
    private val escopo = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val travas = ConcurrentHashMap<String, Mutex>()

    data class Estado(val encerradaEm: Instant, val encerradaPor: UUID?, val enviadoEm: Instant?, val envioErro: String?)

    fun estado(tenantId: UUID, sessaoId: UUID): Estado? = TenantTx.run(tenantId) {
        RecebimentoContagemTable.selectAll()
            .where { (RecebimentoContagemTable.tenantId eq tenantId) and (RecebimentoContagemTable.sessaoId eq sessaoId) }
            .singleOrNull()?.let {
                Estado(it[RecebimentoContagemTable.encerradaEm], it[RecebimentoContagemTable.encerradaPor], it[RecebimentoContagemTable.enviadoEm], it[RecebimentoContagemTable.envioErro])
            }
    }

    /** nunota → "NA_BALANCA" | "AGUARDANDO_LOTE" (fila de tarefas e lista da doca). */
    fun etapasPorNota(tenantId: UUID): Map<Int, String> = TenantTx.run(tenantId) {
        val r = HashMap<Int, String>()
        RecebimentoContagemTable.selectAll()
            .where { (RecebimentoContagemTable.tenantId eq tenantId) and RecebimentoContagemTable.enviadoEm.isNull() }
            .forEach { r[it[RecebimentoContagemTable.nunota]] = "AGUARDANDO_LOTE" }
        wms.backend.pesagemfila.PesagemFilaTable.selectAll()
            .where { (wms.backend.pesagemfila.PesagemFilaTable.tenantId eq tenantId) and (wms.backend.pesagemfila.PesagemFilaTable.status eq "PENDENTE") }
            .forEach { r[it[wms.backend.pesagemfila.PesagemFilaTable.nunota]] = "NA_BALANCA" }
        r
    }

    /** Contagem encerrada e ainda não enviada ao Sankhya (a conferência não reabre para leitura). */
    fun encerradaSemEnvio(tenantId: UUID, sessaoId: UUID): Boolean = estado(tenantId, sessaoId)?.let { it.enviadoEm == null } ?: false

    fun encerrar(tenantId: UUID, sessaoId: UUID, nunota: Long, por: UUID?): Unit = TenantTx.run(tenantId) {
        val existe = RecebimentoContagemTable.selectAll()
            .where { (RecebimentoContagemTable.tenantId eq tenantId) and (RecebimentoContagemTable.sessaoId eq sessaoId) }.any()
        if (!existe) RecebimentoContagemTable.insert {
            it[RecebimentoContagemTable.tenantId] = tenantId
            it[RecebimentoContagemTable.sessaoId] = sessaoId
            it[RecebimentoContagemTable.nunota] = nunota.toInt()
            it[encerradaEm] = Instant.now()
            it[encerradaPor] = por
        }
    }

    private fun registrar(tenantId: UUID, sessaoId: UUID, erro: String?) = TenantTx.run(tenantId) {
        RecebimentoContagemTable.update({ (RecebimentoContagemTable.tenantId eq tenantId) and (RecebimentoContagemTable.sessaoId eq sessaoId) }) {
            if (erro == null) it[enviadoEm] = Instant.now()
            it[envioErro] = erro?.take(500)
        }
    }

    /**
     * O que ainda impede o envio ao Sankhya (texto) ou null: produto com lote com palete sem lote/validade/fabricação
     * (o que o cliente exige) ou lido fora de palete. Compra sem produto com lote → null.
     */
    suspend fun pendencia(tenantSlug: String, tenantId: UUID, sessaoId: UUID, nunota: Long): String? {
        if (!LoteCompra.ehCompra(tenantId, nunota)) return null
        val comLote = LoteCompra.produtosComLote(tenantId, sessaoId)
        if (comLote.isEmpty()) return null
        LoteCompra.datasPendentes(tenantSlug, tenantId, nunota)?.let { return it }
        val lido = LoteCompra.lidoSemLote(tenantId, sessaoId)
        val pal = LoteCompra.lotesDosPaletes(tenantId, sessaoId)
        val fora = comLote.mapNotNull { cod ->
            val l = lido[cod] ?: BigDecimal.ZERO
            val p = pal[cod].orEmpty().fold(BigDecimal.ZERO) { a, x -> a + x.second.qtd }
            if (l - p > BigDecimal("0.001")) "produto $cod: ${(l - p).stripTrailingZeros().toPlainString()} fora de palete" else null
        }
        return if (fora.isEmpty()) null else fora.joinToString("; ")
    }

    /** Envia ao Sankhya (finaliza a conferência) se a contagem foi encerrada e não há pendência. Devolve o erro ou null. */
    suspend fun enviar(tenantSlug: String, tenantId: UUID, nunota: Long): String? {
        val sid = LoteCompra.sessaoDaCompra(tenantId, nunota) ?: return "conferência da compra não encontrada"
        val trava = travas.computeIfAbsent("$tenantId|$sid") { Mutex() }
        return trava.withLock {
            val est = estado(tenantId, sid) ?: return@withLock "a contagem desta compra não foi encerrada"
            if (est.enviadoEm != null) return@withLock null
            val sessao = SeparacaoRepository.buscarSessao(tenantId, sid)
            if (sessao?.status == SeparacaoStatus.CONCLUIDA) { registrar(tenantId, sid, null); return@withLock null }
            pendencia(tenantSlug, tenantId, sid, nunota)?.let { return@withLock "ainda falta: $it" }
            try {
                SeparacaoService.finalizar(tenantSlug, tenantId, sid, semCorte = false, usuarioFinalizadorId = est.encerradaPor)
                registrar(tenantId, sid, null)
                println("INFO: compra $nunota — lote completo, conferência enviada ao Sankhya automaticamente")
                null
            } catch (e: Exception) {
                val msg = e.message ?: "falha ao enviar ao Sankhya"
                println("AVISO: compra $nunota — envio automático ao Sankhya falhou: $msg")
                registrar(tenantId, sid, msg)
                msg
            }
        }
    }

    /** Depois de gravar lote no Tempo 2: tenta o envio em segundo plano (não atrasa o coletor). */
    fun tentarEmSegundoPlano(tenantSlug: String, tenantId: UUID, nunota: Long) {
        escopo.launch { runCatching { enviar(tenantSlug, tenantId, nunota) } }
    }
}
