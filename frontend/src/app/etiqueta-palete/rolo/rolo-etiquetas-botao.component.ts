import { Component, ElementRef, HostListener, Input, ViewChild, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { PaletesService } from '../../paletes/paletes.service';
import { OqIconComponent } from '../../shared/icons/oq-icon.component';

/**
 * Acesso rápido "Etiquetas de palete" (30/11/2026): quantidade → reserva os códigos e abre a impressão do rolo.
 * Usado no Recebimento (computador e coletor) e na Pesagem (computador da doca, que tem impressora).
 * 01/12/2026: botão menor e painel suspenso (quantidade com −/+, atalhos, Imprimir) no lugar do formulário que abria
 * no meio da barra. `alinhar="direita"` quando o botão fica no canto direito da barra (Entrada).
 */
@Component({
  selector: 'oq-rolo-etiquetas',
  standalone: true,
  imports: [FormsModule, OqIconComponent],
  template: `
    <button
      type="button"
      class="re-botao"
      [class.re-botao--aberto]="aberto()"
      (click)="alternar()"
      [attr.aria-expanded]="aberto()"
      aria-haspopup="dialog"
    >
      <oq-icon name="impressora" [size]="14" />
      {{ rotulo }}
    </button>

    @if (aberto()) {
      <form
        class="re-painel"
        [class.re-painel--direita]="alinhar === 'direita'"
        role="dialog"
        aria-label="Imprimir etiquetas de palete"
        (ngSubmit)="imprimir()"
      >
        <div class="re-painel__topo">
          <span class="re-painel__titulo">Etiquetas de palete</span>
          <button type="button" class="re-fechar" (click)="fechar()" aria-label="Fechar">
            <oq-icon name="x" [size]="14" />
          </button>
        </div>
        <p class="re-painel__ajuda">Códigos em branco para colar no palete e bipar na conferência.</p>

        <label class="re-rotulo" for="re-qtd">Quantidade</label>
        <div class="re-qtd">
          <button type="button" class="re-qtd__passo" (click)="somar(-1)" [disabled]="qtd <= 1" aria-label="Menos uma">−</button>
          <input
            #inputQtd
            id="re-qtd"
            name="qtd"
            type="number"
            min="1"
            max="500"
            inputmode="numeric"
            [(ngModel)]="qtd"
            (ngModelChange)="erro.set(null)"
          />
          <button type="button" class="re-qtd__passo" (click)="somar(1)" [disabled]="qtd >= 500" aria-label="Mais uma">+</button>
        </div>
        <div class="re-atalhos" role="group" aria-label="Quantidades comuns">
          @for (n of atalhos; track n) {
            <button type="button" class="re-atalho" [class.re-atalho--ativo]="qtd === n" (click)="qtd = n; erro.set(null)">{{ n }}</button>
          }
        </div>

        @if (erro()) {
          <span class="re-erro" role="alert"><oq-icon name="circle-alert" [size]="13" /> {{ erro() }}</span>
        }

        <div class="re-acoes">
          <button type="button" class="re-acao" (click)="fechar()">Cancelar</button>
          <button type="submit" class="re-acao re-acao--principal" [disabled]="ocupado()">
            {{ ocupado() ? 'Gerando…' : 'Imprimir ' + (qtdValida() ? qtdInteira() + ' ' : '') + (qtdInteira() === 1 ? 'etiqueta' : 'etiquetas') }}
          </button>
        </div>
      </form>
    }
  `,
  styles: [`
    :host { position: relative; display: inline-block; }

    .re-botao {
      display: inline-flex; align-items: center; gap: 6px; height: var(--re-altura, 30px); padding: var(--re-padding, 0 10px);
      border: 1px solid var(--oq-border); border-radius: var(--oq-radius-input); background: var(--oq-surface);
      color: var(--oq-text-primary); font-family: var(--oq-font-body); font-size: var(--re-fonte, 12px); font-weight: 600;
      white-space: nowrap; cursor: pointer; transition: border-color .15s, color .15s, background-color .15s;
    }
    .re-botao:active { background: var(--oq-surface-2); }
    .re-botao:hover, .re-botao--aberto { border-color: var(--oq-brand-accent); color: var(--oq-brand-text); }
    .re-botao:focus-visible { outline: 2px solid var(--oq-brand-accent); outline-offset: 1px; }

    .re-painel {
      position: absolute; top: calc(100% + 6px); left: 0; z-index: 30;
      display: flex; flex-direction: column; gap: 8px;
      width: 272px; max-width: calc(100vw - 32px); padding: 14px;
      background: var(--oq-surface); border: 1px solid var(--oq-border); border-radius: var(--oq-radius-block);
      box-shadow: 0 8px 24px rgba(24, 23, 28, 0.14);
      font-family: var(--oq-font-body); color: var(--oq-text-primary);
    }
    .re-painel--direita { left: auto; right: 0; }

    .re-painel__topo { display: flex; align-items: center; justify-content: space-between; }
    .re-painel__titulo { font-size: 14px; font-weight: 600; }
    .re-fechar {
      display: grid; place-items: center; width: 26px; height: 26px; border: none; border-radius: var(--oq-radius-input);
      background: transparent; color: var(--oq-text-secondary); cursor: pointer;
    }
    .re-fechar:hover { background: var(--oq-surface-2); color: var(--oq-text-primary); }
    .re-painel__ajuda { margin: -2px 0 4px; font-size: 12px; line-height: 1.4; color: var(--oq-text-secondary); }

    .re-rotulo {
      font-family: var(--oq-font-mono); font-size: 11px; font-weight: 500; letter-spacing: 0.08em;
      text-transform: uppercase; color: var(--oq-text-secondary);
    }
    .re-qtd { display: grid; grid-template-columns: 38px 1fr 38px; height: 38px; }
    .re-qtd__passo {
      border: 1px solid var(--oq-border); background: var(--oq-surface-2); color: var(--oq-text-primary);
      font-size: 18px; line-height: 1; cursor: pointer;
    }
    .re-qtd__passo:first-child { border-radius: var(--oq-radius-input) 0 0 var(--oq-radius-input); }
    .re-qtd__passo:last-child { border-radius: 0 var(--oq-radius-input) var(--oq-radius-input) 0; }
    .re-qtd__passo:hover:not(:disabled) { background: var(--oq-bg-page); }
    .re-qtd__passo:disabled { color: var(--oq-text-secondary); cursor: not-allowed; }
    .re-qtd input {
      min-width: 0; border: 1px solid var(--oq-border); border-left: none; border-right: none;
      background: var(--oq-surface); color: var(--oq-text-primary); text-align: center;
      font-family: var(--oq-font-mono); font-size: 16px; font-weight: 600; -moz-appearance: textfield;
    }
    .re-qtd input::-webkit-outer-spin-button, .re-qtd input::-webkit-inner-spin-button { -webkit-appearance: none; margin: 0; }
    .re-qtd input:focus { outline: 2px solid var(--oq-brand-accent); outline-offset: -2px; }

    .re-atalhos { display: grid; grid-template-columns: repeat(4, 1fr); gap: 4px; }
    .re-atalho {
      height: 28px; border: 1px solid var(--oq-border); border-radius: var(--oq-radius-input);
      background: var(--oq-surface); color: var(--oq-text-secondary);
      font-family: var(--oq-font-mono); font-size: 12px; font-weight: 500; cursor: pointer;
    }
    .re-atalho:hover { color: var(--oq-text-primary); border-color: var(--oq-border-strong); }
    .re-atalho--ativo { border-color: var(--oq-brand-accent); color: var(--oq-brand-text); font-weight: 600; }

    .re-erro { display: flex; align-items: center; gap: 6px; font-size: 12px; color: var(--oq-critical-foreground); }

    .re-acoes { display: flex; justify-content: flex-end; gap: 8px; margin-top: 6px; padding-top: 12px; border-top: 1px solid var(--oq-border); }
    .re-acao {
      height: 34px; padding: 0 12px; border: 1px solid var(--oq-border); border-radius: var(--oq-radius-input);
      background: var(--oq-surface); color: var(--oq-text-primary); font-family: var(--oq-font-body);
      font-size: 13px; font-weight: 600; cursor: pointer;
    }
    .re-acao:hover:not(:disabled) { background: var(--oq-surface-2); }
    .re-acao--principal { background: var(--oq-brand); border-color: var(--oq-brand); color: var(--oq-brand-ink); }
    .re-acao--principal:hover:not(:disabled) { background: var(--oq-brand-hover); }
    .re-acao:disabled { opacity: 0.6; cursor: wait; }
    .re-acao:focus-visible, .re-atalho:focus-visible, .re-qtd__passo:focus-visible, .re-fechar:focus-visible {
      outline: 2px solid var(--oq-brand-accent); outline-offset: 1px;
    }
  `],
})
export class RoloEtiquetasBotaoComponent {
  private readonly api = inject(PaletesService);
  private readonly host = inject(ElementRef<HTMLElement>);

  /** Lado em que o painel abre: 'direita' quando o botão está no canto direito da barra. */
  @Input() alinhar: 'esquerda' | 'direita' = 'esquerda';

  /** Texto do botão (03/12/2026: a Pesagem usa só "Imprimir"). Altura/fonte via --re-altura, --re-fonte, --re-padding. */
  @Input() rotulo = 'Etiquetas de palete';

  @ViewChild('inputQtd') private inputQtd?: ElementRef<HTMLInputElement>;

  readonly aberto = signal(false);
  readonly ocupado = signal(false);
  readonly erro = signal<string | null>(null);
  readonly atalhos = [10, 20, 50, 100];
  qtd = 20;

  qtdInteira(): number {
    return Math.floor(Number(this.qtd));
  }

  qtdValida(): boolean {
    const n = this.qtdInteira();
    return n >= 1 && n <= 500;
  }

  alternar(): void {
    if (this.aberto()) return this.fechar();
    this.erro.set(null);
    this.aberto.set(true);
    setTimeout(() => this.inputQtd?.nativeElement.select());
  }

  fechar(): void {
    if (this.ocupado()) return;
    this.aberto.set(false);
    this.erro.set(null);
  }

  somar(d: number): void {
    const n = (this.qtdValida() ? this.qtdInteira() : 0) + d;
    this.qtd = Math.min(500, Math.max(1, n));
    this.erro.set(null);
  }

  @HostListener('document:keydown.escape')
  aoEsc(): void {
    if (this.aberto()) this.fechar();
  }

  @HostListener('document:click', ['$event'])
  aoClicarFora(ev: MouseEvent): void {
    if (this.aberto() && !this.host.nativeElement.contains(ev.target as Node)) this.fechar();
  }

  imprimir(): void {
    if (!this.qtdValida()) return this.erro.set('Informe de 1 a 500 etiquetas.');
    const n = this.qtdInteira();
    this.ocupado.set(true);
    this.erro.set(null);
    this.api.gerarRolo(n).subscribe({
      next: (l) => {
        this.ocupado.set(false);
        this.aberto.set(false);
        window.open(`/etiquetas-palete/rolo?n=${l.map((e) => e.uma).join(',')}`, '_blank');
      },
      error: (e) => {
        this.ocupado.set(false);
        this.erro.set(e?.error?.erro ?? 'Não gerou as etiquetas.');
      },
    });
  }
}
