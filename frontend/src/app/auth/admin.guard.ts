import { inject } from '@angular/core';
import { CanActivateFn, Router } from '@angular/router';
import { AuthService } from './auth.service';
import { ehGestor } from './auth.model';

/**
 * Telas de Administração (cadastros e configurações) — perfis ADMINISTRADOR e DIRETORIA. Operador/estação que
 * digitar a URL volta pra Fila. O backend também barra (exigirAdmin) — isto é só a porta da tela.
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
