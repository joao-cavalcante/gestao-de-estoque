-- 05/12/2026 (DECISÃO DE PRODUTO): o perfil DIRETORIA (04/12) dá lugar a COORDENADOR_EMPRESA (todas as unidades) e
-- COORDENADOR_UNIDADE (só a unidade dele). Quem era DIRETORIA estava preso às empresas vinculadas, então vira
-- coordenador de unidade com o mesmo acesso; a promoção a coordenador da empresa é feita na tela, por pessoa.
update app.users set perfil = 'COORDENADOR_UNIDADE' where perfil = 'DIRETORIA';
