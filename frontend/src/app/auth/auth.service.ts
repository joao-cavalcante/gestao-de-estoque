import { HttpClient } from '@angular/common/http';
import { Injectable, inject, signal } from '@angular/core';
import { Router } from '@angular/router';
import { Observable, tap } from 'rxjs';
import { LoginResponse, Usuario } from './auth.model';

const CHAVE_TOKEN = 'wms_token';
const CHAVE_USUARIO = 'wms_usuario';
const CHAVE_TENANT = 'wms_tenant_slug';

@Injectable({ providedIn: 'root' })
export class AuthService {
  private readonly http = inject(HttpClient);
  private readonly router = inject(Router);

  readonly usuario = signal<Usuario | null>(lerUsuarioSalvo());
  readonly tenantSlug = signal<string | null>(localStorage.getItem(CHAVE_TENANT));

  login(email: string, senha: string): Observable<LoginResponse> {
    return this.http.post<LoginResponse>('/api/auth/login', { email, senha }).pipe(tap((res) => this.aplicarSessao(res)));
  }

  /**
   * Login por crachá (pensado pros tablets) — mesmas claims/token do login
   * normal, só troca o método de identificação. `tenant` precisa já estar
   * salvo neste dispositivo (de um login normal anterior) — o crachá
   * sozinho não resolve o tenant, só é único dentro de cada um.
   */
  loginCracha(tenant: string, crachaoCodigo: string): Observable<LoginResponse> {
    return this.http
      .post<LoginResponse>('/api/auth/login-cracha', { tenant, crachaoCodigo })
      .pipe(tap((res) => this.aplicarSessao(res)));
  }

  private aplicarSessao(res: LoginResponse): void {
    localStorage.setItem(CHAVE_TOKEN, res.token);
    localStorage.setItem(CHAVE_USUARIO, JSON.stringify(res.usuario));
    localStorage.setItem(CHAVE_TENANT, res.tenantSlug);
    this.usuario.set(res.usuario);
    this.tenantSlug.set(res.tenantSlug);
  }

  /** V91: troca obrigatória feita — a sessão segue sem a flag. */
  senhaRedefinida(): void {
    const u = this.usuario();
    if (!u) return;
    const atualizado = { ...u, deveRedefinirSenha: false };
    localStorage.setItem(CHAVE_USUARIO, JSON.stringify(atualizado));
    this.usuario.set(atualizado);
  }

  logout(): void {
    localStorage.removeItem(CHAVE_TOKEN);
    localStorage.removeItem(CHAVE_USUARIO);
    localStorage.removeItem(CHAVE_TENANT);
    this.usuario.set(null);
    this.tenantSlug.set(null);
    this.router.navigate(['/login']);
  }

  obterToken(): string | null {
    return localStorage.getItem(CHAVE_TOKEN);
  }

  obterTenantSlug(): string | null {
    return this.tenantSlug();
  }

  estaLogado(): boolean {
    return this.obterToken() !== null;
  }
}

function lerUsuarioSalvo(): Usuario | null {
  const bruto = localStorage.getItem(CHAVE_USUARIO);
  return bruto ? JSON.parse(bruto) : null;
}
