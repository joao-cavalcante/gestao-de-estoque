-- ============================================================================
-- V87 — Recebimento na doca (30/11/2026): rolo de etiquetas de palete + contagem encerrada aguardando lote.
--
-- app.palete_etiquetas: etiquetas impressas de antemão em rolo (só o código do palete, P + 7 dígitos, da mesma
--   sequência app.palete_numero_seq). Bipar uma na conferência abre o palete; bipar a próxima fecha o anterior.
-- recebimento_paletes.aberto: o palete aberto pela etiqueta, ainda recebendo leituras.
-- app.recebimento_contagem: a conferência da compra terminou a contagem (Finalizar) mas o lote dos paletes ainda não
--   está completo; quando ficar, a Torre envia ao Sankhya sozinha (e guarda o erro do envio, se houver).
-- ============================================================================

create table app.palete_etiquetas (
  tenant_id    uuid not null references tenancy.tenants(id) on delete cascade,
  numero       bigint not null,
  uma          text not null,
  impresso_em  timestamptz not null default now(),
  impresso_por text,
  usado_em     timestamptz,
  primary key (tenant_id, numero)
);
create unique index palete_etiquetas_uma on app.palete_etiquetas (tenant_id, uma);

alter table app.palete_etiquetas enable row level security;
alter table app.palete_etiquetas force row level security;
create policy tenant_isolation on app.palete_etiquetas
  using       (tenant_id = tenancy.current_tenant_id())
  with check  (tenant_id = tenancy.current_tenant_id());
grant select, insert, update, delete on app.palete_etiquetas to wms_app;

alter table app.recebimento_paletes add column aberto boolean not null default false;

create table app.recebimento_contagem (
  tenant_id        uuid not null references tenancy.tenants(id) on delete cascade,
  sessao_id        uuid not null,
  nunota           integer not null,
  encerrada_em     timestamptz not null default now(),
  encerrada_por    uuid,
  enviado_em       timestamptz,
  envio_erro       text,
  primary key (tenant_id, sessao_id)
);
create index recebimento_contagem_nunota on app.recebimento_contagem (tenant_id, nunota);

alter table app.recebimento_contagem enable row level security;
alter table app.recebimento_contagem force row level security;
create policy tenant_isolation on app.recebimento_contagem
  using       (tenant_id = tenancy.current_tenant_id())
  with check  (tenant_id = tenancy.current_tenant_id());
grant select, insert, update, delete on app.recebimento_contagem to wms_app;
