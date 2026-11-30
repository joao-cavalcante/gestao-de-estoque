import { DecimalPipe } from '@angular/common';
import { Component, OnDestroy, OnInit, computed, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Subscription } from 'rxjs';
import { AuthService } from '../auth/auth.service';
import { Balanca } from '../balancas/balanca.model';
import { BalancaService } from '../balancas/balanca.service';
import { LocalScaleService } from '../balancas/local-scale.service';
import { RoloEtiquetasBotaoComponent } from '../etiqueta-palete/rolo/rolo-etiquetas-botao.component';
import { Uma } from '../separacao/separacao.model';
import { SeparacaoService } from '../separacao/separacao.service';
import { OqIconComponent } from '../shared/icons/oq-icon.component';
import { OqSpinnerComponent } from '../shared/icons/oq-spinner.component';
import { ItemFila, PesagemFilaService } from './pesagem-fila.service';

const LS_BALANCA = 'wms_pesagem_balanca';

/**
 * Pesagem (computador da balança). Fila dos pesáveis que os conferentes mandaram do coletor; a pesagem segue o pop-up
 * de peso da conferência (30/11/2026: "parecer igual a antiga"): Manual/Balança, peso, embalagem (UMA) × quantidade e
 * tara variável → líquido. O peso entra na conferência no nome do conferente e no palete em que ele estava; não
 * imprime etiqueta (o palete já tem a do rolo — só imprime quando o palete nasceu agora, sem etiqueta).
 */
@Component({
  selector: 'app-pesagem-fila',
  standalone: true,
  imports: [FormsModule, DecimalPipe, OqIconComponent, OqSpinnerComponent, RoloEtiquetasBotaoComponent],
  templateUrl: './pesagem-fila.component.html',
  styleUrl: './pesagem-fila.component.scss',
})
export class PesagemFilaComponent implements OnInit, OnDestroy {
  private readonly api = inject(PesagemFilaService);
  private readonly balancaService = inject(BalancaService);
  private readonly localScale = inject(LocalScaleService);
  private readonly separacao = inject(SeparacaoService);
  private readonly auth = inject(AuthService);

  readonly fila = signal<ItemFila[]>([]);
  readonly carregando = signal(true);
  readonly selecionadoId = signal<string | null>(null);
  readonly selecionado = computed(() => this.fila().find((i) => i.id === this.selecionadoId()) ?? null);
  readonly ocupado = signal(false);
  readonly aviso = signal<{ tom: 'ok' | 'erro'; texto: string } | null>(null);

  readonly balancas = signal<Balanca[]>([]);
  balancaId: string | null = null;
  modo: 'manual' | 'balanca' = 'manual';
  readonly aoVivo = signal<{ peso: number; estavel: boolean } | null>(null);

  peso = '';
  private pesoDaBalanca = false;
  /** Embalagens (UMA) do produto, da conferência; a quantidade vem com as caixas contadas. */
  readonly umas = signal<Uma[]>([]);
  codUma: number | null = null;
  qtdUma = '';
  taraVariavel = '';
  private umasPorSessao = new Map<string, Uma[]>();

  private timer?: ReturnType<typeof setInterval>;
  private subs: Subscription[] = [];

  get balanca(): Balanca | null {
    return this.balancas().find((b) => b.id === this.balancaId) ?? null;
  }

  get umaSel(): Uma | null {
    return this.umas().find((u) => u.coduma === this.codUma) ?? null;
  }

  get brutoN(): number {
    return this.num(this.peso);
  }
  get pesoUmaN(): number {
    return this.umaSel?.peso != null ? Number(this.umaSel.peso) || 0 : 0;
  }
  get qtdUmaN(): number {
    return Math.floor(this.num(this.qtdUma) || 0);
  }
  get taraEmbalagensN(): number {
    return this.pesoUmaN > 0 && this.qtdUmaN > 0 ? this.pesoUmaN * this.qtdUmaN : 0;
  }
  get taraVariavelN(): number {
    return this.num(this.taraVariavel) || 0;
  }
  get liquido(): number {
    return Number((this.brutoN - this.taraEmbalagensN - this.taraVariavelN).toFixed(3));
  }

  ngOnInit(): void {
    this.carregar();
    this.timer = setInterval(() => this.carregar(), 5000);
    this.balancaService.listarMinhas(null).subscribe({
      next: (b) => {
        this.balancas.set(b);
        const lembrada = this.ler(LS_BALANCA);
        this.balancaId = b.some((x) => x.id === lembrada) ? lembrada : b.length === 1 ? b[0].id : null;
        if (this.balancaId) this.modo = 'balanca';
        this.ligarBalanca();
      },
      error: () => this.balancas.set([]),
    });
  }

  ngOnDestroy(): void {
    if (this.timer) clearInterval(this.timer);
    this.desligarBalanca();
  }

  carregar(): void {
    this.api.listar().subscribe({
      next: (f) => {
        this.fila.set(f);
        this.carregando.set(false);
        if (this.selecionadoId() && !f.some((i) => i.id === this.selecionadoId())) this.selecionadoId.set(null);
        if (!this.selecionadoId() && f.length) this.selecionar(f[0]);
      },
      error: () => this.carregando.set(false),
    });
  }

  selecionar(i: ItemFila): void {
    this.selecionadoId.set(i.id);
    this.peso = '';
    this.pesoDaBalanca = false;
    this.taraVariavel = '';
    this.qtdUma = String(i.caixas);
    this.carregarUmas(i);
  }

  private carregarUmas(i: ItemFila): void {
    const aplicar = (todas: Uma[]) => {
      const doProduto = todas.filter((u) => u.codprod === i.codprod);
      this.umas.set(doProduto);
      this.codUma = (doProduto.find((u) => u.padrao) ?? doProduto[0])?.coduma ?? null;
    };
    const cache = this.umasPorSessao.get(i.sessaoId);
    if (cache) return aplicar(cache);
    const tenant = this.auth.obterTenantSlug();
    if (!tenant) return aplicar([]);
    this.separacao.buscarUma(tenant, i.sessaoId).subscribe({
      next: (u) => {
        this.umasPorSessao.set(i.sessaoId, u);
        if (this.selecionadoId() === i.id) aplicar(u);
      },
      error: () => aplicar([]),
    });
  }

  trocarBalanca(id: string | null): void {
    this.desligarBalanca();
    this.balancaId = id;
    if (id) this.gravar(LS_BALANCA, id);
    this.modo = id ? 'balanca' : 'manual';
    this.aoVivo.set(null);
    this.ligarBalanca();
  }

  /** Serial/TCP: peso contínuo do agente local (preenche o peso quando estável). HTTP: "Obter da balança". */
  private ligarBalanca(): void {
    const b = this.balanca;
    if (!b || b.tipoComunicacao === 'HTTP' || !b.portaCom) return;
    const porta = b.portaCom;
    this.localScale.conectar();
    this.localScale.subscribe(porta);
    this.subs.push(
      this.localScale.peso$.subscribe((l) => {
        if (l.portaCom !== porta) return;
        this.aoVivo.set({ peso: l.peso, estavel: l.estavel });
        if (this.modo === 'balanca' && l.estavel && l.peso > 0) {
          this.peso = l.peso.toFixed(3);
          this.pesoDaBalanca = true;
        }
      }),
    );
  }

  private desligarBalanca(): void {
    this.subs.forEach((s) => s.unsubscribe());
    this.subs = [];
    const b = this.balanca;
    if (b?.portaCom && b.tipoComunicacao !== 'HTTP') this.localScale.unsubscribe(b.portaCom);
  }

  obterPeso(): void {
    const b = this.balanca;
    if (!b) return;
    if (b.tipoComunicacao === 'HTTP') {
      this.ocupado.set(true);
      this.balancaService.capturarPeso(b.id, null).subscribe({
        next: (r) => {
          this.ocupado.set(false);
          this.peso = String(r.peso);
          this.pesoDaBalanca = true;
        },
        error: () => {
          this.ocupado.set(false);
          this.aviso.set({ tom: 'erro', texto: 'Falha ao ler o peso da balança.' });
        },
      });
      return;
    }
    const v = this.aoVivo();
    if (!v || v.peso <= 0) return this.aviso.set({ tom: 'erro', texto: 'A balança não está mandando peso.' });
    if (!v.estavel) return this.aviso.set({ tom: 'erro', texto: 'Peso ainda instável: aguarde parar.' });
    this.peso = v.peso.toFixed(3);
    this.pesoDaBalanca = true;
  }

  onPesoDigitado(): void {
    this.pesoDaBalanca = false;
  }

  confirmar(): void {
    const i = this.selecionado();
    if (!i || this.ocupado()) return;
    if (!(this.brutoN > 0)) return this.aviso.set({ tom: 'erro', texto: 'Informe o peso.' });
    if (this.pesoUmaN > 0 && this.qtdUma.trim() && (!Number.isInteger(this.num(this.qtdUma)) || this.qtdUmaN < 0)) {
      return this.aviso.set({ tom: 'erro', texto: 'Qtd. de embalagens inválida (número inteiro).' });
    }
    if (this.liquido <= 0) return this.aviso.set({ tom: 'erro', texto: 'A tara é maior ou igual ao peso.' });
    const tara = Number((this.taraEmbalagensN + this.taraVariavelN).toFixed(3));
    this.ocupado.set(true);
    this.api
      .pesar(i.id, this.brutoN, tara, this.pesoDaBalanca ? 'BALANCA' : 'MANUAL', this.taraEmbalagensN > 0 ? this.codUma : null, this.taraEmbalagensN > 0 ? this.qtdUmaN : null)
      .subscribe({
        next: (r) => {
          this.ocupado.set(false);
          const kg = r.pesoLiquido.toLocaleString('pt-BR', { minimumFractionDigits: 3, maximumFractionDigits: 3 });
          this.aviso.set({ tom: 'ok', texto: `${i.codprod} pesado: ${kg} kg${r.palete ? ' · palete ' + r.palete.uma : ''}` });
          // Palete do rolo já tem etiqueta; só imprime o palete que nasceu agora.
          if (r.palete && !r.palete.impresso) window.open(`/etiquetas-palete?ids=${r.palete.id}`, '_blank');
          this.selecionadoId.set(null);
          this.peso = '';
          this.carregar();
        },
        error: (e) => {
          this.ocupado.set(false);
          this.aviso.set({ tom: 'erro', texto: e?.error?.erro ?? 'Não gravou a pesagem.' });
          this.carregar();
        },
      });
  }

  cancelar(i: ItemFila): void {
    this.api.cancelar(i.id).subscribe({
      next: () => {
        this.aviso.set({ tom: 'ok', texto: `Item ${i.codprod} retirado da fila` });
        this.carregar();
      },
      error: (e) => this.aviso.set({ tom: 'erro', texto: e?.error?.erro ?? 'Não retirou da fila.' }),
    });
  }

  minutos(iso: string): string {
    const m = Math.max(0, Math.round((Date.now() - new Date(iso).getTime()) / 60000));
    return m < 1 ? 'agora' : m < 60 ? `${m} min` : `${Math.floor(m / 60)} h ${m % 60} min`;
  }

  /** "1.234,5" / "1234,5" / "1234.5" → número. */
  private num(s: string): number {
    const t = String(s ?? '').trim();
    return Number(t.includes(',') ? t.replace(/\./g, '').replace(',', '.') : t);
  }

  private ler(k: string): string | null {
    try {
      return localStorage.getItem(k);
    } catch {
      return null;
    }
  }

  private gravar(k: string, v: string): void {
    try {
      localStorage.setItem(k, v);
    } catch {
      /* sem armazenamento */
    }
  }
}
