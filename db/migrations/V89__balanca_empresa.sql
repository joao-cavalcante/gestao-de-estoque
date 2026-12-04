-- ============================================================================
-- V89 — Balança por empresa (04/12/2026)
-- ----------------------------------------------------------------------------
-- app.balancas.codemp: empresa (TSIEMP.CODEMP) da balança. Quem tem acesso restrito por empresa (V80) só vê e usa as
-- balanças das suas empresas. null = balança de todas as empresas (cadastros antigos até alguém escolher).
-- ============================================================================
alter table app.balancas add column if not exists codemp integer;
