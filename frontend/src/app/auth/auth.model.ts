export interface Usuario {
  id: string;
  nome: string;
  email: string;
  perfil: string;
  ativo: boolean;
  crachaoCodigo?: string | null;
  /** 'MANHA' | 'NOITE' | null — exibido no header global ("Unidade / Turno"). */
  turno?: string | null;
  /** V91 — login por e-mail obriga a trocar a senha antes de entrar. */
  deveRedefinirSenha?: boolean;
}

/**
 * Perfis de gestão (05/12/2026) — mesma regra do backend (RequireAuth.kt):
 *   ADMINISTRADOR       manda e configura tudo, todas as unidades;
 *   COORDENADOR_EMPRESA gestão de todas as unidades (sem configuração técnica);
 *   COORDENADOR_UNIDADE a mesma gestão, só na unidade dele.
 */
export function ehGestor(perfil: string | null | undefined): boolean {
  return perfil === 'ADMINISTRADOR' || perfil === 'COORDENADOR_EMPRESA' || perfil === 'COORDENADOR_UNIDADE';
}

/** Configuração técnica (TOPs/conferência, cadastro de balança): só o administrador do sistema. */
export function ehAdminSistema(perfil: string | null | undefined): boolean {
  return perfil === 'ADMINISTRADOR';
}

/** Veem todas as unidades, sem vínculo de empresa. */
export function veTodasUnidades(perfil: string | null | undefined): boolean {
  return perfil === 'ADMINISTRADOR' || perfil === 'COORDENADOR_EMPRESA';
}

/** Hierarquia: cada um só cria/edita perfis de nível menor que o seu (o administrador, todos). */
export function nivelPerfil(perfil: string | null | undefined): number {
  return perfil === 'ADMINISTRADOR' ? 3 : perfil === 'COORDENADOR_EMPRESA' ? 2 : perfil === 'COORDENADOR_UNIDADE' ? 1 : 0;
}

/** Rótulos dos perfis na tela. */
export const ROTULO_PERFIL: Record<string, string> = {
  ADMINISTRADOR: 'Administrador do sistema',
  COORDENADOR_EMPRESA: 'Coordenador da empresa',
  COORDENADOR_UNIDADE: 'Coordenador de unidade',
  OPERADOR: 'Operador',
  ESTACAO: 'Estação',
  TV: 'TV',
};

export interface LoginResponse {
  token: string;
  usuario: Usuario;
  tenantSlug: string;
}
