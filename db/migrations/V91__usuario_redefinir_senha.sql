-- V91 (07/12/2026): flag "redefinir senha". Ligada, o login por e-mail e senha obriga o usuário a trocar a senha
-- antes de usar a Torre; a troca da própria senha desliga. O login por crachá não é afetado.
ALTER TABLE app.users ADD COLUMN IF NOT EXISTS deve_redefinir_senha boolean NOT NULL DEFAULT false;
