export interface Usuario {
  id: string;
  nome: string;
  email: string;
  perfil: string;
  ativo: boolean;
  crachaoCodigo?: string | null;
  /** 'MANHA' | 'NOITE' | null — exibido no header global ("Unidade / Turno"). */
  turno?: string | null;
}

/**
 * Perfis com acesso de administração (telas e funções) — mesma regra do backend `ehGestor`. DIRETORIA (04/12/2026)
 * tem tudo do administrador, mas só vê as empresas vinculadas; quem vê todas é só o ADMINISTRADOR do sistema.
 */
export function ehGestor(perfil: string | null | undefined): boolean {
  return perfil === 'ADMINISTRADOR' || perfil === 'DIRETORIA';
}

/** Rótulos dos perfis na tela. */
export const ROTULO_PERFIL: Record<string, string> = {
  ADMINISTRADOR: 'Administrador do sistema',
  DIRETORIA: 'Diretoria',
  OPERADOR: 'Operador',
  ESTACAO: 'Estação',
  TV: 'TV',
};

export interface LoginResponse {
  token: string;
  usuario: Usuario;
  tenantSlug: string;
}
