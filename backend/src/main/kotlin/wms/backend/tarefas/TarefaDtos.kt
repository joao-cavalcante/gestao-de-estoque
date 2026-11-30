package wms.backend.tarefas

import kotlinx.serialization.Serializable

/** Resposta de GET /api/tarefas — lida EXCLUSIVAMENTE da base local, nunca do Sankhya. */
@Serializable
data class TarefaApiDto(
    /** 30/11/2026 — compra: "NA_BALANCA" (item na fila de pesagem) | "AGUARDANDO_LOTE" (contagem encerrada, lote na doca). */
    val etapaRecebimento: String? = null,
    val nunota: Long,
    val tipo: String,
    val statusOperacional: String,
    val statusSankhya: String,
    val numeroNota: Long?,
    val codigoParceiro: String?,
    val nomeParceiro: String?,
    val codigoVendedor: String?,
    val apelidoVendedor: String?,
    val dataMovimento: String?,
    val codigoTipoOperacao: String?,
    val descricaoTipoOperacao: String?,
    /** TGFCAB.ORDEMCARGA — número da ordem/onda de carga (null quando a nota não está numa carga). */
    val ordemCarga: Long? = null,
    /** Motorista e veículo da Ordem de Carga (ver TransporteOrdemCarga) — null sem OC ou ainda não carregado. */
    val motorista: String? = null,
    val placa: String? = null,
    val veiculo: String? = null,
    /** TGFORD.PESOMAX (kg) e DTPREVSAIDA da OC do pedido — ocupação e saída no cabeçalho da OC. */
    val ocPesoMax: Double? = null,
    val ocSaidaPrevista: String? = null,
    /** TGFCAB.AD_TURNOENTREGA — período pra entrega: Negri "D" Diurno | "N" Noturno (TDDOPC, 17/11/2026). */
    val turnoEntrega: String? = null,
    /** TGFCAB.PESOBRUTO (KG) — soma QTDNEG × TGFPRO.PESOBRUTO dos itens. */
    val pesoBruto: Double? = null,
    /** TGFCAB.QTDVOL — volumes previstos (soma das quantidades na unidade de venda; não é caixa física). */
    val volumesPrevistos: Int? = null,
    /** TGFCAB.AD_DHNEG — data/hora do pedido como veio do Sankhya ("dd/MM/yyyy HH:mm:ss"). */
    val pedidoEm: String? = null,
    /** TGFCAB.DTPREVENT — previsão de entrega ("dd/MM/yyyy[ HH:mm:ss]"; na Negri só a data). */
    val previsaoEntrega: String? = null,
    /** TGFCAB.AD_OBSSEP — observação do pedido para a separação/entrega (texto livre). */
    val obsSeparacao: String? = null,
    /** Conferência em curso na Torre (sessão ativa) — null se ninguém abriu o pedido. */
    val andamento: AndamentoDto? = null,
    /** TGFCAB.AD_EXPRESS = 'S'. */
    val express: Boolean = false,
    /** TGFCAB.AD_RETIRA = 'S' (cliente retira). */
    val retira: Boolean = false,
    /** TGFCAB.AD_ENTREGA = 'S'. */
    val entrega: Boolean = false,
    /** Base pro indicador de sincronização já existente na UI ("dados de Xs atrás"). */
    val segundosDesdeSync: Long,
    val pendenteWriteBack: Boolean,
    /** Carregamento (checklist do "Ver conferidos") — só pra nota conferida com OC; null = não se aplica. */
    val carregamento: CarregamentoResumoDto? = null,
    /** V58 — conferida, CCO pede faturamento e a nota ainda não saiu confirmada: card AGUARDANDO NOTA + "Faturar". */
    val notaPendente: wms.backend.aguardandonota.NotaPendenteDto? = null,
    /** TGFORD.SITUACAO = 'F' — OC fechada: os pedidos dela saem da fila. */
    val ordemCargaFechada: Boolean = false,
    /** Nota fiscal gerada a partir do pedido (número + situação no Sankhya) — ver NotasFiscaisPedido. */
    val notaFiscal: NotaFiscalPedidoDto? = null,
    /** Compra: notas de ajuste de peso (entrada/saída) geradas pela Torre de Operação — ver AjustePesoCompra. */
    val ajustesPeso: List<AjustePesoDto>? = null,
    /**
     * TGFCAB.TIPMOV — 'P' pedido de venda, 'C' compra (nota), 'V' venda (nota)... Documento que JÁ É NOTA (C/V) não
     * tem "Gerar nota" nem fechamento por nota (usuário, 10/11/2026).
     */
    val tipMov: String? = null,
    /** TGFCAB.CODEMP / Empresa.NOMEFANTASIA (já no sync) — a Negri opera mais de uma empresa no mesmo Sankhya (coletor, 18/11/2026). */
    val codigoEmpresa: String? = null,
    val nomeEmpresa: String? = null,
)

/** Andamento da conferência: itens conferidos/total, quem está conferindo e desde quando (ISO-8601 UTC). */
@Serializable
data class AndamentoDto(val conferidos: Int, val total: Int, val conferente: String? = null, val desde: String)

/** Pendência de ajuste de peso (tela "Pendências de integração") — ver AjustePesoCompra.pendencias. */
@Serializable
data class PendenciaAjustePesoDto(
    val nunota: Long,
    val numeroNota: Long? = null,
    val fornecedor: String? = null,
    val sentido: String,
    val status: String,
    val tentativas: Int,
    val erro: String? = null,
    val nunotaAjuste: Int? = null,
    val atualizadoEm: String,
)

/** sentido 'E' entrada (a maior) | 'S' saída (a menor); status pendente/criando/cabecalho/confirmado/erro. */
@Serializable
data class AjustePesoDto(val sentido: String, val status: String, val nunotaAjuste: Int? = null, val erro: String? = null)

/**
 * Itens conferidos x carregados (checados) de uma nota, somando as sessões concluídas (recontagem
 * é outra sessão). `sessaoId` = sessão a abrir no checklist (a que ainda tem item a carregar).
 */
@Serializable
data class CarregamentoResumoDto(
    val total: Int,
    val carregados: Int,
    val sessaoId: String?,
)

@Serializable
data class ConcluirTarefaRequest(
    val operador: String,
)

/** Modalidade do pedido (TGFCAB.AD_EXPRESS / AD_RETIRA / AD_ENTREGA = 'S'), lida do mirror local. */
@Serializable
data class ModalidadePedido(
    val express: Boolean = false,
    val retira: Boolean = false,
    val entrega: Boolean = false,
)
