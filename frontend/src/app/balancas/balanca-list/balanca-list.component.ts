import { Component, OnInit, OnDestroy, computed, inject, signal } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { Subscription, forkJoin, of } from 'rxjs';
import { catchError, map } from 'rxjs/operators';
import { BalancaService } from '../balanca.service';
import { Balanca, SalvarBalancaRequest, TipoComunicacao } from '../balanca.model';
import { LocalScaleService, StatusBalanca } from '../local-scale.service';
import { OqIconComponent } from '../../shared/icons/oq-icon.component';
import { OqSpinnerComponent } from '../../shared/icons/oq-spinner.component';
import { UsuarioService } from '../../usuarios/usuario.service';
import { Empresa, Usuario } from '../../usuarios/usuario.model';
import { ROTULO_PERFIL, ehAdminSistema, ehGestor, veTodasUnidades } from '../../auth/auth.model';
import { AuthService } from '../../auth/auth.service';

const ROTULO_TIPO: Record<TipoComunicacao, string> = {
  SERIAL_RS232: 'Serial RS232',
  SERIAL_USB: 'Serial USB',
  HTTP: 'HTTP',
  TOLEDO_TCP: 'Toledo TCP',
};

/** Form usado tanto pra criar quanto editar — mesmos campos do sistema atual (balanca.dto.ts). */
interface FormBalanca {
  nome: string;
  tipoComunicacao: TipoComunicacao;
  fabricante: string;
  ip: string;
  porta: number | null;
  rota: string;
  portaCom: string;
  baudRate: number | null;
  dataBits: number | null;
  paridade: string;
  stopBits: number | null;
  protocoloSerial: string;
  /** V89 — empresa da balança (obrigatória na tela). */
  codemp: number | null;
}

interface LinhaLog {
  hora: string;
  texto: string;
  ok: boolean;
}

function formVazio(): FormBalanca {
  return {
    nome: '', tipoComunicacao: 'HTTP', fabricante: '', ip: '', porta: null, rota: '',
    portaCom: '', baudRate: 9600, dataBits: 8, paridade: 'N', stopBits: 1, protocoloSerial: 'CONTINUO',
    codemp: null,
  };
}

@Component({
  selector: 'app-balanca-list',
  standalone: true,
  imports: [CommonModule, FormsModule, OqIconComponent, OqSpinnerComponent],
  templateUrl: './balanca-list.component.html',
  styleUrls: ['../../shared/mesa-admin/mesa-admin.scss', './balanca-list.component.scss'],
})
export class BalancaListComponent implements OnInit, OnDestroy {
  private readonly service = inject(BalancaService);
  /** Cadastro/conexão da balança é configuração: só o administrador. Coordenadores vinculam usuários (05/12/2026). */
  readonly podeConfigurar = ehAdminSistema(inject(AuthService).usuario()?.perfil);
  private readonly agente = inject(LocalScaleService);
  private subs: Subscription[] = [];

  balancas = signal<Balanca[]>([]);
  carregando = signal(true);

  // Modal criar/editar
  modalAberto = signal(false);
  editandoId = signal<string | null>(null);
  form: FormBalanca = formVazio();
  modalErro = signal<string | null>(null);
  modalCarregando = signal(false);

  // Teste de comunicação (dentro do modal)
  statusTeste = signal<StatusBalanca | 'erro'>('desconectado');
  pesoAtual = signal<number | null>(null);
  logs = signal<LinhaLog[]>([]);
  lendoSerial = signal(false);

  // Modal confirmação de exclusão
  removendoBalanca = signal<Balanca | null>(null);
  removendoCarregando = signal(false);

  // Portas COM disponíveis (via agente local)
  portasDisponiveis = signal<string[]>([]);
  buscandoPortas = signal(false);

  private subPortas: Subscription | null = null;

  // ─── Quem usa cada balança (04/12/2026) ───────────────────────────────────
  // Regra do backend (PermissoesRecurso): balança sem ninguém vinculado = livre, todos usam; com vínculo = só eles.
  // Administrador e coordenadores usam todas (não entram na grade). Cada clique grava na hora a lista da balança.
  private readonly usuarioService = inject(UsuarioService);
  readonly rotuloPerfil: Partial<Record<string, string>> = ROTULO_PERFIL;
  readonly visao = signal<'balancas' | 'usuarios'>('balancas');
  readonly busca = signal('');
  usuarios = signal<Usuario[]>([]);

  // ─── Empresa (V89) ───
  readonly empresas = signal<Empresa[]>([]);
  /** Filtro do topo: CODEMP ou null = todas. Vale para a lista e para a grade. */
  readonly empresaFiltro = signal<number | null>(null);

  nomeEmpresa(codemp: number | null | undefined): string {
    if (codemp == null) return 'Todas as empresas';
    const e = this.empresas().find((x) => x.codemp === codemp);
    return e ? `${e.codemp} · ${e.nome}` : `Empresa ${codemp}`;
  }

  /** Usuário enxerga a empresa (administrador do sistema e quem não tem empresa veem todas). */
  private usuarioVeEmpresa(u: Usuario, codemp: number | null | undefined): boolean {
    return codemp == null || veTodasUnidades(u.perfil) || !u.empresas?.length || u.empresas.includes(codemp);
  }
  /** balancaId → ids vinculados (lista COMPLETA do backend, inclusive quem esta tela não mostra). */
  readonly vinculos = signal<ReadonlyMap<string, ReadonlySet<string>>>(new Map());
  /** Balança cuja lista está sendo gravada (trava os cliques dela). */
  readonly gravandoBalanca = signal<string | null>(null);
  erroLista = signal<string | null>(null);

  /** A balança abre um grupo novo de empresa na tabela (linha de título). */
  inicioDeGrupo(i: number): boolean {
    const l = this.balancasVisiveis();
    return i === 0 || (l[i - 1].codemp ?? null) !== (l[i].codemp ?? null);
  }

  /** Usuários da linha só veem a balança se a empresa dela é uma das deles: célula sem caixa. */
  podeTer(u: Usuario, b: Balanca): boolean {
    return this.usuarioVeEmpresa(u, b.codemp);
  }

  /** Pessoas e estações que entram na escolha: ativas (ou já vinculadas), menos quem usa todas e a TV. */
  readonly pessoas = computed(() => {
    const ligados = new Set([...this.vinculos().values()].flatMap((v) => [...v]));
    const ordem = (p: string) => (p === 'OPERADOR' ? 0 : 1);
    return this.usuarios()
      .filter((u) => !ehGestor(u.perfil) && u.perfil !== 'TV' && (u.ativo || ligados.has(u.id)))
      .filter((u) => this.empresaFiltro() == null || this.usuarioVeEmpresa(u, this.empresaFiltro()))
      .sort((a, b) => ordem(a.perfil) - ordem(b.perfil) || a.nome.localeCompare(b.nome, 'pt-BR', { sensitivity: 'base' }));
  });

  readonly pessoasVisiveis = computed(() => {
    const termo = this.normalizar(this.busca());
    if (!termo) return this.pessoas();
    return this.pessoas().filter((u) => this.normalizar(u.nome).includes(termo) || this.normalizar(u.email).includes(termo) || (u.crachaoCodigo ?? '').includes(termo));
  });

  readonly balancasVisiveis = computed(() => {
    const termo = this.normalizar(this.busca());
    // Agrupada por empresa (sem empresa no fim), depois ativas antes e nome.
    const emp = (b: Balanca) => b.codemp ?? Number.MAX_SAFE_INTEGER;
    const e = this.empresaFiltro();
    const lista = [...this.balancas()]
      .filter((b) => e == null || b.codemp == null || b.codemp === e)
      .sort((a, b) => emp(a) - emp(b) || Number(b.ativo) - Number(a.ativo) || a.nome.localeCompare(b.nome, 'pt-BR', { sensitivity: 'base' }));
    if (!termo || this.visao() !== 'balancas') return lista;
    return lista.filter((b) => [b.nome, b.fabricante ?? '', this.endereco(b)].some((t) => this.normalizar(t).includes(termo)));
  });

  /** Colunas da grade: só balanças ativas (inativa não aparece na conferência). */
  readonly colunas = computed(() => this.balancasVisiveis().filter((b) => b.ativo));

  usa(balancaId: string, usuarioId: string): boolean {
    return this.vinculos().get(balancaId)?.has(usuarioId) ?? false;
  }

  livre(balancaId: string): boolean {
    return (this.vinculos().get(balancaId)?.size ?? 0) === 0;
  }

  /** Nomes de quem usa (para a tabela). */
  quemUsa(b: Balanca): string {
    const ids = this.vinculos().get(b.id);
    if (!ids?.size) return '';
    const nomes = this.usuarios().filter((u) => ids.has(u.id)).map((u) => u.nome.split(' ')[0]);
    return nomes.join(', ');
  }

  qtdUsuarios(b: Balanca): number {
    return this.vinculos().get(b.id)?.size ?? b.usuariosAutorizados ?? 0;
  }

  private carregarVinculos(bs: Balanca[]): void {
    if (!bs.length) return;
    forkJoin(
      bs.map((b) =>
        this.service.listarUsuarios(b.id).pipe(
          map((r) => [b.id, new Set(r.usuarioIds)] as const),
          catchError(() => of([b.id, new Set<string>()] as const)),
        ),
      ),
    ).subscribe((pares) => this.vinculos.set(new Map(pares)));
  }

  alternarUso(b: Balanca, u: Usuario): void {
    if (this.gravandoBalanca()) return;
    const atual = new Set(this.vinculos().get(b.id) ?? []);
    if (atual.has(u.id)) atual.delete(u.id);
    else atual.add(u.id);
    this.gravandoBalanca.set(b.id);
    this.erroLista.set(null);
    this.service.definirUsuarios(b.id, [...atual]).subscribe({
      next: ({ usuarioIds }) => {
        const m = new Map(this.vinculos());
        m.set(b.id, new Set(usuarioIds));
        this.vinculos.set(m);
        this.balancas.update((l) => l.map((x) => (x.id === b.id ? { ...x, usuariosAutorizados: usuarioIds.length } : x)));
        this.gravandoBalanca.set(null);
      },
      error: (err) => {
        this.gravandoBalanca.set(null);
        this.erroLista.set(err.error?.erro ?? `Não foi possível gravar quem usa ${b.nome}.`);
      },
    });
  }

  /** Libera a balança para todos (apaga a lista). */
  liberarParaTodos(b: Balanca): void {
    if (this.gravandoBalanca() || this.livre(b.id)) return;
    this.gravandoBalanca.set(b.id);
    this.erroLista.set(null);
    this.service.definirUsuarios(b.id, []).subscribe({
      next: () => {
        const m = new Map(this.vinculos());
        m.set(b.id, new Set());
        this.vinculos.set(m);
        this.balancas.update((l) => l.map((x) => (x.id === b.id ? { ...x, usuariosAutorizados: 0 } : x)));
        this.gravandoBalanca.set(null);
      },
      error: (err) => {
        this.gravandoBalanca.set(null);
        this.erroLista.set(err.error?.erro ?? `Não foi possível liberar ${b.nome}.`);
      },
    });
  }

  rotuloTipo(t: TipoComunicacao): string {
    return ROTULO_TIPO[t] ?? t;
  }

  private normalizar(t: string | null | undefined): string {
    return (t ?? '').normalize('NFD').replace(/[\u0300-\u036f]/g, '').toLowerCase().trim();
  }

  ngOnInit(): void {
    this.carregar();
    this.usuarioService.empresas().subscribe({ next: (l) => this.empresas.set(l), error: () => this.empresas.set([]) });
    this.usuarioService.listar().subscribe({
      next: (l) => this.usuarios.set(l),
      error: (err) => this.erroLista.set(err.error?.erro ?? 'Não foi possível carregar os usuários.'),
    });
    this.subPortas = this.agente.portas$.subscribe((portas) => {
      this.portasDisponiveis.set(portas);
      this.buscandoPortas.set(false);
    });
  }

  ngOnDestroy(): void {
    this.subs.forEach((s) => s.unsubscribe());
    this.subPortas?.unsubscribe();
  }

  /** Pede ao agente local a lista de portas COM disponíveis na estação. */
  buscarPortas(): void {
    this.buscandoPortas.set(true);
    this.agente.conectar();
    if (this.agente.obterStatus() === 'conectado') {
      this.agente.listarPortas();
    } else {
      this.subs.push(
        this.agente.status$.subscribe((s) => {
          if (s === 'conectado') this.agente.listarPortas();
        }),
      );
    }
  }

  carregar(): void {
    this.carregando.set(true);
    this.service.listar().subscribe({
      next: (bs) => {
        this.balancas.set(bs);
        this.carregando.set(false);
        this.carregarVinculos(bs);
      },
      error: () => this.carregando.set(false),
    });
  }

  ehSerial(): boolean {
    return this.form.tipoComunicacao === 'SERIAL_USB' || this.form.tipoComunicacao === 'SERIAL_RS232';
  }

  abrirCriacao(): void {
    this.editandoId.set(null);
    this.form = formVazio();
    this.form.codemp = this.empresaFiltro() ?? (this.empresas().length === 1 ? this.empresas()[0].codemp : null);
    this.modalErro.set(null);
    this.salvoOk.set(false);
    this.pararLeitura();
    this.resetarTeste();
    this.modalAberto.set(true);
  }

  /** Chamado ao trocar o select de tipo de comunicação — busca as portas assim que vira serial. */
  aoTrocarTipo(): void {
    if (this.ehSerial() && this.portasDisponiveis().length === 0) {
      this.buscarPortas();
    }
  }

  abrirEdicao(b: Balanca): void {
    this.editandoId.set(b.id);
    this.form = {
      nome: b.nome,
      tipoComunicacao: b.tipoComunicacao,
      fabricante: b.fabricante ?? '',
      ip: b.ip ?? '',
      porta: b.porta,
      rota: b.rota ?? '',
      portaCom: b.portaCom ?? '',
      baudRate: b.baudRate ?? 9600,
      dataBits: b.dataBits ?? 8,
      paridade: b.paridade ?? 'N',
      stopBits: b.stopBits ?? 1,
      protocoloSerial: b.protocoloSerial ?? 'CONTINUO',
      codemp: b.codemp ?? null,
    };
    this.modalErro.set(null);
    this.salvoOk.set(false);
    this.pararLeitura();
    this.resetarTeste();
    this.modalAberto.set(true);
    if (this.ehSerial()) this.buscarPortas();
  }

  fecharModal(): void {
    this.pararLeitura();
    this.modalAberto.set(false);
    this.editandoId.set(null);
  }

  readonly salvoOk = signal(false);

  /** Balança (versão salva) aberta no painel — null ao criar. */
  readonly balancaAberta = computed(() => {
    const id = this.editandoId();
    return id ? (this.balancas().find((b) => b.id === id) ?? null) : null;
  });

  salvar(): void {
    if (!this.podeConfigurar) return;
    this.modalErro.set(null);
    this.salvoOk.set(false);
    if (this.empresas().length && this.form.codemp == null) {
      this.modalErro.set('Escolha a empresa da balança.');
      return;
    }
    const ehHttp = this.form.tipoComunicacao === 'HTTP';
    const req: SalvarBalancaRequest = {
      nome: this.form.nome,
      fabricante: this.form.fabricante || null,
      tipoComunicacao: this.form.tipoComunicacao,
      portaCom: ehHttp ? null : this.form.portaCom,
      baudRate: ehHttp ? null : this.form.baudRate,
      dataBits: ehHttp ? null : this.form.dataBits,
      paridade: ehHttp ? null : this.form.paridade,
      stopBits: ehHttp ? null : this.form.stopBits,
      protocoloSerial: ehHttp ? null : this.form.protocoloSerial,
      ip: ehHttp ? this.form.ip : null,
      porta: ehHttp ? this.form.porta : null,
      rota: ehHttp ? this.form.rota : null,
      ativo: true,
      codemp: this.form.codemp,
    };

    this.modalCarregando.set(true);
    const id = this.editandoId();
    const obs = id ? this.service.atualizar(id, req) : this.service.criar(req);
    obs.subscribe({
      next: (r) => {
        this.modalCarregando.set(false);
        // Painel continua aberto na balança salva (dá para testar a comunicação na sequência).
        if (!id && r && typeof r === 'object' && 'id' in r) this.editandoId.set((r as Balanca).id);
        this.salvoOk.set(true);
        this.carregar();
      },
      error: (err) => {
        this.modalCarregando.set(false);
        this.modalErro.set(err?.error?.erro ?? 'Falha ao salvar balança.');
      },
    });
  }

  pedirExclusao(b: Balanca): void {
    this.removendoBalanca.set(b);
  }

  cancelarExclusao(): void {
    this.removendoBalanca.set(null);
  }

  confirmarExclusao(): void {
    const b = this.removendoBalanca();
    if (!b) return;
    this.removendoCarregando.set(true);
    this.erroLista.set(null);
    this.service.remover(b.id).subscribe({
      next: () => {
        this.removendoCarregando.set(false);
        this.removendoBalanca.set(null);
        if (this.editandoId() === b.id) this.fecharModal();
        this.carregar();
      },
      error: (err) => {
        this.removendoCarregando.set(false);
        this.removendoBalanca.set(null);
        this.erroLista.set(err.error?.erro ?? `Não foi possível excluir a balança ${b.nome}.`);
      },
    });
  }

  private resetarTeste(): void {
    this.statusTeste.set('desconectado');
    this.pesoAtual.set(null);
    this.logs.set([]);
    this.lendoSerial.set(false);
  }

  private registrarLog(texto: string, ok: boolean): void {
    const hora = new Date().toLocaleTimeString('pt-BR');
    this.logs.update((ls) => [...ls, { hora, texto, ok }].slice(-50));
  }

  /** HTTP: uma chamada única via backend (BalancaHttpClient). */
  testarHttp(): void {
    const id = this.editandoId();
    if (!id) {
      this.registrarLog('Salve a configuração antes de testar.', false);
      return;
    }
    this.statusTeste.set('conectando');
    this.registrarLog('Testando conexão HTTP…', true);
    this.service.capturarPeso(id).subscribe({
      next: (res) => {
        this.statusTeste.set('conectado');
        this.pesoAtual.set(res.peso);
        this.registrarLog(`Peso capturado: ${res.peso} kg`, true);
      },
      error: (err) => {
        this.statusTeste.set('erro');
        this.registrarLog(`Erro: ${err?.error?.erro ?? 'falha na comunicação'}`, false);
      },
    });
  }

  /** Serial: usa o agente local (Electron, ws://127.0.0.1:3099) — mesmo protocolo do sistema atual. */
  iniciarLeituraSerial(): void {
    if (!this.form.portaCom) {
      this.registrarLog('Informe a porta COM antes de iniciar a leitura.', false);
      return;
    }
    this.registrarLog(`Conectando ao agente local — porta ${this.form.portaCom}…`, true);
    this.agente.conectar();

    // status$ é um Subject comum — quem assina agora não recebe o status atual,
    // só transições futuras. Como o agente é singleton (socket persiste entre
    // navegações), se já estava conectado a assinatura abaixo nunca dispararia.
    this.statusTeste.set(this.agente.obterStatus());
    if (this.agente.obterStatus() === 'conectado') {
      this.agente.subscribe(this.form.portaCom);
      this.registrarLog('Agente conectado — aguardando leituras…', true);
    }

    this.subs.push(
      this.agente.status$.subscribe((s) => {
        this.statusTeste.set(s);
        if (s === 'conectado') {
          this.agente.subscribe(this.form.portaCom);
          this.registrarLog('Agente conectado — aguardando leituras…', true);
        }
      }),
    );
    // Peso AO VIVO (peso$), não o estabilizado (pesoEstavel$, debounce de 2s) —
    // o teste é pra mostrar o que a balança está lendo agora, sem esperar
    // estabilizar; o registro (log) só acontece quando o operador clica em
    // "Capturar", não sozinho a cada leitura.
    this.subs.push(
      this.agente.peso$.subscribe((leitura) => {
        this.pesoAtual.set(leitura.peso);
      }),
    );
    this.subs.push(
      this.agente.erro$.subscribe((msg) => {
        this.statusTeste.set('erro');
        this.registrarLog(`Erro do agente: ${msg}`, false);
      }),
    );
    this.lendoSerial.set(true);
  }

  pararLeitura(): void {
    if (this.lendoSerial() && this.form.portaCom) {
      this.agente.unsubscribe(this.form.portaCom);
    }
    this.subs.forEach((s) => s.unsubscribe());
    this.subs = [];
    this.lendoSerial.set(false);
  }

  /** Registra no log o peso AO VIVO no instante do clique — não espera estabilizar. */
  capturarPeso(): void {
    const peso = this.pesoAtual();
    if (peso == null) {
      this.registrarLog('Nenhuma leitura recebida da balança ainda.', false);
      return;
    }
    this.registrarLog(`Peso capturado: ${peso.toFixed(3)} kg`, true);
  }

  limparLog(): void {
    this.logs.set([]);
  }

  endereco(b: Balanca): string {
    return b.tipoComunicacao === 'HTTP'
      ? `${b.ip}:${b.porta}${b.rota ?? ''}`
      : `${b.portaCom ?? '—'} · ${b.baudRate ?? '—'}-${b.dataBits ?? '—'}${b.paridade ?? '—'}${b.stopBits ?? '—'} · ${b.protocoloSerial ?? '—'}`;
  }

}
