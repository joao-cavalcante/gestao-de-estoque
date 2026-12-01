import { AfterViewInit, Component, DestroyRef, ElementRef, ViewChild, computed, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Router } from '@angular/router';
import { AuthService } from '../auth.service';
import { OqSpinnerComponent } from '../../shared/icons/oq-spinner.component';
import { OqIconComponent } from '../../shared/icons/oq-icon.component';

const CHAVE_TENANT = 'wms_tenant_slug';
/** Este deploy só serve o tenant negri — sem seletor de tenant nem dependência do cache do navegador pro login por crachá. */
const TENANT_PADRAO = 'negri';

type AbaLogin = 'senha' | 'cracha';

@Component({
  selector: 'app-login',
  standalone: true,
  imports: [FormsModule, OqSpinnerComponent, OqIconComponent],
  templateUrl: './login.component.html',
  styleUrl: './login.component.scss',
})
export class LoginComponent implements AfterViewInit {
  private readonly auth = inject(AuthService);
  private readonly router = inject(Router);

  @ViewChild('inputCracha') private inputCracha?: ElementRef<HTMLInputElement>;

  readonly aba = signal<AbaLogin>('senha');

  email = '';
  senha = '';
  carregando = signal(false);
  erro = signal<string | null>(null);

  readonly tenantSlug = localStorage.getItem(CHAVE_TENANT) ?? TENANT_PADRAO;
  crachaoCodigo = '';

  /** Data e hora no rodapé do painel (horário do navegador = Brasília na operação). Atualiza a cada 15 s. */
  private readonly agora = signal(new Date());
  readonly dataHora = computed(() => {
    const d = this.agora();
    const data = d.toLocaleDateString('pt-BR', { weekday: 'short', day: '2-digit', month: '2-digit', year: 'numeric' });
    const hora = d.toLocaleTimeString('pt-BR', { hour: '2-digit', minute: '2-digit' });
    return `${data.replace('.', '')} · ${hora}`;
  });

  constructor() {
    const timer = setInterval(() => this.agora.set(new Date()), 15_000);
    inject(DestroyRef).onDestroy(() => clearInterval(timer));
  }

  ngAfterViewInit(): void {
    if (this.aba() === 'cracha') this.focarCracha();
  }

  trocarAba(aba: AbaLogin): void {
    this.aba.set(aba);
    this.erro.set(null);
    if (aba === 'cracha') setTimeout(() => this.focarCracha());
  }

  private focarCracha(): void {
    this.inputCracha?.nativeElement.focus();
  }

  entrar(): void {
    if (!this.email || !this.senha) return;
    this.carregando.set(true);
    this.erro.set(null);

    this.auth.login(this.email, this.senha).subscribe({
      next: () => {
        this.carregando.set(false);
        this.router.navigate([this.auth.usuario()?.perfil === 'TV' ? '/tv' : '/fila-tarefas']);
      },
      error: (err) => {
        this.carregando.set(false);
        this.erro.set(err?.error?.erro ?? 'Falha ao entrar.');
      },
    });
  }

  entrarComCracha(): void {
    const codigo = this.crachaoCodigo.trim();
    if (!codigo || this.carregando() || !this.tenantSlug) return;
    this.carregando.set(true);
    this.erro.set(null);

    this.auth.loginCracha(this.tenantSlug, codigo).subscribe({
      next: () => {
        this.crachaoCodigo = '';
        this.carregando.set(false);
        this.router.navigate([this.auth.usuario()?.perfil === 'TV' ? '/tv' : '/fila-tarefas']);
      },
      error: (err) => {
        this.crachaoCodigo = '';
        this.carregando.set(false);
        this.erro.set(err?.error?.erro ?? 'Crachá não reconhecido.');
        this.focarCracha();
      },
    });
  }
}
