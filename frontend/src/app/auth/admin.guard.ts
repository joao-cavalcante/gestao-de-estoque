import { inject } from '@angular/core';
import { CanActivateFn, Router } from '@angular/router';
import { AuthService } from './auth.service';
import { ehAdminSistema, ehGestor } from './auth.model';

/**
 * Telas de gestão — administrador e coordenadores. Operador/estação que digitar a URL volta pra Fila. O backend
 * também barra (exigirGestor) — isto é só a porta da tela.
 */
export const adminGuard: CanActivateFn = () => {
  const auth = inject(AuthService);
  const router = inject(Router);

  if (!auth.estaLogado()) {
    router.navigate(['/login']);
    return false;
  }
  if (ehGestor(auth.usuario()?.perfil)) return true;

  router.navigate([auth.usuario()?.perfil === 'TV' ? '/tv' : '/fila-tarefas']);
  return false;
};

/** Telas de configuração técnica — só o administrador do sistema (backend: exigirAdminSistema). */
export const adminSistemaGuard: CanActivateFn = () => {
  const auth = inject(AuthService);
  const router = inject(Router);

  if (!auth.estaLogado()) {
    router.navigate(['/login']);
    return false;
  }
  if (ehAdminSistema(auth.usuario()?.perfil)) return true;

  router.navigate([ehGestor(auth.usuario()?.perfil) ? '/usuarios' : '/fila-tarefas']);
  return false;
};
