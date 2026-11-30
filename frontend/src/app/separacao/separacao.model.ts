export interface IniciarSeparacaoResposta {
  sessaoId: string;
  status: SessaoStatus;
}

export type SessaoStatus = 'carregando' | 'pronta' | 'erro' | 'invalidada' | 'concluida';

export interface SessaoSeparacao {
  id: string;
  nunota: number;
  status: SessaoStatus;
  erro: string | null;
  /** CCO.OBTERQTDBALANCA cru — 'N' (ou ausente) = fluxo de peso desativado. */
  obterQtdBalanca: string | null;
  /** Módulo por-tenant "conferência segmentada" — snapshot da sessão; false = conferência normal. */
  conferenciaSegmentada: boolean;
  /** CCO.FATAOCONCLUIR cru — 'S' = oferecer faturamento (escolha de TOP) após finalizar. */
  fatAoConcluir: string | null;
  /** TGFCAB.TIPMOV — 'C' compra / 'V' venda já são notas. */
  tipMov?: string | null;
  /** OC atual do pedido (servidor) — a conferência não depende da navegação da fila pra saber. */
  ordemCarga?: number | null;
  // CCO "Comportamento da interface" (V28) — só 'N' explícito esconde o painel; null/'S'/outro = mostra.
  /** CCO.EXIBIRPROD — painel de pendentes. */
  exibirProd: string | null;
  /** CCO.EXIBIRQTD — qtd negociada na lista de pendentes. */
  exibirQtd: string | null;
  /** CCO.EXIBIRPRODCONF — painel de conferidos. */
  exibirProdConf: string | null;
  /** CCO.EXIBIRQTDCONF — qtd conferida (lista de conferidos + última leitura). */
  exibirQtdConf: string | null;
  /** CCO.EXIBIRIMGPROD — painel de imagem / última leitura. */
  exibirImgProd: string | null;
  /** CCO.EXIBIRALERTASONORO (V76) — 'N' = sem som nos alertas de divergência; null/'S' = com som. */
  exibirAlertaSonoro?: string | null;
  /** Quem bipou o crachá pra assumir esta conferência (V33) — null = ninguém ainda, tela bloqueia. */
  operadorId: string | null;
  /** CCO.FORMACAOVOLUMES cru — 'N'/ausente = não exige volume; 'S'/'T'/'D' = exige quantidade > 0 pra finalizar. */
  formacaoVolumes: string | null;
  /**
   * V50 — tolerância de peso (item pesável) da sessão, em %: quanto pode pesar a mais/a menos
   * sem divergir. null = sem limite naquele sentido. Ausente (backend antigo) = regra de antes.
   */
  tolPesoAcimaPct?: number | null;
  tolPesoAbaixoPct?: number | null;
  /** V70 — false = o pop-up de pesagem não pede a quantidade na unidade do pedido (ex.: compra). Ausente = pede. */
  pedirQtdComercial?: boolean;
}

/** Resposta de POST /sessoes/{id}/identificar-operador. */
export interface OperadorIdentificado {
  nome: string;
}

/** Resposta de POST /sessoes/{id}/finalizar. */
export interface FinalizarResultado {
  ok: boolean;
  /** true = o corte deixou a conferência em TGFCON2.STATUS='C' (aguardando liberação). */
  aguardandoCorte: boolean;
  nuconf: number | null;
  /** 30/11/2026 — compra: contagem encerrada, aguardando o lote dos paletes (envio automático ao Sankhya). */
  aguardandoLote?: boolean;
  mensagem?: string | null;
}

/** Conferência por etapa (V29). tipoSeparacao: 1 Secos | 2 Resfriados | 3 Congelados. */
export interface SessaoEtapa {
  tipoSeparacao: number;
  status: 'P' | 'C';
  concluidaPor: string | null;
  concluidaEm: string | null;
  /** V46 — outra aba/tablet está com esta etapa agora, e quem é. */
  emUso?: boolean;
  emUsoPor?: string | null;
}

/** Resposta de POST /sessoes/{id}/concluir-etapa. */
export interface ConcluirEtapaResultado {
  etapaConcluida: boolean;
  /** true = era a última etapa; a conferência foi finalizada no Sankhya. */
  conferenciaFinalizada: boolean;
  aguardandoCorte: boolean;
  nuconf: number | null;
}

/** TOP de destino pro faturamento (GET /sessoes/{id}/tops-faturamento). */
export interface TopFaturamento {
  /** TOP certa pela regra NF-e/NFC-e do parceiro — vem marcada. */
  sugerida?: boolean;
  codTipOper: number;
  descricao: string;
  /** Série definida na restrição de destino (TGFREP) — vai junto no faturamento. */
  serie?: string | null;
}

/** Dados da etiqueta de volume (GET /sessoes/{id}/etiquetas). */
export interface EtiquetaDados {
  cliente: string;
  uf: string;
  numeroNota: string;
  /** NUNOTA completo + Ordem de Carga — impressos como "Nº Único - O.C.". */
  nunota?: number;
  ordemCarga?: number | null;
  /** Motorista e veículo (placa + modelo) da Ordem de Carga. */
  motorista?: string | null;
  placa?: string | null;
  veiculo?: string | null;
  /** CODPARC — impresso pequeno acima do nome do cliente. */
  codParc?: number | null;
  numeroConferencia: number | null;
  totalVolumes: number;
  /** Etiqueta POR ETAPA: faixa acumulada de volumes da etapa (ex.: 3..6) e o tipo da etapa. */
  volumeInicial?: number | null;
  volumeFinal?: number | null;
  etapaTipo?: number | null;
  /** Recontagem: total acumulado de volumes da nota (etiqueta "08 de 08"). */
  totalExibicao?: number | null;
}

/** Etapa do finalizar em andamento (GET /sessoes/:id/finalizacao-progresso). */
export interface FinalizacaoProgresso {
  fase: 'itens' | 'corte' | 'liberacao' | 'finalizando' | null;
  feitos: number;
  total: number;
  /** Conclusão que o servidor já terminou — recupera a tela se a resposta do concluir/finalizar se perder. */
  concluido?: ConclusaoServidor | null;
}

export interface ConclusaoServidor {
  /** Etapa concluída (segmentada); null = conferência inteira finalizada. */
  etapa: number | null;
  conferenciaFinalizada: boolean;
  /** null = desconhecido (servidor reiniciou depois de concluir). */
  aguardandoCorte: boolean | null;
  nuconf: number | null;
}

/** Etiqueta de produto pesável (POST /sessoes/:id/etiquetas-peso). */
export interface EtiquetaPeso {
  numero: number;
  /** 11 dígitos, zero à esquerda — o que sai impresso. */
  numeroFormatado: string;
  produto: string;
  /** KG, plain string ("15.640"). */
  peso: string;
  cliente: string;
  nunota: number;
  codprod: number;
  controle: string;
  /** true = já existia etiqueta ativa: só reimpressão, mesmo número. */
  reimpressao: boolean;
  impressoes: number;
  /** Etiqueta de CORREÇÃO (recontagem) e o nº da etiqueta que ela substitui. */
  correcao?: boolean;
  substituiFormatado?: string | null;
  /** TGFCAB.ORDEMCARGA — impresso junto com o Nº Único. */
  ordemCarga?: number | null;
  /** Código e UF do cliente (bloco CLIENTE, igual à etiqueta de volume). */
  codParc?: number | null;
  uf?: string | null;
  /** Soma da quantidade comercial das pesagens do item (V61) e a unidade do pedido — null = não informada. */
  qtdComercial?: string | null;
  unidadeComercial?: string | null;
}

export interface EtiquetasPesoResposta {
  etiquetas: EtiquetaPeso[];
}

/** Conferência finalizada pelo WMS (GET /conferencias-finalizadas). */
export interface ConferenciaFinalizada {
  sessaoId: string;
  nunota: number;
  numeroNota: number | null;
  nomeParceiro: string | null;
  descricaoTipoOperacao: string | null;
  dataMovimento: string | null;
  apelidoVendedor: string | null;
  nuconf: number | null;
  /** Tem item pesável conferido — sem isso não há etiqueta de peso a imprimir. */
  temPesavel?: boolean;
  /** Conferência em andamento com etapa(s) concluída(s) — imprime só as etapas prontas. */
  parcial?: boolean;
  /** Etapas concluídas (1 Secos | 2 Refrigerado | 3 Congelado). */
  etapasConcluidas?: number[];
  /** Balcão de reimpressão (17/11/2026): etiquetas de volume e de peso que saem, OC e quando terminou (ISO). */
  qtdVolumes?: number;
  qtdEtiquetasPeso?: number;
  ordemCarga?: number | null;
  finalizadaEm?: string | null;
  /** Quem conferiu (crachá bipado na sessão). */
  conferente?: string | null;
}

export interface ConferenciasFinalizadasResposta {
  itens: ConferenciaFinalizada[];
  total: number;
  page: number;
  perPage: number;
}

/** UMA (Unidade de Movimentação/Armazenagem) — rotina de peso portada do projeto base. */
export interface Uma {
  codprod: number;
  coduma: number;
  descricao: string | null;
  peso: string | null;
  codvol: string | null;
  codbarra: string | null;
  padrao: boolean;
}

export interface CodigoBarra {
  codigoBarra: string;
  codprod: number;
  codvol: string | null;
  controle: string;
  origem: 'BAR' | 'VOA' | 'EST';
}

/** Resultado de POST /sessoes/{id}/resolver-codigo-barras — já vem com produto+unidade+controle certos, decidido no backend. */
export interface ItemResolvido {
  codprod: number;
  descricaoProduto: string | null;
  referencia: string | null;
  codvol: string | null;
  controle: string;
  fatorConversao: string | null;
  divideMultiplica: string | null;
}

/** Resultado de POST /sessoes/{id}/identificar — passo 1 do fluxo por Tab. */
export interface IdentificarProdutoResultado {
  codprod: number;
  descricaoProduto: string | null;
  /** true = campo "Nº do Lote" com digitação livre; false = <select> com controlesDisponiveis. */
  controleModoLote: boolean;
  /** "SEM_CONTROLE" é sentinel — front mostra "Sem controle" e desabilita a opção. */
  controlesDisponiveis: string[];
  controleAutoSelecionado: string | null;
  controleTravado: boolean;
  /** Produto pesável (backend RegraPesavel) — rotina de peso portada do projeto base (combinar com SessaoSeparacao.obterQtdBalanca). */
  usaConfPeso: boolean;
  /** Unidade escanada (VOA) — reenviada no /conferir p/ virar CODVOL no Sankhya. */
  codvol: string | null;
  /** Data URI (base64) — buscada e cacheada no backend (lazy, na primeira vez que o produto aparece). */
  imagemBase64: string | null;
}

/** Resultado de POST /sessoes/{id}/conferir — passo 2 (final): grava + recalcula. */
export interface LinhaConferida {
  sequencia: number;
  qtdConferidaLocal: string;
}

export interface ItemConferido {
  sequencia: number;
  codprod: number;
  controle: string;
  descricaoProduto: string | null;
  qtdConferidaLocal: string;
  qtdTotalLida: string;
  /**
   * TODAS as SEQUENCIA do grupo (mesmo codprod+controle) afetadas — uma nota
   * pode ter o mesmo produto+controle em mais de uma linha (ex.: entregas
   * parciais); o backend redistribui a leitura entre todas, não só a última.
   */
  linhas: LinhaConferida[];
}

/** Modo simplificado (sem dimensão) — só a quantidade total de volumes do pedido, nativo do Sankhya (TGFCON2.QTDVOL). */
export interface Volume {
  quantidade: number;
}

export interface ItemSeparacao {
  sequencia: number;
  codprod: number;
  controle: string;
  codvol: string | null;
  qtdNeg: string;
  qtdEntregue: string;
  qtdConferidaLocal: string;
  descricaoProduto: string | null;
  complementoDescricao: string | null;
  marca: string | null;
  referencia: string | null;
  usaConfPeso: boolean;
  /** Produto fora do pedido (qtd_neg=0, só existe porque foi bipado). */
  foraPedido: boolean;
  /** TGFPRO.AD_TIPOSEPARACAO — 1 Secos | 2 Resfriados | 3 Congelados. Conferência por etapa (V29). */
  tipoSeparacao: number;
  /** Unidades alternativas (TGFVOA) — só display "Pedido: X CX". Magnitude conferida é sempre a padrão. */
  unidadeComercial: string | null;
  unidadePadrao: string | null;
  quantidadeComercial: string | null;
  quantidadePadrao: string | null;
  quantidadeComercialConferida: string | null;
  quantidadePadraoConferida: string | null;
  /** Pesável: soma da quantidade comercial informada nas pesagens (V61); null = nenhuma. */
  qtdComercialInformada?: string | null;
  /** Observação "CX com 12 BI" (fator da TGFVOA); null = sem conversão. Só display. */
  conversao?: string | null;
}

/** Linha corrigida pelo "Atualizar com Sankhya". */
export interface CorrecaoItem {
  sequencia: number;
  codprod: number;
  controle: string;
  descricao: string | null;
  tipo: 'alterado' | 'incluido' | 'removido';
  mudancas: string[];
  /** true = a conferência desse item foi feita na regra errada e foi zerada (volta pra Pendentes). */
  conferenciaDesfeita: boolean;
  qtdDesfeita: string | null;
}

export interface SincronizacaoSankhya {
  itensVerificados: number;
  correcoes: CorrecaoItem[];
}
