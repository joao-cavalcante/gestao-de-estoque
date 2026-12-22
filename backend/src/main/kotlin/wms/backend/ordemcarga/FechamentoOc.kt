package wms.backend.ordemcarga

import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import wms.backend.aguardandonota.AguardandoNotaService
import wms.backend.erp.MensagemOperador
import wms.backend.auth.exigirAuth
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import wms.backend.erp.SankhyaDbExplorerClient
import wms.backend.impressao.ImpressaoOcRepository
import wms.backend.erp.SankhyaSpClient
import wms.backend.mapaseparacao.TransporteOrdemCarga
import wms.backend.reconferencia.ReconferenciaService
import wms.backend.separacao.SeparacaoService
import wms.backend.tarefas.StatusOperacional
import wms.backend.tarefas.TarefasRepository
import wms.backend.tenancy.TenantRepository
import wms.backend.tipooperacao.TipoOperacaoRepository
import wms.backend.tipooperacao.TipoOperacaoSyncService
import wms.backend.tipooperacao.TopDestinoDto
import wms.backend.usuarios.UsuariosRepository
import java.util.UUID

/**
 * Fechamento da Ordem de Carga (usuário, 08/10/2026): a nota NÃO sai pedido a pedido — sai no fechamento da OC.
 * "Fechar OC" = (1) fatura cada pedido da OC na sua TOP de destino, (2) confirma as notas (CACSP.confirmarNota,
 * dentro do SeparacaoService.faturar) e (3) fecha a OC no Sankhya — só se TODOS os pedidos saíram com nota.
 * Fechar no Sankhya = TGFORD.SITUACAO 'A' → 'F' (usuário, 08/10/2026), pela entidade OrdemCarga (saveRecord),
 * só na empresa da OC (chave ORDEMCARGA + CODEMP; o número repete entre empresas — ver [EmpresaDaOc]).
 *
 * TOP de destino por pedido, automática: parceiro com TGFPAR.CODTIPPARC = 10401002 é NFC-e (regra da Negri);
 * NFC-e vai pro destino da TOP do pedido cuja descrição tem "NFC", NF-e pro que tem "NF-E"/"NFE" (ex.: 1001 →
 * 1102 VENDA - NFC-E / 1101 VENDA NF-E). Sem exatamente um destino do tipo, o pedido fica "TOP não definida".
 *
 * Falha num pedido não para os outros; a OC só fecha com todos ok ("Tentar de novo" refaz só o que faltou —
 * pedido já faturado e confirmado sai sozinho, porque a sessão dele deixa de estar "aguardando nota").
 */
@Serializable
data class FechamentoPedidoDto(
    val nunota: Long,
    val numeroNota: Long? = null,
    val cliente: String? = null,
    /** true = NFC-e (parceiro CODTIPPARC 10401002); false = NF-e. Null = não deu pra consultar. */
    val nfce: Boolean? = null,
    val codTipOper: Int? = null,
    val descricaoTop: String? = null,
    /** faturar | pronto (já tem nota confirmada / CCO sem faturamento) | bloqueado */
    val situacao: String,
    val motivo: String? = null,
    /** Preenchidos depois do fechamento. */
    val notasGeradas: List<Long> = emptyList(),
    /** Número da NF + situação ("60708 · Aprovada") de cada nota do pedido — o que o usuário reconhece. */
    val numerosNotas: List<String> = emptyList(),
    val ok: Boolean? = null,
    val erro: String? = null,
)

@Serializable
data class FechamentoOcDto(
    val oc: Long,
    /** Empresa da OC (TGFORD.CODEMP): o número da OC repete entre empresas (Matriz 1 × Filial 2, 21/12/2026). */
    val codemp: Int? = null,
    val pedidos: List<FechamentoPedidoDto>,
    /** Todos conferidos e carregados, e todo pedido a faturar com TOP definida. */
    val podeFechar: Boolean,
    val ocFechada: Boolean = false,
    val mensagem: String? = null,
)

/** Progresso da emissão (Fechar OC / Gerar nota) — a tela consulta enquanto o POST não volta. */
@Serializable
data class ProgressoEmissaoDto(
    /** faturando | fechando | null (nada em andamento) */
    val fase: String? = null,
    val feitos: Int = 0,
    val total: Int = 0,
    /** Pedido sendo faturado agora ("65326 — PIZZARIA TRIUNFO"). */
    val atual: String? = null,
)

/** Em memória, por chave "oc:2:333" (empresa:OC) / "pedido:65528". */
object ProgressoEmissao {
    private val estados = java.util.concurrent.ConcurrentHashMap<String, ProgressoEmissaoDto>()
    fun atualizar(chave: String, estado: ProgressoEmissaoDto) { estados[chave] = estado }
    fun limpar(chave: String) { estados.remove(chave) }
    fun obter(chave: String): ProgressoEmissaoDto = estados[chave] ?: ProgressoEmissaoDto()

    fun chaveOc(codemp: Int, oc: Long) = "oc:$codemp:$oc"

    /** Tela sem a empresa (versão antiga em cache): o fechamento em andamento dessa OC em qualquer empresa. */
    fun obterOc(oc: Long, codemp: Int?): ProgressoEmissaoDto =
        if (codemp != null) obter(chaveOc(codemp, oc))
        else estados.entries.firstOrNull { it.key.startsWith("oc:") && it.key.endsWith(":$oc") }?.value ?: ProgressoEmissaoDto()
}

/** O número da OC existe em mais de uma empresa e a chamada não disse qual (409 na rota). */
class OcAmbiguaException(message: String) : Exception(message)

/** OC de empresa que o usuário não vê (acesso por empresa, V80) — 404 na rota. */
class OcSemAcessoException(message: String) : Exception(message)

/**
 * Empresa da OC quando a tela não informa (OC = TGFORD, chave CODEMP + ORDEMCARGA; o número repete entre
 * empresas). [linhas] = (CODEMP, SITUACAO) das TGFORD com o número: uma só → ela; várias → a única aberta.
 * Null = não dá pra escolher (nenhuma, ou mais de uma aberta / todas fechadas).
 */
object EmpresaDaOc {
    fun escolher(linhas: List<Pair<Int, String>>): Int? {
        val empresas = linhas.distinctBy { it.first }
        if (empresas.size == 1) return empresas.single().first
        return empresas.filter { it.second != "F" }.singleOrNull()?.first
    }

    /** Filtro SQL (TGFCAB [alias]) da empresa da OC: NVL(TGFEMP.CODEMPOC, CODEMP), como o Sankhya grava a TGFORD. */
    fun filtroSql(alias: String, codemp: Int?): String =
        if (codemp == null) ""
        else " AND NVL((SELECT EOC.CODEMPOC FROM TGFEMP EOC WHERE EOC.CODEMP = $alias.CODEMP), $alias.CODEMP) = $codemp"

    /** [permitidas] = empresas do usuário (null = todas): OC de outra empresa é tratada como inexistente. */
    suspend fun resolver(tenantSlug: String, oc: Long, codemp: Int?, permitidas: Set<Int>? = null): Int {
        if (codemp != null) {
            if (permitidas != null && codemp !in permitidas) throw OcSemAcessoException("OC $oc não encontrada")
            return codemp
        }
        val linhas = SankhyaDbExplorerClient.executarQuery(
            tenantSlug, "SELECT CODEMP, NVL(SITUACAO, 'A') AS SITUACAO FROM TGFORD WHERE ORDEMCARGA = $oc",
        ).mapNotNull { r -> r["CODEMP"]?.toBigDecimalOrNull()?.toInt()?.let { it to (r["SITUACAO"]?.trim() ?: "A") } }
            .filter { permitidas == null || it.first in permitidas }
        if (linhas.isEmpty() && permitidas != null) throw OcSemAcessoException("OC $oc não encontrada")
        return escolher(linhas) ?: throw OcAmbiguaException(
            if (linhas.isEmpty()) "OC $oc não encontrada no Sankhya"
            else "A OC $oc existe em mais de uma empresa (${linhas.joinToString { it.first.toString() }}): atualize a página e tente de novo",
        )
    }
}

/** Já tem emissão rodando pra esta OC/pedido (outro clique ou aparelho) — a tela acompanha o progresso. */
class EmissaoEmAndamentoException(message: String) : Exception(message)

@Serializable
data class EmissaoEmAndamentoDto(val erro: String, val emAndamento: Boolean = true)

object FechamentoOcService {
    /** Uma emissão por OC/pedido de cada vez (OC 338, 09/10/2026: 4 "Fechar OC" simultâneos da mesma OC). */
    private val travas = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()

    private suspend fun <T> comTrava(chave: String, descricao: String, bloco: suspend () -> T): T {
        val trava = travas.computeIfAbsent(chave) { kotlinx.coroutines.sync.Mutex() }
        if (!trava.tryLock()) throw EmissaoEmAndamentoException("$descricao já está sendo processada (outro clique ou aparelho) — aguarde terminar")
        try {
            return bloco()
        } finally {
            trava.unlock()
        }
    }

    private const val CODTIPPARC_NFCE = 10401002L
    private val CONFERIDA = setOf(
        StatusOperacional.CONCLUIDO.codigo, StatusOperacional.CONCLUIDO_DIVERGENTE.codigo,
        StatusOperacional.RECONTAGEM_CONCLUIDA.codigo, StatusOperacional.RECONTAGEM_CONCLUIDA_DIVERGENTE.codigo,
    )

    /** NUNOTA -> é NFC-e (parceiro do tipo 10401002), numa consulta só. */
    suspend fun nfcePorNunota(tenantSlug: String, nunotas: Collection<Long>): Map<Long, Boolean> {
        if (nunotas.isEmpty()) return emptyMap()
        return SankhyaDbExplorerClient.executarQuery(
            tenantSlug,
            "SELECT C.NUNOTA, CASE WHEN EXISTS (SELECT 1 FROM TGFPAR PAR WHERE PAR.CODPARC = C.CODPARC " +
                "AND PAR.CODTIPPARC = $CODTIPPARC_NFCE) THEN 'S' ELSE 'N' END AS NFCE " +
                "FROM TGFCAB C WHERE C.NUNOTA IN (${nunotas.joinToString()})",
        ).mapNotNull { r -> r["NUNOTA"]?.toBigDecimalOrNull()?.toLong()?.let { it to (r["NFCE"]?.trim() == "S") } }.toMap()
    }

    /** Destino NFC-e = descrição com "NFC"; NF-e = descrição com "NF-E"/"NFE" e sem "NFC". Null se não houver exatamente um. */
    fun escolherTop(destinos: List<TopDestinoDto>, nfce: Boolean): TopDestinoDto? {
        val norm = { d: TopDestinoDto -> d.descricao.uppercase().replace(" ", "") }
        val candidatos = if (nfce) destinos.filter { "NFC" in norm(it) }
        else destinos.filter { ("NF-E" in norm(it) || "NFE" in norm(it)) && "NFC" !in norm(it) }
        return candidatos.singleOrNull()
    }

    private suspend fun destinos(tenantSlug: String, tenantId: UUID, topOrigem: Int): List<TopDestinoDto> =
        withContext(Dispatchers.IO) { TipoOperacaoRepository.destinosDe(tenantId, topOrigem) }
            .ifEmpty { TipoOperacaoSyncService.buscarDestinos(tenantSlug, listOf(topOrigem))[topOrigem].orEmpty() }

    /** Pedido de venda da OC como está no Sankhya agora (fonte da verdade do fechamento). */
    private data class PedidoOc(
        val nunota: Long, val numNota: Long?, val cliente: String?, val codTipOper: Int?, val nfce: Boolean,
        val statusConf: String?, val liberacoesPendentes: Int, val notas: List<Long>, val notasSemConfirmar: List<Long>,
        val numerosNotas: List<String> = emptyList(),
        val ordemCarga: Long? = null,
        /** Itens no pedido (TGFITE). 0 = zerado por corte total (nada separado) — não tem nota a gerar. */
        val itens: Int = 1,
        /** FOB (ou vazio) + sem transportadora + VLRFRETE <> 0: o Sankhya recusa a confirmação (VerificacoesFreteCIF). */
        val vlrFreteFobSemTransp: java.math.BigDecimal? = null,
    )

    private suspend fun pedidosDaOc(tenantSlug: String, oc: Long, codemp: Int): List<PedidoOc> =
        pedidosVenda(tenantSlug, "C.ORDEMCARGA = $oc" + EmpresaDaOc.filtroSql("C", codemp))

    /** Pedidos de venda (TIPMOV 'P') que atendem [filtro] (SQL sobre TGFCAB C), com conferência, notas e NF-e/NFC-e. */
    private suspend fun pedidosVenda(tenantSlug: String, filtro: String): List<PedidoOc> {
        val cab = SankhyaDbExplorerClient.executarQuery(
            tenantSlug,
            "SELECT C.NUNOTA, C.NUMNOTA, C.CODTIPOPER, P.NOMEPARC, NVL(C.ORDEMCARGA, 0) AS ORDEMCARGA, " +
                "(SELECT COUNT(*) FROM TGFITE I WHERE I.NUNOTA = C.NUNOTA) AS QTD_ITENS, " +
                "CASE WHEN EXISTS (SELECT 1 FROM TGFPAR PAR WHERE PAR.CODPARC = C.CODPARC AND PAR.CODTIPPARC = $CODTIPPARC_NFCE) THEN 'S' ELSE 'N' END AS NFCE, " +
                "(SELECT F.STATUS FROM TGFCON2 F WHERE F.NUCONF = C.NUCONFATUAL) AS STATUS_CONF, " +
                "(SELECT COUNT(*) FROM TSILIB L WHERE L.NUCHAVE = C.NUCONFATUAL AND L.TABELA = 'TGFCOI2' AND L.EVENTO = 64 AND L.DHLIB IS NULL) AS LIB_PEND, " +
                "CASE WHEN (C.CIF_FOB IS NULL OR C.CIF_FOB = 'F') AND NVL(C.CODPARCTRANSP, 0) = 0 AND NVL(C.VLRFRETE, 0) <> 0 " +
                "THEN C.VLRFRETE END AS FRETE_FOB_SEM_TRANSP " +
                "FROM TGFCAB C JOIN TGFPAR P ON P.CODPARC = C.CODPARC WHERE $filtro AND C.TIPMOV = 'P'",
        )
        if (cab.isEmpty()) return emptyList()
        val nunotas = cab.mapNotNull { it["NUNOTA"]?.toBigDecimalOrNull()?.toLong() }
        val notas = SankhyaDbExplorerClient.executarQuery(
            tenantSlug,
            "SELECT DISTINCT V.NUNOTAORIG, V.NUNOTA, N.STATUSNOTA, N.NUMNOTA, N.STATUSNFE FROM TGFVAR V JOIN TGFCAB N ON N.NUNOTA = V.NUNOTA " +
                "WHERE V.NUNOTAORIG IN (${nunotas.joinToString()}) AND V.NUNOTA <> V.NUNOTAORIG",
        ).mapNotNull { r ->
            val orig = r["NUNOTAORIG"]?.toBigDecimalOrNull()?.toLong() ?: return@mapNotNull null
            val nota = r["NUNOTA"]?.toBigDecimalOrNull()?.toLong() ?: return@mapNotNull null
            NotaDoPedido(orig, nota, r["STATUSNOTA"]?.trim() == "L", rotuloNota(r["NUMNOTA"], r["STATUSNFE"], r["STATUSNOTA"]))
        }.groupBy { it.orig }
        return cab.mapNotNull { r ->
            val nunota = r["NUNOTA"]?.toBigDecimalOrNull()?.toLong() ?: return@mapNotNull null
            val n = notas[nunota].orEmpty()
            PedidoOc(
                nunota = nunota,
                numNota = r["NUMNOTA"]?.toBigDecimalOrNull()?.toLong(),
                cliente = r["NOMEPARC"]?.trim(),
                codTipOper = r["CODTIPOPER"]?.toBigDecimalOrNull()?.toInt(),
                nfce = r["NFCE"]?.trim() == "S",
                statusConf = r["STATUS_CONF"]?.trim()?.takeIf { it.isNotEmpty() },
                liberacoesPendentes = r["LIB_PEND"]?.toBigDecimalOrNull()?.toInt() ?: 0,
                notas = n.map { it.nunota }.distinct().sorted(),
                notasSemConfirmar = n.filter { !it.confirmada }.map { it.nunota }.distinct().sorted(),
                numerosNotas = n.sortedBy { it.nunota }.map { it.rotulo }.distinct(),
                ordemCarga = r["ORDEMCARGA"]?.toBigDecimalOrNull()?.toLong()?.takeIf { it > 0 },
                itens = r["QTD_ITENS"]?.toBigDecimalOrNull()?.toInt() ?: 1,
                vlrFreteFobSemTransp = r["FRETE_FOB_SEM_TRANSP"]?.toBigDecimalOrNull()?.takeIf { it.signum() != 0 },
            )
        }.sortedBy { it.cliente ?: "" }
    }

    private data class NotaDoPedido(val orig: Long, val nunota: Long, val confirmada: Boolean, val rotulo: String)

    /** "60708 · Aprovada" — número da NF + situação no Sankhya (rótulos do STATUSNFE). */
    private fun rotuloNota(numero: String?, statusNfe: String?, statusNota: String?): String {
        val situacao = when (statusNfe?.trim()) {
            "A" -> "Aprovada"; "R" -> "Rejeitada pela SEFAZ"; "D" -> "Denegada pela SEFAZ"; "V" -> "Com erro de validação"
            "E" -> "Aguardando Autorização"; "I" -> "Enviada"; "P" -> "Pendente de Retorno"
            else -> if (statusNota?.trim() == "L") "Confirmada" else "Não confirmada"
        }
        val num = numero?.trim()?.takeIf { it.isNotEmpty() && it != "0" } ?: "sem número"
        return "$num · $situacao"
    }

    private suspend fun numerosDasNotas(tenantSlug: String, notas: List<Long>): List<String> =
        if (notas.isEmpty()) emptyList() else runCatching {
            SankhyaDbExplorerClient.executarQuery(
                tenantSlug,
                "SELECT NUNOTA, NUMNOTA, STATUSNFE, STATUSNOTA FROM TGFCAB WHERE NUNOTA IN (${notas.joinToString()}) ORDER BY NUNOTA",
            ).map { rotuloNota(it["NUMNOTA"], it["STATUSNFE"], it["STATUSNOTA"]) }
        }.getOrDefault(emptyList())

    private val STATUS_CONF_FINALIZADA = setOf("F", "D", "RF", "RD")

    /**
     * Prévia do fechamento — TODO pedido de venda da OC no Sankhya (inclusive conferido fora do WMS), independente
     * da CCO (usuário, 08/10/2026: OC 333 fechou sem faturar porque a regra antiga dependia de FATAOCONCLUIR):
     * já com nota confirmada = pronto; senão fatura (ou só confirma) na TOP NF-e/NFC-e do parceiro.
     */
    suspend fun previa(tenantSlug: String, tenantId: UUID, oc: Long, codempInformada: Int? = null, permitidas: Set<Int>? = null): FechamentoOcDto {
        val codemp = EmpresaDaOc.resolver(tenantSlug, oc, codempInformada, permitidas)
        val pedidos = pedidosDaOc(tenantSlug, oc, codemp)
        if (pedidos.isEmpty()) return FechamentoOcDto(oc, codemp, emptyList(), podeFechar = false, mensagem = "nenhum pedido de venda na OC $oc no Sankhya")
        val itens = avaliar(tenantSlug, tenantId, pedidos)
        // OC já fechada no Sankhya: a prévia vira só consulta ("Ver notas da OC") — a tela não oferece fechar de novo.
        val fechada = runCatching {
            SankhyaDbExplorerClient.executarQuery(
                tenantSlug, "SELECT COUNT(*) AS QTD FROM TGFORD WHERE ORDEMCARGA = $oc AND CODEMP = $codemp AND NVL(SITUACAO, 'A') <> 'F'",
            ).firstOrNull()?.get("QTD")?.toBigDecimalOrNull()?.toInt() == 0
        }.getOrDefault(false)
        return FechamentoOcDto(oc, codemp, itens, podeFechar = !fechada && itens.none { it.situacao == "bloqueado" }, ocFechada = fechada)
    }

    /** Situação de cada pedido pro faturamento: pronto (já tem nota confirmada) · faturar (TOP automática) · bloqueado. */
    private suspend fun avaliar(tenantSlug: String, tenantId: UUID, pedidos: List<PedidoOc>): List<FechamentoPedidoDto> {
        val carregamento = withContext(Dispatchers.IO) { ReconferenciaService.resumoCarregamento(tenantId, pedidos.map { it.nunota }, 7) }
        val destinosPorTop = pedidos.mapNotNull { it.codTipOper }.distinct().associateWith { destinos(tenantSlug, tenantId, it) }

        val itens = pedidos.map { p ->
            val base = FechamentoPedidoDto(
                nunota = p.nunota, numeroNota = p.numNota, cliente = p.cliente, nfce = p.nfce, situacao = "pronto",
                notasGeradas = p.notas, numerosNotas = p.numerosNotas,
            )
            val c = carregamento[p.nunota]
            when {
                p.notas.isNotEmpty() && p.notasSemConfirmar.isEmpty() -> base
                // Zerado por corte total (conferiu 0 porque não tinha o que separar — pedido 65777, 09/10/2026):
                // não há nota a gerar e não pode segurar o fechamento da OC.
                p.itens == 0 && p.notas.isEmpty() -> base.copy(motivo = "sem itens (corte total) — sem nota")
                p.statusConf == "C" || p.liberacoesPendentes > 0 -> base.copy(situacao = "bloqueado", motivo = "corte aguardando liberação")
                p.statusConf !in STATUS_CONF_FINALIZADA && p.notas.isEmpty() ->
                    base.copy(situacao = "bloqueado", motivo = if (p.statusConf == null) "não conferido" else "conferência não finalizada (${p.statusConf})")
                // Antes de faturar: a confirmação seria recusada pelo Sankhya (VerificacoesFreteCIF) — avisa já na prévia
                // em vez de gerar a nota e deixá-la parada (notas 97846…97861, 05/12/2026).
                p.vlrFreteFobSemTransp != null && p.notas.isEmpty() -> base.copy(
                    situacao = "bloqueado",
                    motivo = "frete FOB de R$ ${"%.2f".format(java.util.Locale("pt", "BR"), p.vlrFreteFobSemTransp)} sem transportadora — " +
                        "informe a transportadora no pedido (ou troque para CIF, ou zere o frete)",
                )
                c != null && c.carregados < c.total -> base.copy(situacao = "bloqueado", motivo = "falta carregar ${c.total - c.carregados} item(ns)")
                else -> {
                    val top = p.codTipOper?.let { escolherTop(destinosPorTop[it].orEmpty(), p.nfce) }
                    if (top == null) base.copy(situacao = "bloqueado", motivo = "TOP de destino ${if (p.nfce) "NFC-e" else "NF-e"} não definida para a TOP ${p.codTipOper ?: "?"}")
                    else base.copy(codTipOper = top.codtop, descricaoTop = top.descricao, situacao = "faturar",
                        motivo = if (c == null) "conferido fora do WMS (sem registro de carregamento)" else null)
                }
            }
        }
        return itens
    }

    /**
     * Fatura + confirma os pedidos "faturar" da OC TODOS AO MESMO TEMPO (decisão do usuário, 10/11/2026), sem retry —
     * falha num não para os outros. O Sankhya não tem confirmação em lote no serviço (CACSP só tem confirmarNota, uma
     * nota por chamada; o "confirmar em lote" da Central de Notas também vai uma a uma) e cada pedido leva ~8 s
     * (faturar ~2,5 s + confirmar/liberar/confirmar ~5 s): em paralelo a OC sai no tempo do pedido mais lento. A
     * numeração da NF é garantida pelo Sankhya (ver comentário de [PARALELO_FECHAMENTO]). Cada pedido continua com a
     * própria trava (SeparacaoService.faturarPedido) — o mesmo pedido nunca fatura duas vezes junto.
     * WMS_FECHAMENTO_PARALELO limita (ex.: 1 = um por vez, como até 10/11/2026); sem a variável, sem limite.
     */
    private val PARALELO_FECHAMENTO: Int = System.getenv("WMS_FECHAMENTO_PARALELO")?.toIntOrNull()?.coerceAtLeast(1) ?: Int.MAX_VALUE

    private suspend fun faturarItens(
        tenantSlug: String,
        tenantId: UUID,
        itens: List<FechamentoPedidoDto>,
        contexto: String,
        chaveProgresso: String,
    ): List<FechamentoPedidoDto> {
        val total = itens.count { it.situacao == "faturar" }
        val feitos = java.util.concurrent.atomic.AtomicInteger(0)
        val emAndamento = java.util.concurrent.ConcurrentHashMap<Long, String>()
        fun progresso() = ProgressoEmissao.atualizar(
            chaveProgresso,
            ProgressoEmissaoDto("faturando", feitos.get(), total, emAndamento.values.sorted().joinToString(" · ").ifEmpty { null }),
        )
        val limite = kotlinx.coroutines.sync.Semaphore(PARALELO_FECHAMENTO)
        return kotlinx.coroutines.coroutineScope {
            itens.map { p ->
                async {
                    if (p.situacao != "faturar") return@async p
                    limite.withPermit {
                        emAndamento[p.nunota] = "${p.nunota}${p.cliente?.let { " — $it" } ?: ""}"
                        progresso()
                        val r = runCatching { SeparacaoService.faturarPedido(tenantSlug, tenantId, p.nunota, p.codTipOper!!) }.fold(
                            onSuccess = { (notas, aviso) ->
                                p.copy(notasGeradas = notas, numerosNotas = numerosDasNotas(tenantSlug, notas), ok = aviso == null && notas.isNotEmpty(), erro = MensagemOperador.erroSankhya(aviso))
                            },
                            onFailure = { e ->
                                println("AVISO: $contexto — faturar nunota ${p.nunota} TOP ${p.codTipOper} falhou: ${e.message}")
                                p.copy(ok = false, erro = MensagemOperador.erroSankhya(e.message ?: "falha ao faturar no Sankhya"))
                            },
                        )
                        emAndamento.remove(p.nunota)
                        feitos.incrementAndGet()
                        progresso()
                        r
                    }
                }
            }.awaitAll()
        }
    }

    /**
     * Pedido SEM OC (retira/express): mesma lógica do Fechar OC (usuário, 08/10/2026) — TOP automática pelo
     * parceiro (NF-e/NFC-e), fatura e confirma num toque, independente da CCO. Devolve no formato do fechamento (oc = 0).
     */
    suspend fun previaPedido(tenantSlug: String, tenantId: UUID, nunota: Long): FechamentoOcDto {
        val pedidos = pedidosVenda(tenantSlug, "C.NUNOTA = $nunota")
        if (pedidos.isEmpty()) return FechamentoOcDto(0, pedidos = emptyList(), podeFechar = false, mensagem = "pedido $nunota não encontrado no Sankhya")
        // Pedido COM OC não fatura avulso — a nota dele sai no "Fechar OC" (usuário, 09/10/2026: pedido 65752 abriu
        // o "Gerar nota" porque a tela perdeu a OC num F5). Trava aqui, independente da tela.
        pedidos.first().ordemCarga?.let { oc ->
            val p = pedidos.first()
            return FechamentoOcDto(
                0,
                pedidos = listOf(FechamentoPedidoDto(nunota = p.nunota, numeroNota = p.numNota, cliente = p.cliente, nfce = p.nfce, situacao = "bloqueado",
                    motivo = "pedido da OC $oc — a nota sai no \"Fechar OC\"")),
                podeFechar = false,
                mensagem = "Este pedido é da OC $oc: a nota é gerada no \"Fechar OC\", com os demais pedidos da carga.",
            )
        }
        val itens = avaliar(tenantSlug, tenantId, pedidos)
        return FechamentoOcDto(0, pedidos = itens, podeFechar = itens.none { it.situacao == "bloqueado" })
    }

    suspend fun faturarPedidoAvulso(tenantSlug: String, tenantId: UUID, nunota: Long): FechamentoOcDto =
        comTrava("pedido:$nunota", "A nota do pedido $nunota") { faturarPedidoAvulsoSemTrava(tenantSlug, tenantId, nunota) }

    private suspend fun faturarPedidoAvulsoSemTrava(tenantSlug: String, tenantId: UUID, nunota: Long): FechamentoOcDto {
        val previa = previaPedido(tenantSlug, tenantId, nunota)
        if (!previa.podeFechar) return previa.copy(mensagem = "pedido bloqueado — resolva antes de gerar a nota")
        val chave = "pedido:$nunota"
        val resultado = try {
            faturarItens(tenantSlug, tenantId, previa.pedidos, "nota do pedido $nunota", chave)
        } finally {
            ProgressoEmissao.limpar(chave)
        }
        val falha = resultado.any { it.ok == false }
        return previa.copy(
            pedidos = resultado,
            mensagem = if (falha) "A nota não saiu — veja o motivo e tente de novo." else "Nota faturada e confirmada.",
        )
    }

    /**
     * Fecha a OC: fatura + confirma cada pedido "faturar" (um por vez, sem retry — faturar não é idempotente) e, com
     * todos ok, fecha a OC no Sankhya. TRAVA FINAL: antes de fechar, relê no Sankhya — todo pedido da OC precisa ter
     * nota confirmada; senão a OC NÃO fecha.
     */
    suspend fun fechar(
        tenantSlug: String, tenantId: UUID, oc: Long, fechadoPor: String? = null, codempInformada: Int? = null, permitidas: Set<Int>? = null,
    ): FechamentoOcDto {
        val codemp = EmpresaDaOc.resolver(tenantSlug, oc, codempInformada, permitidas)
        val chave = ProgressoEmissao.chaveOc(codemp, oc)
        return comTrava(chave, "O fechamento da OC $oc") {
            try {
                fecharComProgresso(tenantSlug, tenantId, oc, codemp, chave, fechadoPor)
            } finally {
                ProgressoEmissao.limpar(chave)
            }
        }
    }

    private suspend fun fecharComProgresso(
        tenantSlug: String, tenantId: UUID, oc: Long, codemp: Int, chave: String, fechadoPor: String?,
    ): FechamentoOcDto {
        val previa = previa(tenantSlug, tenantId, oc, codemp)
        if (!previa.podeFechar) return previa.copy(mensagem = "há pedidos bloqueados — resolva antes de fechar a OC")

        val resultado = faturarItens(tenantSlug, tenantId, previa.pedidos, "fechamento OC $oc (empresa $codemp)", chave)
        val falhas = resultado.count { it.ok == false }
        if (falhas > 0) {
            return previa.copy(pedidos = resultado, mensagem = "$falhas pedido(s) sem nota — a OC não foi fechada. Corrija e tente de novo.")
        }

        // Trava final: a OC só fecha se TODO pedido dela tiver nota confirmada no Sankhya.
        val semNota = pedidosDaOc(tenantSlug, oc, codemp)
            .filter { it.itens > 0 || it.notas.isNotEmpty() } // zerado por corte total não tem nota a exigir
            .filter { it.notas.isEmpty() || it.notasSemConfirmar.isNotEmpty() }
        if (semNota.isNotEmpty()) {
            println("AVISO: fechamento OC $oc — trava final: sem nota confirmada ${semNota.map { it.nunota }}; OC não fechada")
            return previa.copy(
                pedidos = resultado,
                mensagem = "A OC não foi fechada: pedido(s) ${semNota.joinToString { it.nunota.toString() }} ainda sem nota confirmada no Sankhya.",
            )
        }

        // (3) Fecha a OC no Sankhya (TGFORD.SITUACAO = 'F').
        val faturados = resultado.count { it.situacao == "faturar" }
        ProgressoEmissao.atualizar(chave, ProgressoEmissaoDto("fechando", faturados, faturados, null))
        return runCatching { fecharNoSankhya(tenantSlug, tenantId, oc, codemp) }.fold(
            onSuccess = {
                // Impressão automática (romaneio + DANFEs): o worker espera a SEFAZ e o agente local imprime.
                // O job de "fechamento" também é o registro da saída da OC (tela Cargas: hora e quem fechou).
                runCatching { ImpressaoOcRepository.enfileirar(tenantId, oc, "fechamento", fechadoPor, codemp = codemp) }
                    .onFailure { e -> println("AVISO: fechamento OC $oc — não enfileirou a impressão: ${e.message}") }
                previa.copy(pedidos = resultado, ocFechada = true, mensagem = "Notas faturadas e confirmadas e OC $oc fechada no Sankhya.")
            },
            onFailure = { e ->
                println("AVISO: fechamento OC $oc — notas ok, mas fechar a TGFORD falhou: ${e.message}")
                previa.copy(pedidos = resultado, mensagem = "Notas faturadas e confirmadas, mas o Sankhya não fechou a OC $oc (${e.message}). Tente de novo.")
            },
        )
    }

    /**
     * TGFORD.SITUACAO = 'F' só na OC da empresa [codemp] (antes fechava o número em toda empresa — a OC 70 da
     * Filial fecharia uma OC 70 aberta da Matriz, 21/12/2026); confere lendo de volta.
     */
    private suspend fun fecharNoSankhya(tenantSlug: String, tenantId: UUID, oc: Long, codemp: Int) {
        val abertas = SankhyaDbExplorerClient.executarQuery(
            tenantSlug,
            "SELECT COUNT(*) AS QTD FROM TGFORD WHERE ORDEMCARGA = $oc AND CODEMP = $codemp AND NVL(SITUACAO, 'A') <> 'F'",
        ).firstOrNull()?.get("QTD")?.toBigDecimalOrNull()?.toInt() ?: 0
        if (abertas > 0) {
            SankhyaSpClient.chamarRaw(
                tenantSlug, "CRUDServiceProvider.saveRecord", "mge",
                buildJsonObject {
                    putJsonObject("dataSet") {
                        put("rootEntity", "OrdemCarga")
                        put("includePresentationFields", "N")
                        putJsonObject("dataRow") {
                            putJsonObject("localFields") { putJsonObject("SITUACAO") { put("\$", "F") } }
                            putJsonObject("key") {
                                putJsonObject("CODEMP") { put("\$", codemp.toString()) }
                                putJsonObject("ORDEMCARGA") { put("\$", oc.toString()) }
                            }
                        }
                        putJsonObject("entity") { putJsonObject("fieldset") { put("list", "CODEMP,ORDEMCARGA,SITUACAO") } }
                    }
                },
                retentar = false,
            )
        }
        val aindaAbertas = SankhyaDbExplorerClient.executarQuery(
            tenantSlug,
            "SELECT COUNT(*) AS QTD FROM TGFORD WHERE ORDEMCARGA = $oc AND CODEMP = $codemp AND NVL(SITUACAO, 'A') <> 'F'",
        ).firstOrNull()?.get("QTD")?.toBigDecimalOrNull()?.toInt() ?: 0
        if (aindaAbertas > 0) throw IllegalStateException("a OC continua aberta no Sankhya")
        // Antes invalidava o cache: até o próximo sync a fila ficava sem a situação e mostrava "Fechar OC" de novo.
        TransporteOrdemCarga.marcarSituacao(tenantId, oc, codemp, "F")
        println("INFO: OC $oc fechada no Sankhya (TGFORD.SITUACAO = 'F', empresa $codemp)")
    }
}

fun Route.fechamentoOcRoutes() {
    route("/api/pedidos/{nunota}/nota") {
        /** Prévia da nota do pedido sem OC: NF-e/NFC-e, TOP automática e bloqueios. */
        get {
            val claims = call.exigirAuth() ?: return@get
            val nunota = call.parameters["nunota"]?.toLongOrNull()
                ?: return@get call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "pedido inválido"))
            val slug = TenantRepository.buscarPorId(claims.tenantId)?.slug
                ?: return@get call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant não encontrado"))
            try {
                call.respond(FechamentoOcService.previaPedido(slug, claims.tenantId, nunota))
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to (e.message ?: "falha ao consultar o Sankhya")))
            }
        }

        /** Progresso da emissão em andamento (a tela consulta enquanto o POST não volta). */
        get("/progresso") {
            call.exigirAuth() ?: return@get
            val nunota = call.parameters["nunota"]?.toLongOrNull()
                ?: return@get call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "pedido inválido"))
            call.respond(ProgressoEmissao.obter("pedido:$nunota"))
        }

        /** Fatura + confirma o pedido sem OC na TOP automática. */
        post {
            val claims = call.exigirAuth() ?: return@post
            val nunota = call.parameters["nunota"]?.toLongOrNull()
                ?: return@post call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "pedido inválido"))
            val slug = TenantRepository.buscarPorId(claims.tenantId)?.slug
                ?: return@post call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant não encontrado"))
            try {
                call.respond(FechamentoOcService.faturarPedidoAvulso(slug, claims.tenantId, nunota))
            } catch (e: EmissaoEmAndamentoException) {
                call.respond(HttpStatusCode.Conflict, EmissaoEmAndamentoDto(erro = e.message ?: "emissão em andamento"))
            } catch (e: Exception) {
                println("AVISO: nota do pedido $nunota falhou: ${e.message}")
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to (e.message ?: "falha ao gerar a nota")))
            }
        }
    }

    route("/api/ordens-carga/{oc}") {
        /** Prévia do "Fechar OC": pedidos, NF-e/NFC-e, TOP de destino e bloqueios. */
        get("/fechamento") {
            val claims = call.exigirAuth() ?: return@get
            val oc = call.parameters["oc"]?.toLongOrNull()
                ?: return@get call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "OC inválida"))
            val slug = TenantRepository.buscarPorId(claims.tenantId)?.slug
                ?: return@get call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant não encontrado"))
            val codemp = call.request.queryParameters["codemp"]?.toIntOrNull()
            try {
                call.respond(FechamentoOcService.previa(slug, claims.tenantId, oc, codemp, wms.backend.permissoes.EmpresasAcesso.permitidas(claims)))
            } catch (e: OcSemAcessoException) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to (e.message ?: "OC não encontrada")))
            } catch (e: OcAmbiguaException) {
                call.respond(HttpStatusCode.Conflict, mapOf("erro" to (e.message ?: "OC em mais de uma empresa")))
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to (e.message ?: "falha ao consultar o Sankhya")))
            }
        }

        /** Progresso do fechamento em andamento (a tela consulta enquanto o POST não volta). */
        get("/fechamento/progresso") {
            call.exigirAuth() ?: return@get
            val oc = call.parameters["oc"]?.toLongOrNull()
                ?: return@get call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "OC inválida"))
            call.respond(ProgressoEmissao.obterOc(oc, call.request.queryParameters["codemp"]?.toIntOrNull()))
        }

        /** Fecha a OC: fatura + confirma os pedidos e, com todos ok, fecha no Sankhya. */
        post("/fechar") {
            val claims = call.exigirAuth() ?: return@post
            val oc = call.parameters["oc"]?.toLongOrNull()
                ?: return@post call.respond(HttpStatusCode.BadRequest, mapOf("erro" to "OC inválida"))
            val slug = TenantRepository.buscarPorId(claims.tenantId)?.slug
                ?: return@post call.respond(HttpStatusCode.NotFound, mapOf("erro" to "tenant não encontrado"))
            try {
                val quem = runCatching { UsuariosRepository.buscarPorId(claims.tenantId, claims.userId)?.nome }.getOrNull()
                val codemp = call.request.queryParameters["codemp"]?.toIntOrNull()
                call.respond(FechamentoOcService.fechar(slug, claims.tenantId, oc, quem, codemp, wms.backend.permissoes.EmpresasAcesso.permitidas(claims)))
            } catch (e: EmissaoEmAndamentoException) {
                call.respond(HttpStatusCode.Conflict, EmissaoEmAndamentoDto(erro = e.message ?: "fechamento em andamento"))
            } catch (e: OcSemAcessoException) {
                call.respond(HttpStatusCode.NotFound, mapOf("erro" to (e.message ?: "OC não encontrada")))
            } catch (e: OcAmbiguaException) {
                call.respond(HttpStatusCode.Conflict, mapOf("erro" to (e.message ?: "OC em mais de uma empresa")))
            } catch (e: Exception) {
                println("AVISO: fechamento da OC $oc falhou: ${e.message}")
                call.respond(HttpStatusCode.BadGateway, mapOf("erro" to (e.message ?: "falha ao fechar a OC")))
            }
        }
    }
}
