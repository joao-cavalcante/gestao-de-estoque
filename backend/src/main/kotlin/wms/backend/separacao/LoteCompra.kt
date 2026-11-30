package wms.backend.separacao

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import wms.backend.configconferencia.ConfigConferenciaRepository
import wms.backend.erp.SankhyaDbExplorerClient
import wms.backend.erp.SankhyaSpClient
import wms.backend.paletes.RecebimentoPaleteItensTable
import wms.backend.paletes.RecebimentoPaletesTable
import wms.backend.tarefas.TarefasRepository
import wms.backend.tenancy.TenantTx
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Lote da compra para o Sankhya (recebimento na doca, etapa D3 — 28/11/2026; desenho em sankhya-hub
 * docs/projetos/torre-recebimento-doca.md e torre-lote-validade.md §4).
 *
 * Vale só quando os três estão ligados: compra (TIPMOV C) · produto com lote (TGFPRO.TIPCONTEST 'L') · CCO com
 * "Conferência determina o lote" (EXPLODIRLOTE 'S'). Fora disso nada muda.
 * - Tempo 1: o conferente bipa sem lote (item da nota com lote genérico ' ') — ou escolhe entre os lotes que a
 *   importação do XML já criou na nota.
 * - Finalização: o lido sem lote é dividido pelos lotes dos paletes (Tempo 2), proporcional — o Sankhya divide o
 *   item da nota pelo EXPLODIRLOTE (regras-descobertas 1.14b). Falta de lote/palete bloqueia a finalização.
 * - Depois da aprovação: validade e fabricação de cada lote por `CACSP.salvarInformacoesLote` (pode ser depois de
 *   confirmar; vencido e fabricação futura são recusados pelo próprio Sankhya).
 */
object LoteCompra {

    class LoteFaltandoException(msg: String) : Exception(msg)

    /**
     * O que a confirmação da compra exige do lote (EstoqueHelpper.validarDtVal): TSIPAR LOTEDTVAL (validade) e LOTEDTFAB
     * (fabricação). Com LOTEDTVALFABPRO a regra é por produto (TGFPRO.USALOTEDTVAL/USALOTEDTFAB) — aqui tratada como
     * "não exige" (a confirmação continua sendo a última palavra). Cache de 10 min por cliente.
     */
    @kotlinx.serialization.Serializable
    data class Exigencias(val validade: Boolean = true, val fabricacao: Boolean = false)

    private val cacheExig = java.util.concurrent.ConcurrentHashMap<String, Pair<Exigencias, Long>>()

    suspend fun exigencias(tenantSlug: String): Exigencias {
        cacheExig[tenantSlug]?.takeIf { System.currentTimeMillis() - it.second < 600_000 }?.let { return it.first }
        val e = runCatching {
            val p = SankhyaDbExplorerClient.executarQuery(tenantSlug,
                "SELECT CHAVE, LOGICO FROM TSIPAR WHERE CHAVE IN ('LOTEDTVAL','LOTEDTFAB','LOTEDTVALFABPRO')")
                .associate { (it["CHAVE"]?.trim() ?: "") to (it["LOGICO"]?.trim() == "S") }
            val porProduto = p["LOTEDTVALFABPRO"] == true
            Exigencias(validade = !porProduto && p["LOTEDTVAL"] == true, fabricacao = !porProduto && p["LOTEDTFAB"] == true)
        }.getOrElse { Exigencias() }
        cacheExig[tenantSlug] = e to System.currentTimeMillis()
        return e
    }

    data class LinhaLote(val lote: String, val qtd: BigDecimal, val validade: LocalDate?, val fabricacao: LocalDate?)

    private fun branco(s: String?) = s == null || s.isBlank()

    /**
     * Sessão de conferência da compra que vale para o recebimento: a que tem paletes (não cancelados); sem palete, a
     * concluída mais recente; senão a mais recente. Reabrir a conferência pela doca cria sessões novas (com erro) —
     * "a mais recente" apontava para uma sem palete (73714, 30/11/2026).
     */
    fun sessaoDaCompra(tenantId: UUID, nunota: Long): UUID? = TenantTx.run(tenantId) {
        RecebimentoPaletesTable.selectAll()
            .where { (RecebimentoPaletesTable.tenantId eq tenantId) and (RecebimentoPaletesTable.nunota eq nunota.toInt()) and (RecebimentoPaletesTable.canceladoEm.isNull()) }
            .orderBy(RecebimentoPaletesTable.criadoEm to org.jetbrains.exposed.sql.SortOrder.DESC)
            .firstOrNull()?.get(RecebimentoPaletesTable.sessaoId)
            ?: SeparacaoSessoesTable.selectAll()
                .where { (SeparacaoSessoesTable.tenantId eq tenantId) and (SeparacaoSessoesTable.nunota eq nunota.toInt()) }
                .orderBy(SeparacaoSessoesTable.criadoEm to org.jetbrains.exposed.sql.SortOrder.DESC)
                .toList()
                .let { ls -> (ls.firstOrNull { it[SeparacaoSessoesTable.status] == SeparacaoStatus.CONCLUIDA } ?: ls.firstOrNull())?.get(SeparacaoSessoesTable.id) }
    }

    /** A CCO desta compra deixa a conferência determinar o lote? (cópia local da TGFCCO). */
    fun cooExplodeLote(tenantId: UUID, nunota: Long): Boolean = runCatching {
        val nucco = TarefasRepository.buscarNuccoLocal(tenantId, nunota) ?: return false
        ConfigConferenciaRepository.buscarPorNucco(tenantId, nucco)?.campos?.get("EXPLODIRLOTE")?.trim() == "S"
    }.getOrDefault(false)

    fun ehCompra(tenantId: UUID, nunota: Long): Boolean =
        runCatching { TarefasRepository.buscarTipMovLocal(tenantId, nunota)?.trim() == "C" }.getOrDefault(false)

    /** O item (JSON `dados` da sessão) é de produto com lote? Lê o JSON — o texto gravado tem espaços (bug de 28/11). */
    internal fun temLote(dados: String): Boolean = runCatching {
        (kotlinx.serialization.json.Json.parseToJsonElement(dados) as JsonObject)["Produto.TIPCONTEST"]?.jsonPrimitive?.contentOrNull?.trim() == "L"
    }.getOrDefault(false)

    /** Produtos da sessão com lote (TIPCONTEST 'L'). */
    fun produtosComLote(tenantId: UUID, sessaoId: UUID): Set<Int> = TenantTx.run(tenantId) {
        SeparacaoItensTable.selectAll()
            .where { (SeparacaoItensTable.tenantId eq tenantId) and (SeparacaoItensTable.sessaoId eq sessaoId) }
            .filter { temLote(it[SeparacaoItensTable.dados]) }
            .map { it[SeparacaoItensTable.codprod] }
            .toSet()
    }

    /** Linhas de lote dos paletes ativos (só do lido sem lote: controle ' '), por produto. null no lote = pendente. */
    fun lotesDosPaletes(tenantId: UUID, sessaoId: UUID): Map<Int, List<Pair<String?, LinhaLote>>> = TenantTx.run(tenantId) {
        val ativos = RecebimentoPaletesTable.selectAll()
            .where { (RecebimentoPaletesTable.tenantId eq tenantId) and (RecebimentoPaletesTable.sessaoId eq sessaoId) and (RecebimentoPaletesTable.canceladoEm.isNull()) }
            .map { it[RecebimentoPaletesTable.id] to it[RecebimentoPaletesTable.uma] }.toMap()
        if (ativos.isEmpty()) return@run emptyMap()
        RecebimentoPaleteItensTable.selectAll()
            .where { RecebimentoPaleteItensTable.tenantId eq tenantId }
            .filter { it[RecebimentoPaleteItensTable.paleteId] in ativos.keys && branco(it[RecebimentoPaleteItensTable.controle]) }
            .groupBy { it[RecebimentoPaleteItensTable.codprod] }
            .mapValues { (_, ls) ->
                ls.map { r ->
                    ativos[r[RecebimentoPaleteItensTable.paleteId]] to LinhaLote(
                        r[RecebimentoPaleteItensTable.lote]?.trim().orEmpty(),
                        r[RecebimentoPaleteItensTable.qtd],
                        r[RecebimentoPaleteItensTable.validade],
                        r[RecebimentoPaleteItensTable.fabricacao],
                    )
                }
            }
    }

    /** Lido sem lote (controle ' ') por produto, na unidade padrão. */
    fun lidoSemLote(tenantId: UUID, sessaoId: UUID): Map<Int, BigDecimal> = TenantTx.run(tenantId) {
        SeparacaoLeiturasTable.selectAll()
            .where { (SeparacaoLeiturasTable.tenantId eq tenantId) and (SeparacaoLeiturasTable.sessaoId eq sessaoId) }
            .filter { branco(it[SeparacaoLeiturasTable.controle]) }
            .groupBy { it[SeparacaoLeiturasTable.codprod] }
            .mapValues { (_, ls) -> ls.fold(BigDecimal.ZERO) { a, r -> a + r[SeparacaoLeiturasTable.qtd] } }
    }

    /**
     * Divide cada grupo sem lote de produto com lote pelos lotes dos paletes (proporcional à quantidade de cada lote;
     * a última parte leva o resto do arredondamento). Pesável: líquido e bruto divididos na mesma proporção.
     * Lança [LoteFaltandoException] se algum palete do produto está sem lote ou se sobrou lido fora de palete.
     */
    fun dividir(
        grupos: List<SeparacaoRepository.GrupoConferido>,
        comLote: Set<Int>,
        lotes: Map<Int, List<Pair<String?, LinhaLote>>>,
        lido: Map<Int, BigDecimal>,
        exig: Exigencias = Exigencias(validade = false, fabricacao = false),
    ): List<SeparacaoRepository.GrupoConferido> {
        val problemas = mutableListOf<String>()
        // Datas que a confirmação vai exigir: avisa já na finalização (e não só na aprovação).
        for ((cod, ls) in lotes) {
            if (cod !in comLote) continue
            val semVal = if (exig.validade) ls.filter { it.second.lote.isNotEmpty() && it.second.validade == null }.mapNotNull { it.first }.distinct() else emptyList()
            val semFab = if (exig.fabricacao) ls.filter { it.second.lote.isNotEmpty() && it.second.fabricacao == null }.mapNotNull { it.first }.distinct() else emptyList()
            if (semVal.isNotEmpty()) problemas += "produto $cod: validade pendente no palete ${semVal.joinToString(", ")}"
            if (semFab.isNotEmpty()) problemas += "produto $cod: fabricação pendente no palete ${semFab.joinToString(", ")}"
        }
        val r = grupos.flatMap { g ->
            if (g.codprod !in comLote || !branco(g.controle)) return@flatMap listOf(g)
            val ls = lotes[g.codprod].orEmpty()
            val semLote = ls.filter { it.second.lote.isEmpty() }.mapNotNull { it.first }.distinct()
            val noPalete = ls.fold(BigDecimal.ZERO) { a, l -> a + l.second.qtd }
            val lidoP = lido[g.codprod] ?: BigDecimal.ZERO
            when {
                semLote.isNotEmpty() -> { problemas += "produto ${g.codprod}: lote pendente no palete ${semLote.joinToString(", ")}"; return@flatMap listOf(g) }
                noPalete.signum() == 0 || noPalete < lidoP.setScale(5, RoundingMode.HALF_UP) - BigDecimal("0.00001") -> {
                    problemas += "produto ${g.codprod}: ${(lidoP - noPalete).max(BigDecimal.ZERO).stripTrailingZeros().toPlainString()} lido fora de palete"
                    return@flatMap listOf(g)
                }
            }
            // Soma por lote (o mesmo lote em vários paletes vira uma parte só).
            val porLote = ls.groupBy { it.second.lote }.mapValues { (_, v) -> v.fold(BigDecimal.ZERO) { a, l -> a + l.second.qtd } }
                .entries.sortedBy { it.key }
            if (porLote.size == 1) return@flatMap listOf(g.copy(controle = porLote[0].key, controleOrigem = g.controle))
            val tara = g.pesoLiquido?.let { ((g.pesoBruto ?: it) - it).max(BigDecimal.ZERO) }
            var restoQtd = g.qtdTotal
            var restoTara = tara
            porLote.mapIndexed { i, (lote, q) ->
                val ultima = i == porLote.lastIndex
                val share = q.divide(noPalete, 10, RoundingMode.HALF_UP)
                val qtd = if (ultima) restoQtd else (g.qtdTotal * share).setScale(5, RoundingMode.HALF_UP)
                val t = tara?.let { if (ultima) restoTara!! else (it * share).setScale(5, RoundingMode.HALF_UP) }
                restoQtd -= qtd
                if (t != null) restoTara = restoTara!! - t
                g.copy(
                    controle = lote, controleOrigem = g.controle, qtdTotal = qtd,
                    pesoLiquido = g.pesoLiquido?.let { qtd }, pesoBruto = t?.let { qtd + it },
                )
            }
        }
        if (problemas.isNotEmpty()) {
            throw LoteFaltandoException("Lote do palete pendente para o Sankhya — " + problemas.joinToString("; ") + ". Complete o Tempo 2 na doca antes de finalizar.")
        }
        return r
    }

    /** Ponto único chamado na finalização: só divide quando compra + CCO EXPLODIRLOTE; senão devolve os grupos. */
    fun aplicar(
        tenantId: UUID, sessaoId: UUID, nunota: Long, grupos: List<SeparacaoRepository.GrupoConferido>,
        exig: Exigencias = Exigencias(validade = false, fabricacao = false),
    ): List<SeparacaoRepository.GrupoConferido> {
        // 28/11/2026: EXPLODIRLOTE é proibido na conferência de entrada (COM_E00028) — o lote vai para a nota pelo addon
        // (dividirNaNota) antes do envio; basta compra + produto com lote.
        if (!ehCompra(tenantId, nunota)) return grupos
        val comLote = produtosComLote(tenantId, sessaoId)
        if (comLote.isEmpty() || grupos.none { it.codprod in comLote && branco(it.controle) }) return grupos
        val r = dividir(grupos, comLote, lotesDosPaletes(tenantId, sessaoId), lidoSemLote(tenantId, sessaoId), exig)
        println("INFO: compra $nunota — lote dos paletes para o Sankhya: ${r.filter { it.controleOrigem != null }.joinToString { "${it.codprod}/${it.controle}=${it.qtdTotal.toPlainString()}" }}")
        return r
    }

    // ─── Opção A: divide o item da nota pelos lotes (addon) ─────────────────────────────────────────────

    /** Corpo do RecebimentoSP.dividirLotes: lote e quantidade (unidade padrão) por produto, dos paletes. */
    internal fun corpoDividir(nunota: Long, lotes: Map<Int, List<Pair<String?, LinhaLote>>>, produtos: Set<Int>): JsonObject = buildJsonObject {
        putJsonObject("request") {
            put("NUNOTA", nunota.toString())
            put("LOTES", buildJsonArray {
                lotes.filterKeys { it in produtos }.toSortedMap().forEach { (cod, ls) ->
                    ls.groupBy { it.second.lote }.toSortedMap().forEach { (lote, v) ->
                        add(buildJsonObject {
                            put("CODPROD", cod.toString())
                            put("LOTE", lote)
                            put("QTD", v.fold(BigDecimal.ZERO) { a, l -> a + l.second.qtd }.toPlainString())
                        })
                    }
                }
            })
        }
    }

    /**
     * Pede ao addon a divisão do item da nota pelos lotes dos produtos que foram divididos para o envio. Devolve, por
     * produto, a quantidade que ficou na nota em cada lote (unidade padrão) — a conferência manda exatamente isso.
     */
    suspend fun dividirNaNota(tenantSlug: String, tenantId: UUID, sessaoId: UUID, nunota: Long, produtos: Set<Int>): Map<Int, Map<String, BigDecimal>> {
        if (produtos.isEmpty()) return emptyMap()
        val corpo = corpoDividir(nunota, lotesDosPaletes(tenantId, sessaoId), produtos)
        val r = SankhyaSpClient.chamarRaw(tenantSlug, "RecebimentoSP.dividirLotes", "torre", corpo, retentar = false)
        println("INFO: compra $nunota — itens da nota divididos por lote: ${r.toString().take(600)}")
        wms.backend.recebimentodoca.RecebimentoFiscal.marcarLotesDivididos(tenantId, nunota.toInt())
        return lerItensPorLote(r)
    }

    private fun txt(e: kotlinx.serialization.json.JsonElement?): String? =
        ((e as? JsonObject)?.get("$") ?: e)?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim() }

    /** PRODUTOS[].ITENS[] {LOTE, QTD} da resposta do dividirLotes. */
    internal fun lerItensPorLote(resposta: JsonObject): Map<Int, Map<String, BigDecimal>> {
        val corpo = resposta["body"] as? JsonObject ?: resposta
        val prods = corpo["PRODUTOS"] as? kotlinx.serialization.json.JsonArray ?: return emptyMap()
        return prods.mapNotNull { p ->
            val o = p as? JsonObject ?: return@mapNotNull null
            val cod = txt(o["CODPROD"])?.substringBefore('.')?.toIntOrNull() ?: return@mapNotNull null
            val itens = (o["ITENS"] as? kotlinx.serialization.json.JsonArray).orEmpty().mapNotNull { i ->
                val io = i as? JsonObject ?: return@mapNotNull null
                val lote = txt(io["LOTE"])?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val q = txt(io["QTD"])?.toBigDecimalOrNull() ?: return@mapNotNull null
                lote to q
            }.groupBy({ it.first }, { it.second }).mapValues { (_, v) -> v.fold(BigDecimal.ZERO, BigDecimal::add) }
            cod to itens
        }.toMap()
    }

    /**
     * Conferido por lote = o que ficou na nota em cada lote, quando o lido do produto bate com a nota (a Torre arredonda
     * com 5 casas e o addon com as do produto; sem isso um lote sairia 0,0003 "a maior"). Com divergência, fica a
     * proporção dos paletes (a diferença é real e a conferência trata).
     */
    internal fun conciliar(grupos: List<SeparacaoRepository.GrupoConferido>, nota: Map<Int, Map<String, BigDecimal>>): List<SeparacaoRepository.GrupoConferido> {
        val porProduto = grupos.filter { it.controleOrigem != null }.groupBy { it.codprod }
        val trocar = HashMap<Pair<Int, String>, BigDecimal>()
        for ((cod, gs) in porProduto) {
            val n = nota[cod] ?: continue
            val lido = gs.fold(BigDecimal.ZERO) { a, g -> a + g.qtdTotal }
            val naNota = gs.fold(BigDecimal.ZERO) { a, g -> a + (n[g.controle] ?: BigDecimal.ZERO) }
            if (gs.any { n[it.controle] == null }) continue
            if ((lido - naNota).abs() <= BigDecimal("0.001")) gs.forEach { trocar[cod to it.controle] = n[it.controle]!! }
        }
        if (trocar.isEmpty()) return grupos
        return grupos.map { g ->
            val q = trocar[g.codprod to g.controle] ?: return@map g
            val tara = g.pesoLiquido?.let { ((g.pesoBruto ?: it) - it).max(BigDecimal.ZERO) }
            g.copy(qtdTotal = q, pesoLiquido = g.pesoLiquido?.let { q }, pesoBruto = tara?.let { q + it })
        }
    }

    // ─── Ajuste de peso com lote (pendência 7): a diferença do produto é repartida entre os lotes ──────

    /**
     * (grupo, lido, diferença) do produto com lote → uma linha por lote, na proporção dos paletes (a última leva o
     * resto, 3 casas): a nota de ajuste sai lote a lote (o item de ajuste casa com o item da compra pelo lote).
     */
    internal fun repartirDiferencas(
        difs: List<Triple<SeparacaoRepository.GrupoConferido, BigDecimal, BigDecimal>>,
        comLote: Set<Int>,
        lotes: Map<Int, List<Pair<String?, LinhaLote>>>,
    ): List<Triple<SeparacaoRepository.GrupoConferido, BigDecimal, BigDecimal>> = difs.flatMap { d ->
        val (g, lido, dif) = d
        if (g.codprod !in comLote || !branco(g.controle)) return@flatMap listOf(d)
        val porLote = lotes[g.codprod].orEmpty().filter { it.second.lote.isNotEmpty() }
            .groupBy { it.second.lote }.mapValues { (_, v) -> v.fold(BigDecimal.ZERO) { a, l -> a + l.second.qtd } }
            .entries.sortedBy { it.key }
        val total = porLote.fold(BigDecimal.ZERO) { a, e -> a + e.value }
        if (porLote.isEmpty() || total.signum() == 0) return@flatMap listOf(d)
        var rLido = lido
        var rDif = dif
        var rNeg = g.qtdNegociada ?: BigDecimal.ZERO
        porLote.mapIndexed { i, (lote, q) ->
            val ultima = i == porLote.lastIndex
            val share = q.divide(total, 10, RoundingMode.HALF_UP)
            val l = if (ultima) rLido else (lido * share).setScale(3, RoundingMode.HALF_UP)
            val df = if (ultima) rDif else (dif * share).setScale(3, RoundingMode.HALF_UP)
            val ng = if (ultima) rNeg else ((g.qtdNegociada ?: BigDecimal.ZERO) * share).setScale(3, RoundingMode.HALF_UP)
            rLido -= l; rDif -= df; rNeg -= ng
            Triple(g.copy(controle = lote, qtdNegociada = ng, qtdTotal = l), l, df)
        }
    }

    /** Chamado no ajuste de peso da compra antes de registrar as diferenças. Fora de compra com lote, devolve igual. */
    fun diferencasPorLote(
        tenantId: UUID, sessaoId: UUID, nunota: Long,
        difs: List<Triple<SeparacaoRepository.GrupoConferido, BigDecimal, BigDecimal>>,
    ): List<Triple<SeparacaoRepository.GrupoConferido, BigDecimal, BigDecimal>> {
        if (difs.isEmpty() || !ehCompra(tenantId, nunota)) return difs
        val comLote = produtosComLote(tenantId, sessaoId)
        if (difs.none { it.first.codprod in comLote }) return difs
        return repartirDiferencas(difs, comLote, lotesDosPaletes(tenantId, sessaoId))
    }

    // ─── Na aprovação: validade e fabricação vão junto (o addon grava antes de confirmar) ───────────────

    /** LOTES do RecebimentoSP.aprovar: produto, lote e datas (ISO) de cada lote dos paletes da compra. */
    fun datasParaAprovar(tenantId: UUID, nunota: Long): kotlinx.serialization.json.JsonArray {
        val sid = sessaoDaCompra(tenantId, nunota) ?: return buildJsonArray { }
        val linhas = TenantTx.run(tenantId) {
            val ativos = RecebimentoPaletesTable.selectAll()
                .where { (RecebimentoPaletesTable.tenantId eq tenantId) and (RecebimentoPaletesTable.sessaoId eq sid) and (RecebimentoPaletesTable.canceladoEm.isNull()) }
                .map { it[RecebimentoPaletesTable.id] }.toSet()
            RecebimentoPaleteItensTable.selectAll().where { RecebimentoPaleteItensTable.tenantId eq tenantId }
                .filter { it[RecebimentoPaleteItensTable.paleteId] in ativos && !branco(it[RecebimentoPaleteItensTable.lote]) }
                .map { Triple(it[RecebimentoPaleteItensTable.codprod] to it[RecebimentoPaleteItensTable.lote]!!.trim(), it[RecebimentoPaleteItensTable.validade], it[RecebimentoPaleteItensTable.fabricacao]) }
        }
        return buildJsonArray {
            linhas.groupBy { it.first }.forEach { (k, v) ->
                add(buildJsonObject {
                    put("CODPROD", k.first.toString())
                    put("LOTE", k.second)
                    v.firstNotNullOfOrNull { it.second }?.let { put("DTVAL", it.toString()) }
                    v.firstNotNullOfOrNull { it.third }?.let { put("DTFAB", it.toString()) }
                })
            }
        }
    }

    /**
     * Antes de aprovar: paletes de produto com lote sem a validade/fabricação que o cliente exige (texto para a mesa,
     * null = nada pendente). Evita mandar ao Sankhya uma confirmação que ele vai recusar.
     */
    suspend fun datasPendentes(tenantSlug: String, tenantId: UUID, nunota: Long): String? {
        if (!ehCompra(tenantId, nunota)) return null
        val sid = sessaoDaCompra(tenantId, nunota) ?: return null
        val comLote = produtosComLote(tenantId, sid)
        if (comLote.isEmpty()) return null
        val ex = exigencias(tenantSlug)
        if (!ex.validade && !ex.fabricacao) return null
        val faltas = TenantTx.run(tenantId) {
            val ativos = RecebimentoPaletesTable.selectAll()
                .where { (RecebimentoPaletesTable.tenantId eq tenantId) and (RecebimentoPaletesTable.sessaoId eq sid) and (RecebimentoPaletesTable.canceladoEm.isNull()) }
                .associate { it[RecebimentoPaletesTable.id] to it[RecebimentoPaletesTable.uma] }
            RecebimentoPaleteItensTable.selectAll().where { RecebimentoPaleteItensTable.tenantId eq tenantId }
                .filter { it[RecebimentoPaleteItensTable.paleteId] in ativos.keys && it[RecebimentoPaleteItensTable.codprod] in comLote }
                .mapNotNull { r ->
                    val falta = listOfNotNull(
                        "lote".takeIf { branco(r[RecebimentoPaleteItensTable.lote]) },
                        "validade".takeIf { ex.validade && r[RecebimentoPaleteItensTable.validade] == null },
                        "fabricação".takeIf { ex.fabricacao && r[RecebimentoPaleteItensTable.fabricacao] == null },
                    )
                    if (falta.isEmpty()) null else "${ativos[r[RecebimentoPaleteItensTable.paleteId]]} (produto ${r[RecebimentoPaleteItensTable.codprod]}): ${falta.joinToString(", ")}"
                }
        }
        return if (faltas.isEmpty()) null else "Falta no palete — " + faltas.joinToString("; ") + ". Complete na doca: Recebimento → compra → palete."
    }

    // ─── Antes da aprovação: validade e fabricação pelo serviço nativo (CACSP.salvarInformacoesLote) ─────
    // Cria a linha de estoque do lote se ainda não existe (ControleLoteHelper) — testado na sandbox (73714, 29/11/2026).

    private val BR: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy")

    /** Corpo do CACSP.salvarInformacoesLote (lista ITENSLOTE/INFOLOTE; CAMPOS é obrigatório no serviço). */
    internal fun corpoValidades(itens: List<Triple<Int, LocalDate?, LocalDate?>>, nunota: Long): JsonObject = buildJsonObject {
        putJsonObject("ITENSLOTE") {
            put("INFOLOTE", buildJsonArray {
                itens.forEach { (seq, val_, fab) ->
                    add(buildJsonObject {
                        put("NUNOTA", nunota.toString())
                        put("SEQUENCIA", seq.toString())
                        val_?.let { put("DTVALID", BR.format(it)) }
                        fab?.let { put("DTFABRICACAO", BR.format(it)) }
                        putJsonObject("CAMPOS") {}
                    })
                }
            })
        }
    }

    /**
     * Grava validade/fabricação de cada lote da compra confirmada (itens da nota com CONTROLE = lote do palete).
     * Falha não desfaz nada: registra e devolve a mensagem.
     */
    suspend fun gravarValidades(tenantSlug: String, tenantId: UUID, nunota: Long): String? {
        val sid = sessaoDaCompra(tenantId, nunota) ?: return null
        val porChave = TenantTx.run(tenantId) {
            val ativos = RecebimentoPaletesTable.selectAll()
                .where { (RecebimentoPaletesTable.tenantId eq tenantId) and (RecebimentoPaletesTable.sessaoId eq sid) and (RecebimentoPaletesTable.canceladoEm.isNull()) }
                .map { it[RecebimentoPaletesTable.id] }.toSet()
            RecebimentoPaleteItensTable.selectAll().where { RecebimentoPaleteItensTable.tenantId eq tenantId }
                .filter { it[RecebimentoPaleteItensTable.paleteId] in ativos && !branco(it[RecebimentoPaleteItensTable.lote]) }
                .filter { it[RecebimentoPaleteItensTable.validade] != null || it[RecebimentoPaleteItensTable.fabricacao] != null }
                .associate { (it[RecebimentoPaleteItensTable.codprod] to it[RecebimentoPaleteItensTable.lote]!!.trim()) to (it[RecebimentoPaleteItensTable.validade] to it[RecebimentoPaleteItensTable.fabricacao]) }
        }
        if (porChave.isEmpty()) return null
        val itens = SankhyaDbExplorerClient.executarQuery(tenantSlug,
            "SELECT SEQUENCIA, CODPROD, CONTROLE FROM TGFITE WHERE NUNOTA = $nunota AND SEQUENCIA > 0")
            .mapNotNull { r ->
                val seq = r["SEQUENCIA"]?.trim()?.substringBefore('.')?.toIntOrNull() ?: return@mapNotNull null
                val cod = r["CODPROD"]?.trim()?.substringBefore('.')?.toIntOrNull() ?: return@mapNotNull null
                val datas = porChave[cod to r["CONTROLE"]?.trim().orEmpty()] ?: return@mapNotNull null
                Triple(seq, datas.first, datas.second)
            }
        if (itens.isEmpty()) return null
        return runCatching {
            SankhyaSpClient.chamarRaw(tenantSlug, "CACSP.salvarInformacoesLote", "mgecom", corpoValidades(itens, nunota), retentar = false)
            println("INFO: compra $nunota — validade/fabricação gravadas em ${itens.size} item(ns) de lote")
            null
        }.getOrElse {
            println("AVISO: compra $nunota — validade dos lotes não gravada: ${it.message}")
            it.message ?: "falha ao gravar a validade"
        }
    }
}
