package wms.backend.separacao

import kotlinx.serialization.Serializable

@Serializable
data class IniciarSeparacaoRequest(val nunota: Long)

@Serializable
data class VolumeDto(val quantidade: Int)

@Serializable
data class UmaDto(
    val codprod: Int,
    val coduma: Int,
    val descricao: String?,
    val peso: String?,
    val codvol: String?,
    val codbarra: String?,
    val padrao: Boolean,
)

@Serializable
data class DefinirVolumeRequest(val quantidade: Int)

@Serializable
data class SessaoSeparacaoDto(
    val id: String,
    val nunota: Long,
    val status: String,
    val erro: String? = null,
    /** CCO.OBTERQTDBALANCA cru — 'N' (ou ausente) = fluxo de peso desativado pra esta sessão. */
    val obterQtdBalanca: String? = null,
    /** Módulo por-tenant "conferência segmentada" (ver Modulos.kt) — snapshot da sessão; false = conferência normal. */
    val conferenciaSegmentada: Boolean = false,
    /** CCO.FATAOCONCLUIR cru — 'S' = oferecer faturamento (escolha de TOP) após finalizar. */
    val fatAoConcluir: String? = null,
    /** OC ATUAL do pedido (sync + releitura do Sankhya) — a tela não depende da navegação da fila pra saber (F5 perdia). */
    val ordemCarga: Long? = null,
    /** TGFCAB.TIPMOV do documento — 'C' compra / 'V' venda já são notas: sem "gerar nota" (e compra sem etiquetas). */
    val tipMov: String? = null,
    // CCO "Comportamento da interface" cru (V28) — o front gateia painéis com isso.
    // Só 'N' explícito esconde; null/'S'/outro = mostra.
    /** CCO.EXIBIRPROD — painel de pendentes. */
    val exibirProd: String? = null,
    /** CCO.EXIBIRQTD — qtd negociada na lista de pendentes. */
    val exibirQtd: String? = null,
    /** CCO.EXIBIRPRODCONF — painel de conferidos. */
    val exibirProdConf: String? = null,
    /** CCO.EXIBIRQTDCONF — qtd conferida (lista de conferidos + última leitura). */
    val exibirQtdConf: String? = null,
    /** CCO.EXIBIRIMGPROD — painel de imagem / última leitura. */
    val exibirImgProd: String? = null,
    /** CCO.EXIBIRALERTASONORO (V76) — 'N' = sem som nos alertas de divergência; NULL/'S' = com som. */
    val exibirAlertaSonoro: String? = null,
    /** Quem bipou o crachá pra assumir esta conferência (V33) — null = ninguém bipou ainda, tela deve bloquear. */
    val operadorId: String? = null,
    /** Conta logada no navegador quando o crachá foi bipado (V35) — ex.: "Stage1"/"Stage2", pra filtrar depois. */
    val estacaoId: String? = null,
    /** V44 — sessão de recontagem. */
    val recontagem: Boolean = false,
    val volumeBase: Int = 0,
    /**
     * CCO.FORMACAOVOLUMES cru — 'N' não usa, 'S'/'T' registro simplificado
     * (o contador +/- que a tela já tem), 'D' detalhado (não implementado —
     * cai no mesmo requisito do simplificado por ora). null/'N' = sem
     * exigência de volume pra finalizar; qualquer outro valor exige
     * quantidade > 0 antes de liberar o botão de confirmar/concluir etapa.
     */
    val formacaoVolumes: String? = null,
    /**
     * V50 — tolerância de peso (item pesável) desta sessão, em %: quanto pode pesar a mais/a menos
     * sem virar divergência (e ser liberado sozinho no corte). null = sem limite naquele sentido.
     */
    val tolPesoAcimaPct: Double? = null,
    val tolPesoAbaixoPct: Double? = 5.0,
    /** V64 — de onde veio a tolerância: 'nucco' | 'padrao' (NUCCO sem configuração); null = sessão anterior à V64. */
    val tolPesoOrigem: String? = null,
    /** V70 — false = o pop-up de pesagem não pede a quantidade na unidade do pedido (ex.: compra). */
    val pedirQtdComercial: Boolean = true,
)

/** GET /sessoes/{id}/tolerancia-produto — tolerância (%) do cadastro do produto; null = vale a do NUCCO naquele sentido. */
@Serializable
data class ToleranciaProdutoDto(
    val codprod: Int,
    val acimaPct: Double? = null,
    val abaixoPct: Double? = null,
    /** null em acimaPct/abaixoPct com isto true = sem limite naquele sentido (não "vale a da sessão"). */
    val semLimiteAcima: Boolean = false,
    val semLimiteAbaixo: Boolean = false,
)

@Serializable
data class IdentificarOperadorRequest(val crachaoCodigo: String)

/** POST /sessoes/{id}/finalizar — true = "Finalizar divergente" (sem corte, fica 'D'); false/sem corpo = com corte. */
@Serializable
data class FinalizarRequest(val semCorte: Boolean = false)

@Serializable
data class OperadorIdentificadoDto(val nome: String)

@Serializable
data class FinalizarResultadoDto(
    val ok: Boolean = true,
    /** true = ConferenciaSP.cortar deixou a conferência em TGFCON2.STATUS='C' (aguardando liberação de corte). */
    val aguardandoCorte: Boolean = false,
    val nuconf: Int? = null,
    /** 30/11/2026 — compra: contagem encerrada, aguardando o lote dos paletes (o envio ao Sankhya é automático). */
    val aguardandoLote: Boolean = false,
    val mensagem: String? = null,
)

// ─── Conferência por etapa (V29) ────────────────────────────────────────────

@Serializable
data class EtapaSeparacaoDto(
    /** 1 Secos | 2 Resfriados | 3 Congelados. */
    val tipoSeparacao: Int,
    /** 'P' pendente | 'C' concluída. */
    val status: String,
    val concluidaPor: String? = null,
    val concluidaEm: String? = null,
    /** V46 — outra aba/tablet está com esta etapa (lock ativo, dentro dos 10 min) e quem é. */
    val emUso: Boolean = false,
    val emUsoPor: String? = null,
)

@Serializable
data class ConcluirEtapaRequest(
    val tipoSeparacao: Int,
    /** true = concluir a etapa mesmo com item pendente nela (operador confirmou no modal). */
    val manterPendente: Boolean = false,
    /** Última etapa com divergência: true = "Finalizar divergente" (sem corte, fica 'D'); false = "Cortar". */
    val finalizarSemCorte: Boolean = false,
    /**
     * Pin vermelho (divergente) da etapa na fila. null = segue manterPendente (comportamento antigo).
     * false com manterPendente=true = só sobrou pesável a menor DENTRO da tolerância — não é divergência.
     */
    val divergente: Boolean? = null,
    // Sem campo `operador` aqui de propósito — quem concluiu vem do JWT
    // (call.exigirAuth() na rota), nunca do corpo da requisição, senão
    // dava pra forjar a autoria.
)

@Serializable
data class ConcluirEtapaResultadoDto(
    val etapaConcluida: Boolean = true,
    /** true = era a última etapa pendente; a conferência foi finalizada no Sankhya agora. */
    val conferenciaFinalizada: Boolean = false,
    /** Preenchidos só quando conferenciaFinalizada = true (ver FinalizarResultadoDto). */
    val aguardandoCorte: Boolean = false,
    val nuconf: Int? = null,
)

@Serializable
data class EtapaComPendentesDto(val erro: String = "etapa com pendentes", val pendentes: Int)

@Serializable
data class FilaEtapasRequest(val nunotas: List<Long>)

@Serializable
data class FilaEtapasDto(
    /** Tipos de separação PRESENTES na nota (com item). Vazio = nota não segmentada / sem itens. */
    val tipos: List<Int>,
    /** Tipos já concluídos localmente. */
    val concluidos: List<Int>,
    /** Dos concluídos, os que terminaram COM divergência (V48) — chip vermelho. */
    val divergentes: List<Int> = emptyList(),
    /** Progresso por tipo (só tipos que têm sessão local com itens) — pra "Continuar 3/8" no card. */
    val progresso: Map<Int, EtapaProgressoDto> = emptyMap(),
)

@Serializable
data class EtapaProgressoDto(val total: Int, val conferidos: Int)

@Serializable
/** TOP de destino do faturamento (restrição D da TOP do pedido, TGFREP) — [serie] quando a restrição define uma. */
data class TopFaturamentoDto(
    val codTipOper: Int,
    val descricao: String,
    val serie: String? = null,
    /** TOP certa pela regra NF-e/NFC-e do parceiro (ver FechamentoOcService.escolherTop) — o modal já vem com ela marcada. */
    val sugerida: Boolean = false,
)

@Serializable
data class FaturarRequest(val codTipOper: Int, val serie: String? = null)

/**
 * `notasGeradas` = NUNOTA das notas criadas pelo faturamento (TGFVAR), pro operador conferir.
 * `aviso` = nota gerada mas o CACSP.confirmarNota recusou (motivo do Sankhya) — confirmar na Central de Notas.
 */
@Serializable
data class FaturarResponse(val ok: Boolean, val notasGeradas: List<Long>, val aviso: String? = null)

/** 409 do faturamento quando a nota já foi gerada mas não confirmada — a tela troca "Faturar" por "Confirmar nota". */
@Serializable
data class NotaSemConfirmacaoDto(val erro: String, val notas: List<Long>, val confirmarNota: Boolean = true)

@Serializable
data class ConferenciaFinalizadaDto(
    val sessaoId: String,
    val nunota: Long,
    val numeroNota: Long? = null,
    val nomeParceiro: String? = null,
    val descricaoTipoOperacao: String? = null,
    val dataMovimento: String? = null,
    val apelidoVendedor: String? = null,
    val nuconf: Int? = null,
    /** Tem item pesável conferido (peso > 0) — sem isso não há etiqueta de peso a imprimir. */
    val temPesavel: Boolean = false,
    /** Conferência ainda em andamento com etapa(s) concluída(s): imprime só as etapas prontas. */
    val parcial: Boolean = false,
    /** Etapas concluídas (1 Secos | 2 Refrigerado | 3 Congelado). */
    val etapasConcluidas: List<Int> = emptyList(),
    /**
     * Balcão de reimpressão (17/11/2026): quantas etiquetas saem — volumes (mesmo total do "X de Y": soma das etapas
     * ou contador da sessão; na parcial, só as etapas concluídas) e etiquetas de peso (uma por item pesável conferido).
     */
    val qtdVolumes: Int = 0,
    val qtdEtiquetasPeso: Int = 0,
    /** TGFCAB.ORDEMCARGA do pedido (mirror local); null = sem OC. */
    val ordemCarga: Long? = null,
    /** Quando a conferência (ou a última etapa) terminou — ISO-8601 UTC. */
    val finalizadaEm: String? = null,
    /** Quem conferiu (crachá bipado na sessão — separacao_sessoes.operador_id → app.users.nome); null = sem crachá. */
    val conferente: String? = null,
)

@Serializable
data class ConferenciasFinalizadasResponse(
    val itens: List<ConferenciaFinalizadaDto>,
    val total: Int,
    val page: Int,
    val perPage: Int,
)

@Serializable
data class EtiquetaDadosDto(
    val cliente: String,
    val uf: String,
    /** Número da nota com 5 dígitos (zero à esquerda) — mesmo formato do template do projeto base. */
    val numeroNota: String,
    /** NUNOTA completo (sem corte de dígitos) + Ordem de Carga — o que sai impresso hoje ("Nº Único - O.C."). */
    val nunota: Long = 0,
    val ordemCarga: Long? = null,
    /** Motorista e veículo (placa + modelo) da Ordem de Carga — null sem OC. */
    val motorista: String? = null,
    val placa: String? = null,
    val veiculo: String? = null,
    /** CODPARC do cliente — impresso pequeno acima do nome. */
    val codParc: Int? = null,
    val numeroConferencia: Int?,
    val totalVolumes: Int,
    /** Etiqueta POR ETAPA: faixa acumulada de volumes desta etapa (ex.: 3..6) e o tipo da etapa. Null = nota inteira. */
    val volumeInicial: Int? = null,
    val volumeFinal: Int? = null,
    val etapaTipo: Int? = null,
    /** Recontagem: total ACUMULADO de volumes da nota (ex.: 8) — a etiqueta sai "08 de 08"; totalVolumes fica só com a quantidade a imprimir. */
    val totalExibicao: Int? = null,
)

@Serializable
data class CodigoBarraDto(
    val codigoBarra: String,
    val codprod: Int,
    val codvol: String?,
    val controle: String,
    val origem: String,
)

@Serializable
data class ResolverCodigoBarraRequest(val codigoBarra: String)

@Serializable
data class ItemResolvido(
    val codprod: Int,
    val descricaoProduto: String?,
    val referencia: String?,
    val codvol: String?,
    val controle: String,
    val fatorConversao: String?,
    val divideMultiplica: String?,
)

@Serializable
data class IdentificarProdutoRequest(
    val codigoBarra: String,
    /**
     * Preenchido quando o operador CLICA num item da lista de pendentes em vez
     * de bipar — resolve o produto direto por CODPROD (sem passar pelas regras
     * de código de barras), na unidade padrão. Elimina a digitação do código
     * no mobile. `codigoBarra` vira só rótulo do campo nesse caso.
     */
    val codprod: Int? = null,
    /** Etapa ativa na tela (conferência segmentada) — item fora do pedido nasce nesta etapa (1-3). */
    val etapa: Int? = null,
)

@Serializable
data class IdentificarProdutoResultado(
    val codprod: Int,
    val descricaoProduto: String?,
    /** true = campo "Nº do Lote" com digitação livre; false = <select> com [controlesDisponiveis]. */
    val controleModoLote: Boolean,
    /** "SEM_CONTROLE" é sentinel (mesmo contrato do projeto base) — o front mostra "Sem controle" e desabilita a opção. */
    val controlesDisponiveis: List<String>,
    /** Só preenchido quando o produto não tem controle, ou o código veio de ESTOQUE (EST) já com controle — nunca uma "adivinhação". */
    val controleAutoSelecionado: String?,
    /** true = campo desabilitado (mesmos 2 casos acima); operador não pode alterar. */
    val controleTravado: Boolean,
    /** Exige pesagem (RegraPesavel) — rotina de peso portada do projeto base (combinar com SessaoSeparacaoDto.obterQtdBalanca no front). */
    val usaConfPeso: Boolean = false,
    /** Unidade escanada (VOA) — reenviada no /conferir p/ virar CODVOL no Sankhya. */
    val codvol: String? = null,
    /** Preenchido na camada da rota (busca é suspend/assíncrona — ver ProdutoImagemService), não no repositório. */
    val imagemBase64: String? = null,
)

@Serializable
data class ConferirItemRequest(
    val codprod: Int,
    val controle: String,
    val qtd: String,
    val peso: String? = null,
    /** Unidade escanada (VOA) — grava em separacao_leituras.codvol e vai pro CODVOL do Sankhya. */
    val codvol: String? = null,
    /** Código de barras escanado de fato — grava em separacao_leituras.codigo_barra e vai pro CODBARRA do Sankhya. */
    val codigoBarra: String? = null,
    /** Pesável: quantidade na unidade do pedido informada no pop-up de pesagem (V61). Não vai pro Sankhya. */
    val qtdComercial: String? = null,
    val unidadeComercial: String? = null,
    /** V74 — pesável: bruto da balança, tara total (KG), UMA escolhida e qtd de embalagens. [peso] continua o LÍQUIDO. */
    val pesoBruto: String? = null,
    val tara: String? = null,
    val codUma: Int? = null,
    val qtdUma: String? = null,
    /** V77 — pesável: "BALANCA" (peso capturado da balança) ou "MANUAL" (digitado). Só registro (auditoria). */
    val origemPeso: String? = null,
)

/** Valores aceitos em [ConferirItemRequest.origemPeso] (coluna separacao_leituras.origem_peso, V77). */
val ORIGENS_PESO = setOf("BALANCA", "MANUAL")

@Serializable
data class DevolverItemRequest(val codprod: Int, val controle: String)

/** Uma linha corrigida pelo "Atualizar com Sankhya" (ver SeparacaoService.sincronizarComSankhya). */
@Serializable
data class CorrecaoItemDto(
    val sequencia: Int,
    val codprod: Int,
    val controle: String,
    val descricao: String?,
    /** "alterado" | "incluido" | "removido" */
    val tipo: String,
    /** Textos prontos pra tela, ex.: "Unidade: BI → CX". */
    val mudancas: List<String>,
    /** true = o item tinha conferência feita na regra errada e ela foi zerada (volta pra Pendentes). */
    val conferenciaDesfeita: Boolean = false,
    /** Quanto estava conferido antes de desfazer (unidade padrão antiga), só informativo. */
    val qtdDesfeita: String? = null,
)

@Serializable
data class SincronizacaoSankhyaDto(val itensVerificados: Int, val correcoes: List<CorrecaoItemDto>)

/** 409 de concluir etapa / finalizar quando o pedido mudou no Sankhya — a sessão já foi corrigida, o operador confere. */
@Serializable
data class PedidoAlteradoDto(val codigo: String = "PEDIDO_ALTERADO", val erro: String, val sincronizacao: SincronizacaoSankhyaDto)

@Serializable
data class LinhaConferidaDto(val sequencia: Int, val qtdConferidaLocal: String)

/**
 * `linhas` — TODAS as SEQUENCIA do grupo (mesmo codprod+controle) afetadas
 * por este /conferir, cada uma com sua qtd_conferida_local pós-alocação.
 * Uma nota pode ter o mesmo produto+controle em mais de uma SEQUENCIA (ex.:
 * entregas parciais) — conferirItem() redistribui a quantidade lida entre
 * TODAS as linhas do grupo, mas antes de V37 só devolvia a ÚLTIMA linha
 * (sequencia/qtdConferidaLocal top-level, mantidos por compatibilidade) —
 * as demais linhas do grupo ficavam com o valor atualizado no banco, mas o
 * frontend nunca aprendia disso (só reage à sequencia informada), ficando
 * pendente pra sempre com a barra "debitando" mas nunca virando conferido.
 */
@Serializable
data class ItemConferidoResultado(
    val sequencia: Int,
    val codprod: Int,
    val controle: String,
    val descricaoProduto: String?,
    val qtdConferidaLocal: String,
    val qtdTotalLida: String,
    val linhas: List<LinhaConferidaDto> = emptyList(),
)

@Serializable
data class ItemSeparacaoDto(
    val sequencia: Int,
    val codprod: Int,
    val controle: String,
    val codvol: String?,
    val qtdNeg: String,
    val qtdEntregue: String,
    val qtdConferidaLocal: String,
    val descricaoProduto: String? = null,
    val complementoDescricao: String? = null,
    val marca: String? = null,
    val referencia: String? = null,
    val usaConfPeso: Boolean = false,
    /** Produto fora do pedido (qtd_neg=0, só existe porque foi bipado). */
    val foraPedido: Boolean = false,
    /** TGFPRO.AD_TIPOSEPARACAO — 1 Secos | 2 Resfriados | 3 Congelados. Conferência por etapa (V29). */
    val tipoSeparacao: Int = 1,
    /** Unidades alternativas (TGFVOA) — só p/ display "Pedido: X CX". Magnitude conferida é sempre a padrão. */
    val unidadeComercial: String? = null,
    val unidadePadrao: String? = null,
    val quantidadeComercial: String? = null,
    val quantidadePadrao: String? = null,
    val quantidadeComercialConferida: String? = null,
    /** Pesável: soma da quantidade comercial informada nas pesagens do produto+controle (V61); null = nenhuma. */
    val qtdComercialInformada: String? = null,
    val quantidadePadraoConferida: String? = null,
    /** Observação "CX com 12 BI" (fator da TGFVOA) pro operador se localizar; null = sem conversão. Só display. */
    val conversao: String? = null,
)

/** Etiqueta de produto pesável (V42) — uma por item pesável conferido. */
@Serializable
data class EtiquetaPesoDto(
    val numero: Long,
    /** `numero` com 11 dígitos (zero à esquerda) — o que sai impresso. */
    val numeroFormatado: String,
    val produto: String,
    /** Peso em KG, plain string (ex.: "15.640") — o front formata pt-BR. */
    val peso: String,
    val cliente: String,
    val nunota: Long,
    val codprod: Int,
    val controle: String,
    /** true = já existia etiqueta ativa pra esse item: só reimpressão, mesmo número. */
    val reimpressao: Boolean,
    val impressoes: Int,
    /** Etiqueta de CORREÇÃO (recontagem) — substitui a do mesmo item na conferência original. */
    val correcao: Boolean = false,
    val substituiFormatado: String? = null,
    /** TGFCAB.ORDEMCARGA (mirror local) — impresso junto com o Nº Único. */
    val ordemCarga: Long? = null,
    /** Código e UF do cliente — mesmo bloco CLIENTE da etiqueta de volume. */
    val codParc: Int? = null,
    val uf: String? = null,
    /** Soma da quantidade comercial das pesagens do item (V61), plain string — null = não informada. */
    val qtdComercial: String? = null,
    val unidadeComercial: String? = null,
)

@Serializable
data class EtiquetasPesoResponse(val etiquetas: List<EtiquetaPesoDto>)

@Serializable
data class FinalizacaoProgressoDto(
    val fase: String?,
    val feitos: Int,
    val total: Int,
    /**
     * Conclusão que o servidor JÁ terminou (etapa intermediária ou a conferência inteira). Se a resposta do
     * concluir-etapa/finalizar se perder na rede, o front acha o resultado aqui no polling e segue sozinho.
     */
    val concluido: ConclusaoDto? = null,
)

@Serializable
data class ConclusaoDto(
    /** Etapa concluída (conferência segmentada); null = conferência inteira finalizada. */
    val etapa: Int? = null,
    val conferenciaFinalizada: Boolean,
    /** null = desconhecido (servidor reiniciou depois de concluir — só o status da sessão sobrou). */
    val aguardandoCorte: Boolean? = null,
    val nuconf: Int? = null,
)

/** Corpo de POST /sessoes/{id}/lock, /heartbeat e /lock/liberar — `etapa` só vale em sessão segmentada. */
@Serializable
data class LockRequest(val etapa: Int? = null)
