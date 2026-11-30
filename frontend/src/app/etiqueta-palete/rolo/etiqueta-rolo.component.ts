import { Component, OnInit, inject, signal } from '@angular/core';
import { ActivatedRoute } from '@angular/router';
import { ET_COMPONENTES } from '../../shared/etiqueta/et-componentes';

/**
 * Rolo de etiquetas de palete (30/11/2026): só o código (P + 7 dígitos) em barras, impresso de antemão. Na conferência
 * da compra o conferente cola no palete e bipa — abre o palete; a próxima etiqueta bipada fecha o anterior.
 * /etiquetas-palete/rolo?n=P0000123,P0000124 — os códigos já reservados pelo backend (POST /api/paletes/rolo).
 */
@Component({
  selector: 'app-etiqueta-rolo',
  standalone: true,
  imports: [...ET_COMPONENTES],
  template: `
    <div class="pl-toolbar">
      <button type="button" class="pl-toolbar__print" (click)="imprimir()">Imprimir</button>
      <span>{{ codigos().length }} etiqueta(s) de palete em branco</span>
    </div>
    @for (c of codigos(); track c) {
      <div class="pl">
        <oq-et-cabecalho [data]="agora" selo="PALETE" />
        <section class="pl__produto">
          <span class="pl__rotulo">PALETE</span>
          <span class="pl__rolo-codigo">{{ c }}</span>
          <span class="pl__rotulo">Cole no palete e bipe na conferência</span>
        </section>
        <section class="pl__barras">
          <oq-et-barras [texto]="c" [altura]="22" />
        </section>
      </div>
    }
  `,
  styleUrl: '../etiqueta-palete.component.scss',
  styles: [`.pl__rolo-codigo { font-size: 40pt; font-weight: 800; letter-spacing: 2px; line-height: 1.1; }`],
})
export class EtiquetaRoloComponent implements OnInit {
  private readonly route = inject(ActivatedRoute);
  readonly codigos = signal<string[]>([]);
  readonly agora = new Date().toLocaleString('pt-BR');

  ngOnInit(): void {
    const n = (this.route.snapshot.queryParamMap.get('n') ?? '').split(',').map((x) => x.trim().toUpperCase()).filter((x) => /^P\d{7}$/.test(x));
    this.codigos.set(n);
    if (n.length) void this.imprimirQuandoPronto();
  }

  /**
   * 30/11/2026: a impressão saía em branco na aba nova — o print disparava antes de a página terminar de carregar.
   * Espera a carga da página, as fontes e as imagens (logo, barras) e dois quadros de desenho.
   */
  private async imprimirQuandoPronto(): Promise<void> {
    if (document.readyState !== 'complete') await new Promise<void>((r) => window.addEventListener('load', () => r(), { once: true }));
    try {
      await (document as Document & { fonts?: { ready: Promise<unknown> } }).fonts?.ready;
    } catch {
      /* sem API de fontes */
    }
    await Promise.all(
      Array.from(document.images).filter((i) => !i.complete).map((i) => new Promise<void>((r) => { i.onload = i.onerror = () => r(); })),
    );
    await new Promise<void>((r) => requestAnimationFrame(() => requestAnimationFrame(() => r())));
    window.print();
  }

  imprimir(): void {
    window.print();
  }
}
