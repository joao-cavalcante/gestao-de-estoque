-- V92 (07/12/2026): empresa do job de impressão da OC. O agente local só pega jobs das empresas do login dele
-- (antes pegava o job pronto mais antigo do tenant: a impressora da empresa 2 imprimia OC da empresa 1).
--   codemp: TGFORD.CODEMP da OC fechada; null = job antigo ou OC em mais de uma empresa (qualquer agente imprime).
ALTER TABLE app.impressao_oc ADD COLUMN IF NOT EXISTS codemp integer;
