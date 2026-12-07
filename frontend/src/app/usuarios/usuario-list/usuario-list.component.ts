import { Component, ElementRef, OnInit, ViewChild, computed, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { UsuarioService } from '../usuario.service';
import { Usuario, Empresa } from '../usuario.model';
import { OqIconComponent } from '../../shared/icons/oq-icon.component';
import { OqSpinnerComponent } from '../../shared/icons/oq-spinner.component';
import { CrachaComponent } from '../../shared/cracha/cracha.component';
import { CrachaLogoService } from '../../shared/cracha/cracha-logo.service';
import { FuroCracha, OrientacaoCracha, dimensoes, nomeArquivoCracha } from '../../shared/cracha/cracha-layout';
import { baixarPdfDeSvgs } from '../../shared/cracha/cracha-pdf';
import { AuthService } from '../../auth/auth.service';
import { ROTULO_PERFIL, nivelPerfil, veTodasUnidades } from '../../auth/auth.model';

interface FormUsuario {
  nome: string;
  email: string;
  senha: string;
  perfil: string;
  crachaoCodigo: string;
  /** '' = sem turno fixo | 'MANHA' | 'NOITE'. */
  turno: string;
  /** CODUSU do Sankhya — '' = sem vínculo. */
  codusuSankhya: string;
  /** V80 — empresa (CODEMP) do usuário; obrigatória, menos para administrador e coordenador da empresa (veem todas). */
  empresa: number | null;
  /** V91 — exige nova senha no próximo login por e-mail. */
  deveRedefinirSenha: boolean;
}

type FiltroUsuario = 'todos' | 'OPERADOR' | 'COORDENADORES' | 'ADMINISTRADOR' | 'outros';


function formVazio(): FormUsuario {
  return { nome: '', email: '', senha: '', perfil: 'OPERADOR', crachaoCodigo: '', turno: '', codusuSankhya: '', empresa: null, deveRedefinirSenha: false };
}

@Component({
  selector: 'app-usuario-list',
  standalone: true,
  imports: [FormsModule, OqIconComponent, OqSpinnerComponent, CrachaComponent],
  templateUrl: './usuario-list.component.html',
  styleUrls: ['../../shared/mesa-admin/mesa-admin.scss', './usuario-list.component.scss'],
})
export class UsuarioListComponent implements OnInit {
  private readonly service = inject(UsuarioService);
  /**
   * Hierarquia (05/12/2026): cada perfil só cria/edita perfis abaixo do seu; o administrador, todos. O backend
   * (GestaoUsuarios) confere de novo e já devolve só os usuários que quem chama pode gerir.
   */
  private readonly meuPerfil = inject(AuthService).usuario()?.perfil;
  readonly souAdminSistema = this.meuPerfil === 'ADMINISTRADOR';
  readonly perfisDisponiveis = [
    { id: 'OPERADOR', rotulo: 'Operador' },
    { id: 'COORDENADOR_UNIDADE', rotulo: 'Coordenador de unidade' },
    { id: 'COORDENADOR_EMPRESA', rotulo: 'Coordenador da empresa' },
    { id: 'ADMINISTRADOR', rotulo: 'Administrador do sistema' },
    { id: 'ESTACAO', rotulo: 'Estação' },
    { id: 'TV', rotulo: 'TV (painel de acompanhamento)' },
  ].filter((p) => this.souAdminSistema || nivelPerfil(p.id) < nivelPerfil(this.meuPerfil));
  readonly veTodasUnidades = veTodasUnidades;

  usuarios = signal<Usuario[]>([]);
  carregando = signal(true);

  // ─── Busca e filtro ───
  readonly busca = signal('');
  readonly filtro = signal<FiltroUsuario>('todos');
  /** CODEMP — mostra quem vê essa empresa (inclui quem vê todas). null = todas. */
  readonly empresaFiltro = signal<number | null>(null);

  /** Usuário enxerga a empresa: administrador e "sem empresa marcada" veem todas. */
  veEmpresa(u: Usuario, codemp: number): boolean {
    return veTodasUnidades(u.perfil) || !u.empresas?.length || u.empresas.includes(codemp);
  }

  /** Base dos contadores e da lista: já recortada pela empresa escolhida. */
  private readonly daEmpresa = computed(() => {
    const e = this.empresaFiltro();
    return e == null ? this.usuarios() : this.usuarios().filter((u) => this.veEmpresa(u, e));
  });
  readonly filtros: { id: FiltroUsuario; rotulo: string; dica?: string }[] = [
    { id: 'todos', rotulo: 'Todos' },
    { id: 'OPERADOR', rotulo: 'Operadores' },
    { id: 'COORDENADORES', rotulo: 'Coordenadores' },
    { id: 'ADMINISTRADOR', rotulo: 'Administradores' },
    { id: 'outros', rotulo: 'Estações e TV' },
  ].filter((f) => (f.id !== 'ADMINISTRADOR' || this.souAdminSistema) && (f.id !== 'COORDENADORES' || nivelPerfil(this.meuPerfil) > 1)) as { id: FiltroUsuario; rotulo: string; dica?: string }[];

  private passaFiltro(u: Usuario, f: FiltroUsuario): boolean {
    switch (f) {
      case 'todos': return true;
      case 'OPERADOR':
      case 'COORDENADORES': return u.perfil === 'COORDENADOR_EMPRESA' || u.perfil === 'COORDENADOR_UNIDADE';
      case 'ADMINISTRADOR': return u.perfil === f;
      case 'outros': return u.perfil === 'ESTACAO' || u.perfil === 'TV';
    }
  }

  /**
   * Ordem (usuário, 04/12/2026): Empresa → Perfil → Nome → Turno.
   * Empresa pelo CODEMP; administrador (vê todas) antes de todos e "sem empresa" no fim. Perfil e nome em ordem
   * alfabética pt-BR; turno Manhã, Noite, sem turno.
   */
  private readonly ordenados = computed(() => {
    const cmp = (x: string, y: string) => x.localeCompare(y, 'pt-BR', { sensitivity: 'base' });
    const empresa = (u: Usuario) => (veTodasUnidades(u.perfil) ? -1 : (u.empresas?.[0] ?? Number.MAX_SAFE_INTEGER));
    const turno = (u: Usuario) => (u.turno === 'MANHA' ? 0 : u.turno === 'NOITE' ? 1 : 2);
    return [...this.daEmpresa()].sort(
      (a, b) =>
        empresa(a) - empresa(b) ||
        cmp(this.perfilTexto(a.perfil), this.perfilTexto(b.perfil)) ||
        cmp(a.nome, b.nome) ||
        turno(a) - turno(b),
    );
  });

  readonly contagem = computed(() => {
    const c = {} as Record<FiltroUsuario, number>;
    for (const f of this.filtros) c[f.id] = this.daEmpresa().filter((u) => this.passaFiltro(u, f.id)).length;
    return c;
  });

  readonly visiveis = computed(() => {
    const f = this.filtro();
    const termo = this.busca().trim().toLocaleLowerCase('pt-BR');
    return this.ordenados().filter((u) => {
      if (!this.passaFiltro(u, f)) return false;
      if (!termo) return true;
      return [u.nome, u.email, u.crachaoCodigo ?? '', u.codusuSankhya != null ? String(u.codusuSankhya) : '']
        .some((t) => t.toLocaleLowerCase('pt-BR').includes(termo));
    });
  });

  limparFiltros(): void {
    this.busca.set('');
    this.filtro.set('todos');
    this.empresaFiltro.set(null);
  }

  perfilTexto(perfil: string): string {
    return ROTULO_PERFIL[perfil] ?? perfil;
  }

  turnoTexto(turno: string | null): string {
    return turno === 'MANHA' ? 'Manhã 08–18h' : turno === 'NOITE' ? 'Noite 22–07h' : '—';
  }

  // Painel criar/editar (à direita)
  painelAberto = signal(false);
  /** Usuário (versão salva) aberto no painel — null ao criar. */
  readonly usuarioAberto = computed(() => {
    const id = this.editandoId();
    return id ? (this.usuarios().find((u) => u.id === id) ?? null) : null;
  });
  readonly salvoOk = signal(false);
  readonly alternandoAtivo = signal(false);
  editandoId = signal<string | null>(null);
  form: FormUsuario = formVazio();
  modalErro = signal<string | null>(null);
  modalCarregando = signal(false);

  // Modal confirmação de exclusão
  removendoUsuario = signal<Usuario | null>(null);
  removendoCarregando = signal(false);
  /** Resultado da última exclusão (aviso de "desativado em vez de excluído" ou erro) — faixa acima da lista. */
  avisoLista = signal<{ tom: 'info' | 'erro'; texto: string } | null>(null);

  // ─── Crachá ────────────────────────────────────────────────────────────
  private readonly logoService = inject(CrachaLogoService);
  /** Usuário (versão SALVA) cujo crachá está na prévia. */
  readonly crachaPrevia = signal<Usuario | null>(null);
  readonly crachaOrientacao = signal<OrientacaoCracha>('horizontal');
  readonly crachaFuro = signal<FuroCracha>('retangular');
  readonly crachaDim = computed(() => dimensoes(this.crachaOrientacao()));
  readonly crachaLogo = signal<string | null>(null);
  readonly furos: { v: FuroCracha; t: string }[] = [
    { v: 'retangular', t: 'Retangular' },
    { v: 'redondo', t: 'Redondo' },
    { v: 'nenhum', t: 'Sem marca' },
  ];
  readonly gerandoPdf = signal(false);
  @ViewChild('svgCracha') svgCracha?: ElementRef<SVGSVGElement>;

  /** Seleção pra impressão em lote (só quem tem crachá). */
  readonly selecionados = signal<ReadonlySet<string>>(new Set());

  // ─── Acesso por empresa (V80) ───
  readonly empresasSankhya = signal<Empresa[]>([]);

  nomesEmpresas(u: Usuario): string {
    if (!u.empresas?.length) return '';
    const nomes = new Map(this.empresasSankhya().map((e) => [e.codemp, e.nome]));
    return u.empresas.map((c) => nomes.get(c) ?? `Empresa ${c}`).join(', ');
  }

  ngOnInit(): void {
    this.carregar();
    this.service.empresas().subscribe({ next: (l) => this.empresasSankhya.set(l), error: () => this.empresasSankhya.set([]) });
    this.logoService.obter().then((l) => this.crachaLogo.set(l));
  }

  /** Código do crachá GRAVADO no banco pro usuário em edição (não o que está digitado). */
  private get crachaSalvo(): string {
    const id = this.editandoId();
    return (id ? this.usuarios().find((u) => u.id === id)?.crachaoCodigo : null)?.trim() ?? '';
  }

  /**
   * Motivo pra NÃO imprimir agora (tooltip do botão) — null = pode. Nunca imprime
   * código que não está no banco: o crachá tem que ser aceito pela conferência.
   */
  get bloqueioCracha(): string | null {
    if (!this.crachaSalvo) {
      return this.form.crachaoCodigo.trim()
        ? 'Salve o usuário antes de imprimir — o código do crachá ainda não foi gravado'
        : 'Cadastre um código de crachá primeiro';
    }
    if (this.form.crachaoCodigo.trim() !== this.crachaSalvo) {
      return 'O código do crachá foi alterado — salve o usuário antes de imprimir';
    }
    return null;
  }

  abrirPreviaCracha(): void {
    const id = this.editandoId();
    const u = id ? this.usuarios().find((x) => x.id === id) : null;
    if (!u || this.bloqueioCracha) return;
    this.crachaPrevia.set(u);
  }

  fecharPreviaCracha(): void {
    this.crachaPrevia.set(null);
  }

  /** Impressão em aba própria (@page no tamanho exato do CR80, sem o resto do app). */
  imprimirCracha(): void {
    const u = this.crachaPrevia();
    if (!u) return;
    this.abrirImpressao([u.id], 'unico', true);
  }

  async baixarPdfCracha(): Promise<void> {
    const u = this.crachaPrevia();
    const svg = this.svgCracha?.nativeElement;
    if (!u || !svg) return;
    this.gerandoPdf.set(true);
    try {
      await baixarPdfDeSvgs([svg], nomeArquivoCracha(u.crachaoCodigo ?? '', u.nome));
    } finally {
      this.gerandoPdf.set(false);
    }
  }

  alternarSelecao(u: Usuario): void {
    const s = new Set(this.selecionados());
    if (s.has(u.id)) s.delete(u.id);
    else s.add(u.id);
    this.selecionados.set(s);
  }

  /** Usuários visíveis que têm crachá (os únicos que entram na impressão em lote). */
  readonly comCrachaVisiveis = computed(() => this.visiveis().filter((u) => !!u.crachaoCodigo));
  readonly todosMarcados = computed(() => {
    const l = this.comCrachaVisiveis();
    return l.length > 0 && l.every((u) => this.selecionados().has(u.id));
  });
  readonly algunsMarcados = computed(() => !this.todosMarcados() && this.comCrachaVisiveis().some((u) => this.selecionados().has(u.id)));

  alternarTodos(): void {
    const s = new Set(this.selecionados());
    const marcar = !this.todosMarcados();
    for (const u of this.comCrachaVisiveis()) {
      if (marcar) s.add(u.id);
      else s.delete(u.id);
    }
    this.selecionados.set(s);
  }

  imprimirLote(): void {
    const ids = [...this.selecionados()];
    if (ids.length) this.abrirImpressao(ids, 'a4', false);
  }

  private abrirImpressao(ids: string[], modo: 'unico' | 'a4', imprimir: boolean): void {
    const q = new URLSearchParams({ ids: ids.join(','), modo, orientacao: this.crachaOrientacao(), furo: this.crachaFuro() });
    if (imprimir) q.set('imprimir', '1');
    window.open('/crachas?' + q.toString(), '_blank');
  }

  carregar(): void {
    this.carregando.set(true);
    this.service.listar().subscribe({
      next: (usuarios) => {
        this.usuarios.set(usuarios);
        this.carregando.set(false);
      },
      error: () => this.carregando.set(false),
    });
  }

  abrirCriacao(): void {
    this.editandoId.set(null);
    this.form = formVazio();
    // Coordenador de unidade só enxerga a unidade dele: já vem escolhida.
    if (this.empresasSankhya().length === 1) this.form.empresa = this.empresasSankhya()[0].codemp;
    this.modalErro.set(null);
    this.salvoOk.set(false);
    this.painelAberto.set(true);
  }

  abrirEdicao(usuario: Usuario): void {
    this.editandoId.set(usuario.id);
    this.form = {
      nome: usuario.nome,
      email: usuario.email,
      senha: '',
      perfil: usuario.perfil,
      crachaoCodigo: usuario.crachaoCodigo ?? '',
      turno: usuario.turno ?? '',
      codusuSankhya: usuario.codusuSankhya != null ? String(usuario.codusuSankhya) : '',
      empresa: usuario.empresas?.[0] ?? null,
      deveRedefinirSenha: !!usuario.deveRedefinirSenha,
    };
    this.modalErro.set(null);
    this.salvoOk.set(false);
    this.painelAberto.set(true);
  }

  fecharPainel(): void {
    this.painelAberto.set(false);
    this.editandoId.set(null);
  }

  /** Vazio = vê todas. "Só as marcadas" sem nenhuma marcada é barrado no salvar. */
  private empresasDoForm(): number[] {
    if (veTodasUnidades(this.form.perfil)) return [];
    // Sem a lista do Sankhya não dá para escolher: mantém o que o usuário já tinha.
    if (!this.empresasSankhya().length) return this.usuarioAberto()?.empresas ?? [];
    return this.form.empresa != null ? [this.form.empresa] : [];
  }

  /** Quantas empresas o usuário em edição tem hoje (cadastro antigo podia ter várias). */
  empresasAntes(): number {
    return this.usuarioAberto()?.empresas?.length ?? 0;
  }

  salvar(): void {
    this.modalErro.set(null);
    this.salvoOk.set(false);
    if (!veTodasUnidades(this.form.perfil) && this.empresasSankhya().length && this.form.empresa == null) {
      this.modalErro.set('Escolha a empresa do usuário.');
      return;
    }
    const id = this.editandoId();

    if (!id) {
      this.modalCarregando.set(true);
      this.service
        .criar({
          nome: this.form.nome,
          email: this.form.email,
          senha: this.form.senha,
          perfil: this.form.perfil,
          turno: this.form.turno || null,
          codusuSankhya: this.codusuDoForm(),
          empresas: this.empresasDoForm(),
        })
        .subscribe({
          next: (criado) => this.salvarCracha(criado.id, 'Usuário criado, mas falha ao atribuir o crachá.'),
          error: (err) => {
            this.modalCarregando.set(false);
            this.modalErro.set(err?.error?.erro ?? 'Falha ao criar usuário.');
          },
        });
      return;
    }

    this.modalCarregando.set(true);
    this.service
      .atualizar(id, {
        nome: this.form.nome,
        perfil: this.form.perfil,
        turno: this.form.turno || null,
        alterarCodusuSankhya: true,
        codusuSankhya: this.codusuDoForm(),
        empresas: this.empresasDoForm(),
        deveRedefinirSenha: this.form.deveRedefinirSenha,
      })
      .subscribe({
      next: () => {
        if (!this.form.senha) {
          this.salvarCracha(id, 'Dados salvos, mas falha ao atribuir o crachá.');
          return;
        }
        this.service.alterarSenha(id, this.form.senha).subscribe({
          next: () => this.salvarCracha(id, 'Senha trocada, mas falha ao atribuir o crachá.'),
          error: (err) => {
            this.modalCarregando.set(false);
            this.modalErro.set(err?.error?.erro ?? 'Dados salvos, mas falha ao trocar a senha.');
          },
        });
      },
      error: (err) => {
        this.modalCarregando.set(false);
        this.modalErro.set(err?.error?.erro ?? 'Falha ao salvar usuário.');
      },
    });
  }

  /** Último passo do salvar — sempre roda, mesmo com o campo vazio (null remove o crachá). */
  private salvarCracha(id: string, mensagemErro: string): void {
    const codigo = this.form.crachaoCodigo.trim() || null;
    this.service.definirCracha(id, codigo).subscribe({
      next: () => {
        // Painel continua aberto no usuário salvo (dá para imprimir o crachá na sequência).
        this.modalCarregando.set(false);
        this.editandoId.set(id);
        this.form.senha = '';
        this.form.crachaoCodigo = codigo ?? '';
        this.salvoOk.set(true);
        this.carregar();
      },
      error: (err) => {
        this.modalCarregando.set(false);
        this.modalErro.set(err?.error?.erro ?? mensagemErro);
      },
    });
  }

  alternarAtivo(usuario: Usuario): void {
    this.alternandoAtivo.set(true);
    this.service.atualizar(usuario.id, { ativo: !usuario.ativo }).subscribe({
      next: () => {
        this.alternandoAtivo.set(false);
        this.carregar();
      },
      error: (err) => {
        this.alternandoAtivo.set(false);
        this.modalErro.set(err?.error?.erro ?? 'Não foi possível alterar a situação.');
      },
    });
  }

  pedirExclusao(usuario: Usuario): void {
    this.removendoUsuario.set(usuario);
  }

  cancelarExclusao(): void {
    this.removendoUsuario.set(null);
  }

  confirmarExclusao(): void {
    const usuario = this.removendoUsuario();
    if (!usuario) return;
    this.removendoCarregando.set(true);
    this.avisoLista.set(null);
    this.service.remover(usuario.id).subscribe({
      next: (res) => {
        this.removendoCarregando.set(false);
        this.removendoUsuario.set(null);
        if (this.editandoId() === usuario.id && !res?.desativado) this.fecharPainel();
        if (res?.desativado) this.avisoLista.set({ tom: 'info', texto: `${usuario.nome}: ${res.mensagem}` });
        this.carregar();
      },
      error: (err) => {
        this.removendoCarregando.set(false);
        this.removendoUsuario.set(null);
        this.avisoLista.set({ tom: 'erro', texto: err.error?.erro ?? `Não foi possível excluir ${usuario.nome}.` });
      },
    });
  }

  /** id do usuário sendo criado no Sankhya (spinner no botão da linha). */
  criandoSankhya = signal<string | null>(null);

  /** Botão "Criar no Sankhya": cria na TSIUSU pelo modelo e já vincula o CODUSU. */
  criarNoSankhya(u: Usuario): void {
    if (this.criandoSankhya()) return;
    this.criandoSankhya.set(u.id);
    this.avisoLista.set(null);
    this.service.criarNoSankhya(u.id).subscribe({
      next: (r) => {
        this.criandoSankhya.set(null);
        this.avisoLista.set({ tom: 'info', texto: `${u.nome}: ${r.mensagem}` });
        this.carregar();
      },
      error: (err) => {
        this.criandoSankhya.set(null);
        this.avisoLista.set({ tom: 'erro', texto: `${u.nome}: ${err.error?.erro ?? 'não foi possível criar no Sankhya.'}` });
      },
    });
  }

  /** Botão dentro do modal de edição: cria no Sankhya, preenche o CODUSU no form e já grava o vínculo. */
  criarNoSankhyaModal(): void {
    const id = this.editandoId();
    if (!id || this.criandoSankhya()) return;
    this.criandoSankhya.set(id);
    this.modalErro.set(null);
    this.service.criarNoSankhya(id).subscribe({
      next: (r) => {
        this.criandoSankhya.set(null);
        this.form.codusuSankhya = r.codusu;
        this.avisoLista.set({ tom: 'info', texto: `${this.form.nome}: ${r.mensagem}` });
        this.carregar();
      },
      error: (err) => {
        this.criandoSankhya.set(null);
        this.modalErro.set(err.error?.erro ?? 'Não foi possível criar no Sankhya.');
      },
    });
  }

  private codusuDoForm(): number | null {
    const n = Number(String(this.form.codusuSankhya ?? '').trim());
    return Number.isInteger(n) && n > 0 ? n : null;
  }
}
