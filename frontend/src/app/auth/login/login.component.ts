import { AfterViewInit, Component, DestroyRef, ElementRef, ViewChild, computed, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Router } from '@angular/router';
import { AuthService } from '../auth.service';
import { HttpClient } from '@angular/common/http';
import { OqSpinnerComponent } from '../../shared/icons/oq-spinner.component';
import { OqIconComponent } from '../../shared/icons/oq-icon.component';
import { HttpErrorResponse } from '@angular/common/http';
import { VERSAO } from '../../shared/app-header/versao.gerada';

const CHAVE_TENANT = 'wms_tenant_slug';
/** Este deploy só serve o tenant negri — sem seletor de tenant nem dependência do cache do navegador pro login por crachá. */
const TENANT_PADRAO = 'negri';

type AbaLogin = 'senha' | 'cracha';

/** Preferências DO APARELHO (não da sessão — o logout não apaga): última aba usada e último e-mail que entrou. */
const CHAVE_ABA = 'wms_login_aba';
const CHAVE_EMAIL = 'wms_login_email';

/** Diferencia "servidor fora/sem rede" de credencial errada — antes tudo virava "Falha ao entrar". */
function mensagemErro(err: unknown, padrao: string): string {
  const e = err as HttpErrorResponse;
  if (e?.status === 0) return 'Sem conexão com o servidor. Verifique a rede e tente de novo.';
  if (e?.status >= 500) return 'Servidor indisponível no momento. Tente de novo em instantes.';
  return e?.error?.erro ?? padrao;
}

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
  @ViewChild('inputSenha') private inputSenha?: ElementRef<HTMLInputElement>;

  readonly aba = signal<AbaLogin>(localStorage.getItem(CHAVE_ABA) === 'cracha' ? 'cracha' : 'senha');

  email = localStorage.getItem(CHAVE_EMAIL) ?? '';
  senha = '';
  carregando = signal(false);
  readonly mostrarSenha = signal(false);
  readonly capsLock = signal(false);
  readonly versao = VERSAO.numero === 'dev' ? 'versão de desenvolvimento' : `v${VERSAO.numero}`;
  erro = signal<string | null>(null);

  private readonly http = inject(HttpClient);

  /** V91: login por e-mail com a flag ligada → pede a nova senha antes de entrar. */
  readonly redefinindo = signal(false);
  novaSenha = '';
  confirmaSenha = '';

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
    // E-mail lembrado: o cursor já vai para a senha.
    else if (this.email) setTimeout(() => this.inputSenha?.nativeElement.focus());
  }

  trocarAba(aba: AbaLogin): void {
    this.aba.set(aba);
    localStorage.setItem(CHAVE_ABA, aba);
    this.capsLock.set(false);
    this.erro.set(null);
    if (aba === 'cracha') setTimeout(() => this.focarCracha());
  }

  /** Caps Lock ligado no campo de senha (o teclado do tablet nem sempre mostra). */
  verificarCapsLock(ev: KeyboardEvent): void {
    if (typeof ev.getModifierState === 'function') this.capsLock.set(ev.getModifierState('CapsLock'));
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
        localStorage.setItem(CHAVE_EMAIL, this.email.trim());
        this.carregando.set(false);
        if (this.auth.usuario()?.deveRedefinirSenha) {
          this.novaSenha = '';
          this.confirmaSenha = '';
          this.redefinindo.set(true);
          return;
        }
        this.router.navigate([this.auth.usuario()?.perfil === 'TV' ? '/tv' : '/fila-tarefas']);
      },
      error: (err) => {
        this.carregando.set(false);
        this.erro.set(mensagemErro(err, 'Falha ao entrar.'));
      },
    });
  }

  salvarNovaSenha(): void {
    const id = this.auth.usuario()?.id;
    if (!id || this.carregando()) return;
    if (this.novaSenha.length < 6) return this.erro.set('A nova senha precisa ter pelo menos 6 caracteres.');
    if (this.novaSenha !== this.confirmaSenha) return this.erro.set('As senhas não conferem.');
    if (this.novaSenha === this.senha) return this.erro.set('A nova senha precisa ser diferente da atual.');
    this.carregando.set(true);
    this.erro.set(null);
    this.http.post(`/api/usuarios/${id}/alterar-senha`, { senhaAtual: this.senha, senhaNova: this.novaSenha }).subscribe({
      next: () => {
        this.carregando.set(false);
        this.redefinindo.set(false);
        this.senha = '';
        this.auth.senhaRedefinida();
        this.router.navigate([this.auth.usuario()?.perfil === 'TV' ? '/tv' : '/fila-tarefas']);
      },
      error: (err) => {
        this.carregando.set(false);
        this.erro.set(mensagemErro(err, 'Falha ao trocar a senha.'));
      },
    });
  }

  cancelarRedefinicao(): void {
    this.redefinindo.set(false);
    this.senha = '';
    this.erro.set(null);
    this.auth.logout();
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
        this.erro.set(mensagemErro(err, 'Crachá não reconhecido.'));
        this.focarCracha();
      },
    });
  }
}
