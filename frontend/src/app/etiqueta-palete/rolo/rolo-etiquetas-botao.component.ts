import { Component, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { PaletesService } from '../../paletes/paletes.service';
import { OqIconComponent } from '../../shared/icons/oq-icon.component';

/**
 * Acesso rápido "Etiquetas de palete" (30/11/2026): quantidade → reserva os códigos e abre a impressão do rolo.
 * Usado no Recebimento (computador e coletor) e na Pesagem (computador da doca, que tem impressora).
 */
@Component({
  selector: 'oq-rolo-etiquetas',
  standalone: true,
  imports: [FormsModule, OqIconComponent],
  template: `
    @if (!aberto()) {
      <button type="button" class="re-botao" (click)="aberto.set(true)"><oq-icon name="impressora" [size]="16" /> Etiquetas de palete</button>
    } @else {
      <form class="re-form" (ngSubmit)="imprimir()">
        <label>Quantas etiquetas?
          <input name="qtd" type="number" min="1" max="500" [(ngModel)]="qtd" inputmode="numeric" />
        </label>
        <button type="submit" class="re-botao re-botao--principal" [disabled]="ocupado()">Imprimir</button>
        <button type="button" class="re-botao" (click)="aberto.set(false)">Cancelar</button>
        @if (erro()) { <span class="re-erro">{{ erro() }}</span> }
      </form>
    }
  `,
  styles: [`
    :host { display: inline-block; }
    .re-botao { display: inline-flex; align-items: center; gap: 6px; padding: 8px 12px; border: 1px solid var(--oq-border);
      border-radius: var(--oq-radius-input); background: var(--oq-surface); color: var(--oq-text); font: inherit; font-weight: 600; cursor: pointer; }
    .re-botao--principal { background: var(--oq-brand); color: var(--oq-brand-ink); border-color: var(--oq-brand); }
    .re-form { display: inline-flex; flex-wrap: wrap; align-items: center; gap: 8px; }
    .re-form label { display: inline-flex; align-items: center; gap: 6px; font-size: 13px; color: var(--oq-text-muted); }
    .re-form input { width: 80px; padding: 6px 8px; border: 1px solid var(--oq-border); border-radius: var(--oq-radius-input);
      background: var(--oq-surface); color: var(--oq-text); font: inherit; }
    .re-erro { color: #c62828; font-size: 13px; }
  `],
})
export class RoloEtiquetasBotaoComponent {
  private readonly api = inject(PaletesService);
  readonly aberto = signal(false);
  readonly ocupado = signal(false);
  readonly erro = signal<string | null>(null);
  qtd = 20;

  imprimir(): void {
    const n = Math.floor(Number(this.qtd));
    if (!(n >= 1 && n <= 500)) return this.erro.set('Entre 1 e 500.');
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
