package wms.backend.tarefas

import kotlinx.serialization.Serializable

/** Resposta de GET /api/tarefas — lida EXCLUSIVAMENTE da base local, nunca do Sankhya. */
@Serializable
data class TarefaApiDto(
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
    /** TGFCAB.AD_TURNOENTREGA — período pra entrega: "1" Diurno | "2" Noturno | "9" Qualquer. */
    val turnoEntrega: String? = null,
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
    /** TGFCAB.CODEMP / Empresa.NOMEFANTASIA (já no sync) — acesso por empresa (V80). Mesmo campo do develop. */
    val codigoEmpresa: String? = null,
    val nomeEmpresa: String? = null,
)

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
