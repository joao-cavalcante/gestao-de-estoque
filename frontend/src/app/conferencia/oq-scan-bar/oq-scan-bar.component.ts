import { PesagemFilaService } from '../../pesagem/pesagem-fila.service';
import { AfterViewInit, Component, ElementRef, EventEmitter, HostListener, Input, OnDestroy, Output, ViewChild, inject } from '@angular/core';
import { DecimalPipe } from '@angular/common';
import { ConferenciaItem } from '../conferencia.model';
import { FormsModule } from '@angular/forms';
import { Subscription } from 'rxjs';
import { OqIconComponent } from '../../shared/icons/oq-icon.component';
import { OqSpinnerComponent } from '../../shared/icons/oq-spinner.component';
import { SeparacaoService } from '../../separacao/separacao.service';
import { ItemConferido, Uma } from '../../separacao/separacao.model';
import { BalancaService } from '../../balancas/balanca.service';
import { LocalScaleService, StatusBalanca } from '../../balancas/local-scale.service';
import { Balanca } from '../../balancas/balanca.model';
import { ActionFeedbackService, ehFalhaComunicacao } from '../../shared/action-feedback/action-feedback.service';

export interface ProdutoIdentificadoEvento {
  codprod: number;
  descricaoProduto: string | null;
  imagemUrl: string | null;
}

/**
 * Fluxo real (portado do projeto base) — 3 campos encadeados, tudo
 * navegável só com TAB (Enter faz a mesma coisa, pra quem prefere):
 *
 * 1. Código de barras / ID do produto → identifica o produto (POST
 *    /identificar). Decide se o campo 2 vira <select> (produto de
 *    controle por LISTA) ou <input> livre (controle por LOTE — TIPCONTEST='L').
 * 2. Controle/Lote → Tab avança pra quantidade.
 * 3. Quantidade → Tab confirma de verdade (POST /conferir) e volta o foco
 *    pro campo 1, pronto pro próximo bipe.
 */
@Component({
  selector: 'oq-scan-bar',
  standalone: true,
  imports: [FormsModule, OqIconComponent, DecimalPipe, OqSpinnerComponent],
  templateUrl: './oq-scan-bar.component.html',
  styleUrl: './oq-scan-bar.component.scss',
})
export class OqScanBarComponent implements AfterViewInit, OnDestroy {
  private readonly separacaoService = inject(SeparacaoService);
  private readonly balancaService = inject(BalancaService);
  private readonly localScale = inject(LocalScaleService);
  private readonly feedback = inject(ActionFeedbackService);
  private readonly pesagemFila = inject(PesagemFilaService);

  @Input({ required: true }) tenant!: string;
  @Input({ required: true }) sessaoId!: string;
  /** CCO.OBTERQTDBALANCA da sessão — 'N' (ou ausente) desativa o passo de peso, mesmo pra item usaConfPeso. */
  @Input() obterQtdBalanca: string | null = null;
  /** V70 — opção do NUCCO: false = não pede a quantidade na unidade do pedido (ex.: compra). */
  @Input() pedirQtdComercial = true;
  /** Etapa (tipo de separação) sendo conferida — item fora do pedido nasce nela. null = conferência normal. */
  @Input() etapa: number | null = null;
  /** Itens pendentes da sessão — usados só p/ mostrar "Esperado: X UN (Y CX)" no modal de peso (igual ao legado). */
  @Input() itensPendentes: ConferenciaItem[] = [];
  /** V84 — compra: o pop-up de peso oferece "Mandar para a balança" (o pesador pesa no computador da balança). */
  @Input() filaBalanca = false;
  /** Caixas contadas no palete que vai para a balança. */
  caixasBalanca = '';
  enviandoBalanca = false;

  /** Item pendente correspondente ao produto identificado (p/ exibir unidade padrão + comercial no modal de peso). */
  get itemPendenteAtual(): ConferenciaItem | null {
    if (this.codprodAtual == null) return null;
    return this.itensPendentes.find((it) => it.code === String(this.codprodAtual)) ?? null;
  }

  /** true quando a unidade do pedido (comercial) difere da unidade base do produto — mostra a conversão "(X BI)". */
  get temUnidadeComercialDistinta(): boolean {
    const it = this.itemPendenteAtual;
    return !!it && !!it.unidadeComercial && it.unidadeComercial !== it.unidadePadrao && it.quantidadeComercial != null;
  }

  private confereEmComercialItem(it: ConferenciaItem | null): boolean {
    return (
      !this.usaConfPesoAtual &&
      !!it &&
      !!it.unidadeComercial &&
      it.unidadeComercial !== it.unidadePadrao &&
      it.quantidadeComercial != null &&
      it.quantidadeComercial > 0 &&
      it.expected > 0
    );
  }

  /**
   * Item NÃO pesável negociado numa unidade (ex.: BI) diferente da base do
   * produto (ex.: CX): o operador confere na unidade DO PEDIDO e a aplicação
   * converte pra base antes de gravar (TGFITE.QTDNEG e as leituras são sempre
   * na unidade base). Pesável segue no peso (KG), sem essa troca.
   */
  get conferirEmComercial(): boolean {
    return this.confereEmComercialItem(this.itemPendenteAtual);
  }

  /** Unidade em que o operador digita a quantidade deste item. */
  get unidadeConferencia(): string {
    const it = this.itemPendenteAtual;
    return (this.conferirEmComercial ? it?.unidadeComercial : it?.unidadePadrao) ?? '';
  }

  /** Converte a qtd digitada (unidade de conferência) → unidade base do produto (o que vai pro backend). */
  private qtdParaBase(qtdDigitada: number): number {
    if (!this.conferirEmComercial) return qtdDigitada;
    const it = this.itemPendenteAtual!;
    return Number(((qtdDigitada * it.expected) / it.quantidadeComercial!).toFixed(5));
  }

  @Output() conferido = new EventEmitter<ItemConferido>();
  @Output() naoEncontrado = new EventEmitter<string>();
  @Output() identificado = new EventEmitter<ProdutoIdentificadoEvento>();
  /** Erro ao confirmar quantidade (ex.: excede o pendente e a CCO não permite) — mensagem já vem pronta do backend. */
  @Output() erroConferir = new EventEmitter<string>();
  /** V84 — item mandado para a fila de pesagem (mensagem para a tela). */
  @Output() enviadoBalanca = new EventEmitter<string>();
  /** 30/11/2026 — compra: etiqueta do rolo de palete lida (não é produto; a tela abre o palete). */
  @Output() etiquetaPalete = new EventEmitter<string>();

  @ViewChild('inputIdentificador') inputIdentificador?: ElementRef<HTMLInputElement>;
  @ViewChild('selectControle') selectControleRef?: ElementRef<HTMLSelectElement>;
  @ViewChild('inputControleLote') inputControleLoteRef?: ElementRef<HTMLInputElement>;
  @ViewChild('inputPeso') inputPesoRef?: ElementRef<HTMLInputElement>;
  @ViewChild('inputQtd') inputQtdRef?: ElementRef<HTMLInputElement>;
  @ViewChild('inputQtdComercial') inputQtdComercialRef?: ElementRef<HTMLInputElement>;

  codigo = '';
  controle = '';
  qtd = '1';
  peso = '';

  produtoIdentificado = false;
  controleModoLote = false;
  controlesDisponiveis: string[] = [];
  /** Só true nos 2 casos reais: produto sem controle nenhum, ou controle veio de ESTOQUE (EST) já definido — nunca um "palpite". */
  controleTravado = false;
  carregando = false;

  /** Produto identificado é pesável (backend RegraPesavel) — rotina de peso portada do projeto base. */
  usaConfPesoAtual = false;
  capturandoPeso = false;

  /** Balanças disponíveis pro operador (listarMinhas) + a escolhida, persistida por estação. */
  balancas: Balanca[] = [];
  balancaSelecionadaId: string | null = null;
  private static readonly LS_BALANCA = 'wms_balanca_conf';
  /** Erro vindo do agente local (ex.: porta COM não configurada) — mostrado no modal de peso. */
  erroBalanca: string | null = null;
  private assinaturaErroBalanca?: Subscription;

  get balancaAtiva(): Balanca | null {
    return this.balancas.find((b) => b.id === this.balancaSelecionadaId) ?? null;
  }

  onBalancaChange(): void {
    if (this.balancaSelecionadaId) {
      try {
        localStorage.setItem(OqScanBarComponent.LS_BALANCA, this.balancaSelecionadaId);
      } catch {
        /* storage indisponível — segue sem lembrar */
      }
    }
    this.erroBalanca = null;
    if (this.mostrarModalPeso && this.modoEntradaPeso === 'balanca') {
      this.pararLeituraAoVivo();
      this.iniciarLeituraAoVivo();
    }
  }

  /** Unidade escanada (VOA) + código bipado — reenviados no /conferir p/ CODVOL/CODBARRA no Sankhya. */
  codvolEscanado: string | null = null;
  codigoBarraEscanado: string | null = null;

  /** UMAs da sessão (carregadas 1x) e as do produto identificado. */
  private umasDaSessao: Uma[] = [];
  umasDoProduto: Uma[] = [];
  /** null = sem embalagem (sem tara da UMA). */
  codUmaSelecionada: number | null = null;

  get umaSelecionada(): Uma | null {
    return this.umasDoProduto.find((u) => u.coduma === this.codUmaSelecionada) ?? null;
  }

  /**
   * Tara, igual à tela nativa do Sankhya ("Integração da balança no Processo de Conferência"):
   * líquido = bruto − (qtd de embalagens × peso da UMA) − tara variável. O peso da UMA é o da
   * EMBALAGEM/unitizador (ex.: palete de 45 kg), cadastrado no produto. Tudo zera a cada item.
   *
   * `tara` = tara VARIÁVEL manual (opcional, KG) — ex.: palete sem UMA cadastrada.
   * `qtdUma` = quantas embalagens da UMA escolhida foram pesadas junto (padrão 1).
   */
  tara = '';
  qtdUma = '1';
  erroTara: string | null = null;

  // ─── Quantidade comercial na pesagem (V61, usuário 23/10/2026) ───
  /**
   * Quantas unidades do pedido (CX, UN, PC) estão nesta pesagem. Campo do próprio pop-up, logo abaixo do peso,
   * obrigatório quando o pedido do pesável é numa unidade que não é KG. Só registro/etiqueta: o que vai pro Sankhya
   * continua sendo o peso em KG.
   */
  qtdComercial = '';
  erroQtdComercial: string | null = null;

  /** Unidade do pedido em que a quantidade é informada; null = pedido já em KG (não pede quantidade). */
  get unidadeQtdComercial(): string | null {
    const it = this.itemPendenteAtual;
    const un = it?.unidadeComercial?.trim();
    if (!this.pedirQtdComercial || !this.precisaPeso || !un || un.toUpperCase() === 'KG' || un === it?.unidadePadrao) return null;
    return un;
  }

  /** Quanto falta na unidade do pedido (pedido − já informado), só como ajuda; null = sem o dado. */
  get faltaQtdComercial(): number | null {
    const it = this.itemPendenteAtual;
    if (!this.unidadeQtdComercial || it?.quantidadeComercial == null) return null;
    return Math.max(0, Number((it.quantidadeComercial - (it.qtdComercialInformada ?? 0)).toFixed(3)));
  }

  private get qtdComercialN(): number {
    return this.lerKg(this.qtdComercial);
  }

  /** Peso já lido e a quantidade ainda vazia: para no campo de quantidade em vez de confirmar. */
  private aguardaQtdComercial(): boolean {
    if (!this.unidadeQtdComercial || this.qtdComercial.trim()) return false;
    this.focarQtdComercial();
    return true;
  }

  private focarQtdComercial(): void {
    setTimeout(() => this.inputQtdComercialRef?.nativeElement.focus(), 0);
  }

  /** Enter no peso digitado: vai pra quantidade (se pedida) antes de confirmar. */
  onPesoEnter(): void {
    if (!this.peso.trim()) return;
    if (this.aguardaQtdComercial()) return;
    this.confirmarPeso();
  }

  private lerKg(texto: string): number {
    return Number((texto || '0').trim().replace(',', '.'));
  }

  /** Tara variável (KG); vazio = 0. NaN = digitação inválida. */
  get taraN(): number {
    if (!this.tara.trim()) return 0;
    return this.lerKg(this.tara);
  }

  /** Qtd. de embalagens (UMA); vazio = 0. NaN = inválida. */
  get qtdUmaN(): number {
    if (!this.qtdUma.trim()) return 0;
    return this.lerKg(this.qtdUma);
  }

  /** Peso de UMA embalagem (KG) — 0 sem UMA escolhida. */
  get pesoUmaN(): number {
    const p = this.umaSelecionada?.peso != null ? Number(this.umaSelecionada.peso) : 0;
    return Number.isFinite(p) && p > 0 ? p : 0;
  }

  /** Tara das embalagens = qtd × peso da UMA. */
  get taraUmaN(): number {
    return this.pesoUmaN > 0 && this.qtdUmaN > 0 ? this.qtdUmaN * this.pesoUmaN : 0;
  }

  /** Tara total = embalagens + variável. */
  get taraTotalN(): number {
    return (this.taraUmaN || 0) + (this.taraN || 0);
  }

  /** Peso líquido = peso lido/digitado − tara total (3 casas). */
  get pesoLiquidoN(): number {
    return Number((this.lerKg(this.peso) - this.taraTotalN).toFixed(3));
  }

  get temTara(): boolean {
    return this.taraTotalN > 0;
  }

  /** Peso lido/digitado como número — pra exibir formatado em pt-BR (a balança devolve "1980.000"). */
  get pesoLidoN(): number {
    return this.lerKg(this.peso);
  }

  /**
   * Quantidade do pesável = peso LÍQUIDO em KG (peso lido − tara). NUNCA combina com
   * fator/divideMultiplica. A UMA NÃO divide mais o peso (29/09): o peso cadastrado na UMA é o
   * da EMBALAGEM (palete, caixa) — entra como tara (qtd × peso da UMA, ver taraUmaN). O projeto
   * base dividia (peso ÷ uma.peso), o que dava quantidade errada pra quem cadastra a embalagem.
   */
  private calcularQtdPorPeso(): number {
    return this.pesoLiquidoN;
  }

  /** Trocar a UMA / qtd de embalagens muda a tara e, com peso já capturado, recalcula a quantidade. */
  onUmaChange(): void {
    this.erroTara = null;
    if (this.peso.trim()) this.qtd = String(this.calcularQtdPorPeso());
  }

  /**
   * CCO OBTERQTDBALANCA = 'B' ("Pela balança"): o peso SÓ pode vir da balança — sem digitar. 'S' ("Balança/Manual")
   * deixa digitar (pedido do usuário, 05/11/2026). Balança HTTP continua no campo de peso, só que somente leitura,
   * preenchido pelo botão "Obter da balança".
   */
  get somenteBalanca(): boolean {
    return this.obterQtdBalanca?.trim().toUpperCase() === 'B';
  }

  /** O peso atual veio da balança (captura ao vivo, automática ou "Obter da balança"). */
  private pesoDaBalanca = false;

  /** Operador mexeu no campo de peso: deixa de ser o peso da balança (vira MANUAL na auditoria). */
  onPesoDigitado(): void {
    this.pesoDaBalanca = false;
  }

  /** Pela balança e sem nenhuma balança disponível pro usuário: não há como pesar. */
  get semBalancaParaPesar(): boolean {
    return this.somenteBalanca && this.balancas.length === 0;
  }

  /** true = mostra o campo de peso (produto exige E a CCO da sessão pede peso da balança). */
  get precisaPeso(): boolean {
    return this.usaConfPesoAtual && !!this.obterQtdBalanca && this.obterQtdBalanca !== 'N';
  }

  ngAfterViewInit(): void {
    this.focarIdentificador();
    // Busca 1x, fica em memória — evita round-trip a cada bipe. Só importa
    // quando alguma sessão realmente pedir peso (usaConfPesoAtual).
    this.balancaService.listarMinhas(this.sessaoId).subscribe({
      next: (balancas) => {
        this.balancas = balancas;
        let lembrada: string | null = null;
        try {
          lembrada = localStorage.getItem(OqScanBarComponent.LS_BALANCA);
        } catch {
          /* storage indisponível */
        }
        const existe = balancas.some((b) => b.id === lembrada);
        // Estação lembra a balança escolhida; sem lembrança, só auto-seleciona
        // se houver exatamente uma (com 7, o operador precisa escolher).
        this.balancaSelecionadaId = existe ? lembrada : balancas.length === 1 ? balancas[0].id : null;
      },
      error: () => {
        this.balancas = [];
        this.balancaSelecionadaId = null;
      },
    });
    // UMAs da sessão — 1x, filtradas por produto no identificar.
    this.recarregarUma();
  }

  /** Relê as UMAs da sessão — no init e depois do "Atualizar com Sankhya" (item pode ter virado pesável). */
  recarregarUma(): void {
    this.separacaoService.buscarUma(this.tenant, this.sessaoId).subscribe({
      next: (umas) => (this.umasDaSessao = umas),
      error: () => (this.umasDaSessao = []),
    });
  }

  onQtdInput(valor: string): void {
    this.qtd = valor.replace(/[^\d,.]/g, '');
  }

  /**
   * O operador clicou num item da lista de pendentes — identifica o produto
   * direto por CODPROD, sem digitar nem bipar o código (elimina o passo do
   * código de barras no mobile). O resto do fluxo (controle → qtd/peso) segue
   * igual.
   */
  identificarPorCodprod(codprod: number): void {
    if (this.carregando || this.mostrarModalPeso) return;
    this.resetarTudo();
    this.codprodDaLista = codprod;
    this.codigo = String(codprod);
    this.onIdentificadorTab();
  }

  /** Set != null enquanto uma identificação veio de clique na lista (não de bipe). */
  private codprodDaLista: number | null = null;

  /** Passo 1: identifica o produto a partir do código bipado/digitado (ou do clique na lista). */
  onIdentificadorTab(): void {
    const codigo = this.codigo.trim();
    if (!codigo || this.carregando) return;

    // 30/11/2026 — compra: etiqueta de palete do rolo (P + 7 dígitos) não é produto — sem o som de "não encontrado".
    if (this.filaBalanca && this.codprodDaLista == null && /^P\d{7}$/i.test(codigo)) {
      this.etiquetaPalete.emit(codigo.toUpperCase());
      this.resetarTudo();
      this.focarIdentificador();
      return;
    }

    // Bipe/digitação: tique imediato, antes da resposta do backend. Clique na
    // lista não é leitura — não bipa.
    if (this.codprodDaLista == null) this.feedback.trigger('ITEM_LIDO');
    this.carregando = true;
    this.separacaoService
      .identificarProduto(this.tenant, this.sessaoId, codigo, this.codprodDaLista ?? undefined, this.etapa ?? undefined)
      .subscribe({
      next: (resultado) => {
        this.carregando = false;
        this.produtoIdentificado = true;
        this.codprodAtual = resultado.codprod;
        this.controleModoLote = resultado.controleModoLote;
        this.controlesDisponiveis = resultado.controlesDisponiveis;
        this.controleTravado = resultado.controleTravado;
        this.usaConfPesoAtual = resultado.usaConfPeso;
        this.codvolEscanado = resultado.codvol ?? null;
        // Clique na lista não tem código de barras real — não manda um CODPROD como CODBARRA.
        this.codigoBarraEscanado = this.codprodDaLista != null ? null : codigo;

        // Item não pesável: a quantidade começa SEMPRE em 1. Antes era pré-preenchida com o restante do
        // pedido (ex.: 5) e induzia o operador a confirmar tudo de uma vez mesmo conferindo aos poucos
        // (1 + 4). Pesável não entra: a qtd dele é derivada do peso.
        if (!resultado.usaConfPeso) this.qtd = '1';

        // UMAs do produto + default na UMA marcada como padrão (casa por CODPROD, igual ao legado).
        this.umasDoProduto = this.umasDaSessao.filter((u) => u.codprod === resultado.codprod);
        this.codUmaSelecionada = (this.umasDoProduto.find((u) => u.padrao) ?? this.umasDoProduto[0])?.coduma ?? null;
        // Embalagem padrão do produto já vem escolhida (1 unidade) — tara = qtd × peso da UMA.
        this.qtdUma = '1';
        this.tara = '';
        this.erroTara = null;

        if (resultado.controleAutoSelecionado != null) {
          this.controle = resultado.controleAutoSelecionado;
        } else {
          this.controle = '';
        }

        // Travado (sem controle, ou veio certo do estoque) pula direto pro
        // próximo passo (peso, se exigido, senão quantidade) — não faz
        // sentido focar um campo que o operador não pode mexer.
        if (this.controleTravado) {
          this.feedback.trigger('PRODUTO_ENCONTRADO');
          this.avancarAposControle();
        } else {
          this.feedback.trigger('CONTROLE_NECESSARIO'); // precisa escolher/digitar o controle — chama atenção do operador
          this.focarControle();
        }

        this.identificado.emit({
          codprod: resultado.codprod,
          descricaoProduto: resultado.descricaoProduto,
          imagemUrl: resultado.imagemBase64,
        });
      },
      error: (err) => {
        this.carregando = false;
        // Falha de rede/servidor NÃO é "código não encontrado" — não pinta o
        // painel com um diagnóstico errado; avisa e deixa bipar de novo.
        if (ehFalhaComunicacao(err)) {
          this.feedback.trigger('ERRO', { mensagem: 'Falha ao consultar o produto — bipe novamente.' });
        } else {
          this.feedback.trigger('PRODUTO_NAO_ENCONTRADO');
          this.naoEncontrado.emit(codigo);
        }
        this.resetarTudo();
        this.focarIdentificador();
      },
    });
  }

  /** Passo 2: controle escolhido/digitado — abre o modal de peso (se exigido) ou avança direto pra quantidade. */
  onControleTab(): void {
    this.avancarAposControle();
  }

  private avancarAposControle(): void {
    if (this.precisaPeso && !this.peso.trim()) {
      this.abrirModalPeso();
    } else {
      this.focarQtd();
    }
  }

  // ─── Modal de peso (portado do projeto base) ─────────────────────────────

  mostrarModalPeso = false;
  modoEntradaPeso: 'manual' | 'balanca' = 'manual';
  pesoAoVivo: number | null = null;
  /** Status da conexão com o agente local (badge do painel de balança). */
  statusBalanca: StatusBalanca = 'desconectado';
  /**
   * Captura automática quando o peso estabiliza (2 s) — DESLIGADA por padrão,
   * igual ao legado (separacao.component.ts: capturaAutoAtiva = false). O
   * operador liga só quando quer; com ela sempre ligada, um item ainda sendo
   * ajustado na balança pode "estabilizar" cedo demais e capturar peso errado.
   */
  capturaAutoAtiva = false;
  private assinaturaPesoAoVivo?: Subscription;
  private assinaturaPesoEstavel?: Subscription;
  private assinaturaStatusBalanca?: Subscription;

  abrirModalPeso(): void {
    this.feedback.trigger('PESAGEM_INICIADA');
    this.mostrarModalPeso = true;
    this.pesoDaBalanca = false;
    if (this.somenteBalanca) this.peso = '';
    // Abre direto na Balança se houver balança serial/TCP escolhida — ou se o usuário tem balança mas
    // ainda não escolheu nenhuma (o seletor fica no topo da aba Balança).
    // "Pela balança" sem balança HTTP: a aba Manual nem aparece — abre sempre na Balança.
    this.modoEntradaPeso =
      (this.balancaAtiva && this.balancaAtiva.tipoComunicacao !== 'HTTP') ||
      (!this.balancaAtiva && this.balancas.length > 0) ||
      (this.somenteBalanca && this.balancaAtiva?.tipoComunicacao !== 'HTTP')
        ? 'balanca'
        : 'manual';
    if (this.modoEntradaPeso === 'balanca') {
      this.iniciarLeituraAoVivo();
    } else {
      this.focarPeso();
    }
  }

  /** Fecha o modal sem capturar (Cancelar / X / Esc) — volta o foco pro fluxo. */
  fecharModalPeso(): void {
    this.pararLeituraAoVivo();
    this.mostrarModalPeso = false;
    if (this.precisaPeso && !this.peso.trim()) this.focarIdentificador();
    else this.focarQtd();
  }

  alternarModoPeso(modo: 'manual' | 'balanca'): void {
    if (modo === 'manual' && this.somenteBalanca && this.balancaAtiva?.tipoComunicacao !== 'HTTP') return;
    this.modoEntradaPeso = modo;
    if (modo === 'balanca') {
      this.iniciarLeituraAoVivo();
    } else {
      this.pararLeituraAoVivo();
      this.focarPeso();
    }
  }

  /** Assina o peso contínuo do agente local — só faz sentido pra balança não-HTTP (serial/TCP). HTTP é one-shot (obterPeso). */
  private iniciarLeituraAoVivo(): void {
    if (!this.balancaAtiva || this.balancaAtiva.tipoComunicacao === 'HTTP' || !this.balancaAtiva.portaCom) return;
    this.erroBalanca = null;
    this.statusBalanca = this.localScale.obterStatus();
    this.localScale.conectar();
    this.localScale.subscribe(this.balancaAtiva.portaCom);
    this.assinaturaStatusBalanca?.unsubscribe();
    this.assinaturaStatusBalanca = this.localScale.status$.subscribe((s) => {
      this.statusBalanca = s;
      // Reconexão do WS — reassina a porta pra voltar a receber leituras.
      if (s === 'conectado' && this.balancaAtiva?.portaCom) this.localScale.subscribe(this.balancaAtiva.portaCom);
    });
    this.assinaturaErroBalanca?.unsubscribe();
    this.assinaturaErroBalanca = this.localScale.erro$.subscribe((msg) => {
      if (this.mostrarModalPeso && this.modoEntradaPeso === 'balanca') this.erroBalanca = msg;
    });
    this.assinaturaPesoAoVivo?.unsubscribe();
    this.assinaturaPesoAoVivo = this.localScale.peso$.subscribe((leitura) => {
      this.pesoAoVivo = leitura.peso;
      this.erroBalanca = null;
    });
    // Auto-captura por estabilidade (LocalScaleService já debounce 2s / 0.005kg,
    // com tara e auto-untare) — mesma UX do projeto base, mas só com o switch ligado.
    this.assinaturaPesoEstavel?.unsubscribe();
    this.assinaturaPesoEstavel = this.localScale.pesoEstavel$.subscribe((leitura) => this.autoCapturar(leitura.peso));
  }

  /** Ligou a captura automática com o peso já parado na balança — captura na hora (o "estável" já tinha passado). */
  onCapturaAutoChange(): void {
    const estavel = this.localScale.leituraEstavelAtual();
    if (estavel) this.autoCapturar(estavel.peso);
  }

  private autoCapturar(peso: number): void {
    if (!this.mostrarModalPeso || this.modoEntradaPeso !== 'balanca' || !this.capturaAutoAtiva) return;
    if (peso < 0.001) return;
    this.peso = peso.toFixed(3);
    this.pesoDaBalanca = true;
    this.feedback.trigger('PESAGEM_OK');
    if (this.aguardaQtdComercial()) return;
    this.confirmarPeso();
  }

  private pararLeituraAoVivo(): void {
    this.assinaturaPesoAoVivo?.unsubscribe();
    this.assinaturaPesoAoVivo = undefined;
    this.assinaturaPesoEstavel?.unsubscribe();
    this.assinaturaPesoEstavel = undefined;
    this.assinaturaErroBalanca?.unsubscribe();
    this.assinaturaErroBalanca = undefined;
    this.assinaturaStatusBalanca?.unsubscribe();
    this.assinaturaStatusBalanca = undefined;
    this.localScale.unsubscribe();
    this.pesoAoVivo = null;
  }

  /** Botão "atualizar status" / "reconectar" do painel de balança. */
  reconectarBalanca(): void {
    this.pararLeituraAoVivo();
    this.iniciarLeituraAoVivo();
  }

  /** Usa o peso ao vivo exibido no momento — modo balança contínua (serial/TCP). Captura + confirma (deriva a qtd). */
  capturarPesoAoVivo(): void {
    if (this.pesoAoVivo == null) return;
    this.peso = this.pesoAoVivo.toFixed(3);
    this.pesoDaBalanca = true;
    this.feedback.trigger('PESAGEM_OK');
    if (this.aguardaQtdComercial()) return;
    this.confirmarPeso();
  }

  tararBalanca(): void {
    if (this.pesoAoVivo == null) return;
    this.localScale.tarar(this.pesoAoVivo);
  }

  /** "Obter da balança" — só pra HTTP (one-shot, lido pelo servidor). Serial/TCP usa a leitura contínua (capturarPesoAoVivo). */
  obterPeso(): void {
    if (!this.balancaAtiva || this.balancaAtiva.tipoComunicacao !== 'HTTP' || this.capturandoPeso) return;
    this.capturandoPeso = true;
    this.balancaService.capturarPeso(this.balancaAtiva.id, this.sessaoId).subscribe({
      next: (r) => {
        this.capturandoPeso = false;
        this.peso = String(r.peso);
        this.pesoDaBalanca = true;
        this.feedback.trigger('PESAGEM_OK');
        this.aguardaQtdComercial();
      },
      error: () => {
        this.capturandoPeso = false;
        this.feedback.trigger('ERRO', { mensagem: 'Falha ao ler o peso da balança.' });
      },
    });
  }

  /**
   * Captura o peso: deriva a quantidade (peso / uma.peso, ou peso direto),
   * fecha o modal e JÁ CONFERE o item — o operador não passa pelo campo de
   * quantidade num item pesável (mesma UX do projeto base). Só para quando
   * ainda falta o Nº do lote (controle livre).
   */
  confirmarPeso(): void {
    if (!this.peso.trim()) return;
    if (this.somenteBalanca && !this.pesoDaBalanca) {
      this.erroTara = 'Esta conferência exige o peso da balança — capture o peso pela balança.';
      return;
    }
    // Tara opcional: inválida ou >= peso não confirma — o modal fica aberto mostrando o motivo.
    if (this.pesoUmaN > 0 && (!Number.isInteger(this.qtdUmaN) || this.qtdUmaN < 0)) {
      this.erroTara = 'Qtd. de embalagens inválida — informe um número inteiro (0 = sem embalagem).';
      return;
    }
    if (Number.isNaN(this.taraN) || this.taraN < 0) {
      this.erroTara = 'Tara variável inválida — informe o peso em KG (ex.: 25,5) ou deixe vazio.';
      return;
    }
    if (this.pesoLiquidoN <= 0) {
      const fmt = (n: number) => n.toFixed(3).replace('.', ',');
      this.erroTara = `A tara (${fmt(this.taraTotalN)} kg) é maior ou igual ao peso (${fmt(this.lerKg(this.peso))} kg).`;
      return;
    }
    this.erroTara = null;
    if (this.unidadeQtdComercial) {
      const q = this.qtdComercialN;
      if (!this.qtdComercial.trim() || !Number.isFinite(q) || q <= 0) {
        this.erroQtdComercial = `Informe a quantidade conferida em ${this.unidadeQtdComercial}.`;
        this.focarQtdComercial();
        return;
      }
    }
    this.erroQtdComercial = null;
    this.qtd = String(this.calcularQtdPorPeso());
    this.pararLeituraAoVivo();
    this.mostrarModalPeso = false;

    if (this.controleModoLote && !this.controle.trim()) {
      this.focarControle();
      return;
    }
    this.onQtdTab();
  }

  /**
   * V84 — em vez de pesar no coletor, manda as caixas contadas para a fila da balança. A leitura entra na conferência
   * quando o pesador pesar, no nome deste conferente (o palete sai fechado lá, com a etiqueta).
   */
  enviarBalanca(): void {
    const caixas = Number(this.caixasBalanca.replace(',', '.'));
    if (this.codprodAtual == null || this.enviandoBalanca) return;
    if (!(caixas > 0)) {
      this.erroTara = 'Informe quantas caixas vão para a balança.';
      return;
    }
    this.enviandoBalanca = true;
    const codprod = this.codprodAtual;
    this.pesagemFila
      .enviar({
        sessaoId: this.sessaoId,
        codprod,
        controle: this.controle,
        caixas,
        unidadeComercial: this.itemPendenteAtual?.unidadeComercial ?? 'CX',
        codvol: this.codvolEscanado,
        codigoBarra: this.codigoBarraEscanado,
      })
      .subscribe({
        next: (i) => {
          this.enviandoBalanca = false;
          this.caixasBalanca = '';
          this.pararLeituraAoVivo();
          this.mostrarModalPeso = false;
          this.feedback.trigger('PRODUTO_CORRETO');
          this.enviadoBalanca.emit(`${codprod} - ${i.descricao ?? ''}: ${caixas} ${i.unidadeComercial ?? 'CX'} na fila da balança`);
          this.resetarTudo();
          this.focarIdentificador();
        },
        error: (err) => {
          this.enviandoBalanca = false;
          this.erroTara = err?.error?.erro ?? 'Não mandou para a balança.';
        },
      });
  }

  /** Passo 4 (final): confirma a quantidade de verdade. */
  onQtdTab(): void {
    const qtdN = Number(this.qtd.replace(',', '.'));
    if (!this.produtoIdentificado || this.codprodAtual == null || !qtdN || qtdN <= 0) {
      // Item pesável: qtd inválida = peso inválido → reabre o modal de peso
      // (o campo de qtd é readonly, não adianta focar nele).
      if (this.precisaPeso) this.abrirModalPeso();
      else this.focarQtd();
      return;
    }
    if (this.controleModoLote && !this.controle.trim()) {
      this.focarControle();
      return;
    }
    if (this.precisaPeso && !this.peso.trim()) {
      this.abrirModalPeso();
      return;
    }
    if (this.carregando) return;

    // Peso gravado = LÍQUIDO (já descontada a tara opcional) — o mesmo que virou a quantidade.
    const pesoN = this.precisaPeso ? this.pesoLiquidoN : undefined;
    const qtdComercialN = this.precisaPeso && this.unidadeQtdComercial && this.qtdComercial.trim() ? this.qtdComercialN : null;
    // qtdN é o que o operador digitou (na unidade de conferência). O backend
    // sempre recebe a qtd na unidade BASE do produto.
    const qtdBase = this.qtdParaBase(qtdN);
    // V74 — bruto da balança e a tara (embalagens + variável): o Sankhya grava a PesoConferencia como na tela nativa.
    const pesagem = this.precisaPeso
      ? {
          pesoBruto: this.lerKg(this.peso),
          tara: Number(this.taraTotalN.toFixed(3)),
          codUma: this.taraUmaN > 0 ? this.codUmaSelecionada : null,
          qtdUma: this.taraUmaN > 0 ? this.qtdUmaN : null,
          // V77 — auditoria: peso capturado da balança ou digitado.
          origemPeso: this.pesoDaBalanca ? ('BALANCA' as const) : ('MANUAL' as const),
        }
      : null;
    this.carregando = true;
    this.separacaoService
      .conferir(
        this.tenant,
        this.sessaoId,
        this.codprodAtual,
        this.controle,
        qtdBase,
        pesoN,
        this.codvolEscanado,
        this.codigoBarraEscanado,
        qtdComercialN,
        this.unidadeQtdComercial,
        pesagem && Number.isFinite(pesagem.pesoBruto) ? pesagem : null,
      )
      .subscribe({
      next: (resultado) => {
        this.carregando = false;
        // Som/visual do resultado (conferido, divergente, fora do pedido…) é
        // decidido pela tela, que sabe como o item ficou — ver onConferido.
        this.conferido.emit(resultado);
        this.resetarTudo();
        this.focarIdentificador();
      },
      error: (err) => {
        this.carregando = false;
        const mensagem = err?.error?.erro ?? 'Falha ao confirmar a quantidade.';
        if (ehFalhaComunicacao(err)) this.feedback.trigger('ERRO', { mensagem });
        else this.feedback.trigger('OPERACAO_NAO_PERMITIDA');
        this.erroConferir.emit(mensagem);
        this.resetarTudo();
        this.focarIdentificador();
      },
    });
  }

  private codprodAtual: number | null = null;

  ngOnDestroy(): void {
    this.pararLeituraAoVivo();
  }

  // ─── Atalhos de teclado + sniffer do leitor físico (portados do projeto base) ──

  /**
   * Teclado da tela (17/11/2026, coletor). No coletor (tela ≤639px com toque) começa FECHADO — o leitor digita
   * sozinho e o teclado do Android cobria metade da tela; o operador abre no botão quando precisa digitar.
   * Computador e tablet: sempre aberto (sem efeito com teclado físico). Lembrado por aparelho.
   */
  tecladoAberto = OqScanBarComponent.tecladoInicial();

  private static tecladoInicial(): boolean {
    try {
      const salvo = localStorage.getItem('wms_coletor_teclado');
      if (salvo === 'S' || salvo === 'N') return salvo === 'S';
    } catch {
      /* sem armazenamento: usa o padrão */
    }
    return !(typeof window !== 'undefined' && window.matchMedia?.('(max-width: 639px) and (pointer: coarse)').matches);
  }

  alternarTeclado(): void {
    this.tecladoAberto = !this.tecladoAberto;
    try {
      localStorage.setItem('wms_coletor_teclado', this.tecladoAberto ? 'S' : 'N');
    } catch {
      /* ignora */
    }
    // Re-foca para o Android aplicar o novo inputmode (abre/fecha o teclado na hora).
    const campo = this.inputIdentificador?.nativeElement;
    campo?.blur();
    setTimeout(() => campo?.focus({ preventScroll: true }), 30);
  }

  private bufferSniffer = '';
  private ultimoKeydownSniffer = 0;
  private static readonly JANELA_SNIFFER_MS = 100;

  /**
   * Atalhos globais (F2/F3/F9/Esc) + sniffer do leitor físico de código de
   * barras. O sniffer só entra em ação quando o foco NÃO está num dos nossos
   * próprios campos de digitação (controle/peso/qtd) — evita atropelar
   * digitação manual legítima nesses campos; cobre o caso real que importa:
   * o leitor bipar enquanto o foco ficou em botão/body por qualquer motivo
   * (ex.: depois de fechar um popup).
   */
  @HostListener('window:keydown', ['$event'])
  onWindowKeydown(event: KeyboardEvent): void {
    if (event.ctrlKey || event.altKey || event.metaKey) return;

    switch (event.key) {
      case 'F2':
        event.preventDefault();
        this.focarIdentificador();
        return;
      case 'F3':
        event.preventDefault();
        if (this.produtoIdentificado) this.focarQtd();
        return;
      case 'F9':
        event.preventDefault();
        this.onQtdTab();
        return;
      case 'Escape':
        event.preventDefault();
        if (this.mostrarModalPeso) {
          this.pararLeituraAoVivo();
          this.mostrarModalPeso = false;
          return;
        }
        this.resetarTudo();
        this.focarIdentificador();
        return;
    }

    const alvo = event.target as HTMLElement | null;
    const emCampoProprio =
      alvo === this.inputIdentificador?.nativeElement || // já trata o próprio Enter — evita processar 2x
      alvo === this.inputPesoRef?.nativeElement ||
      alvo === this.inputQtdComercialRef?.nativeElement ||
      alvo === this.inputQtdRef?.nativeElement ||
      alvo === this.selectControleRef?.nativeElement ||
      alvo === this.inputControleLoteRef?.nativeElement;
    if (emCampoProprio) return; // digitação manual legítima nesses campos — não interceptar

    const agora = Date.now();
    const diff = agora - this.ultimoKeydownSniffer;
    this.ultimoKeydownSniffer = agora;

    if (event.key === 'Enter') {
      // Só trata como leitura de scanner se o buffer foi montado por
      // digitação RÁPIDA (< 100ms entre teclas) — digitação humana normal
      // não sustenta essa cadência, então não é confundida com bipe.
      if (this.bufferSniffer.length >= 3 && diff < OqScanBarComponent.JANELA_SNIFFER_MS) {
        event.preventDefault();
        this.codigo = this.bufferSniffer;
        this.bufferSniffer = '';
        this.onIdentificadorTab();
      } else {
        this.bufferSniffer = '';
      }
      return;
    }

    if (event.key.length === 1) {
      this.bufferSniffer = diff < OqScanBarComponent.JANELA_SNIFFER_MS ? this.bufferSniffer + event.key : event.key;
    }
  }

  private resetarTudo(): void {
    this.codigo = '';
    this.controle = '';
    this.qtd = '1';
    this.peso = '';
    this.pesoDaBalanca = false;
    this.tara = '';
    this.qtdUma = '1';
    this.erroTara = null;
    this.qtdComercial = '';
    this.erroQtdComercial = null;
    this.produtoIdentificado = false;
    this.controleModoLote = false;
    this.controlesDisponiveis = [];
    this.controleTravado = false;
    this.usaConfPesoAtual = false;
    this.codprodAtual = null;
    this.codvolEscanado = null;
    this.codigoBarraEscanado = null;
    this.codprodDaLista = null;
    this.umasDoProduto = [];
    this.codUmaSelecionada = null;
    if (this.mostrarModalPeso) {
      this.pararLeituraAoVivo();
      this.mostrarModalPeso = false;
    }
  }

  private focarIdentificador(): void {
    setTimeout(() => this.inputIdentificador?.nativeElement.focus({ preventScroll: true }));
  }

  private focarControle(): void {
    setTimeout(() => {
      if (this.controleModoLote) {
        this.inputControleLoteRef?.nativeElement.focus({ preventScroll: true });
      } else {
        this.selectControleRef?.nativeElement.focus({ preventScroll: true });
      }
    });
  }

  private focarPeso(): void {
    setTimeout(() => {
      this.inputPesoRef?.nativeElement.focus({ preventScroll: true });
      this.inputPesoRef?.nativeElement.select();
    });
  }

  private focarQtd(): void {
    setTimeout(() => {
      this.inputQtdRef?.nativeElement.focus({ preventScroll: true });
      this.inputQtdRef?.nativeElement.select();
    });
  }
}
