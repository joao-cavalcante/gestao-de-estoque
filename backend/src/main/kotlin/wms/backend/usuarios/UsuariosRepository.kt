package wms.backend.usuarios

import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import org.mindrot.jbcrypt.BCrypt
import wms.backend.Database as SharedDatabase
import wms.backend.tenancy.TenantTx
import wms.backend.tenancy.UserLoginLookupTable
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID

class EmailJaExisteException(email: String) : Exception("e-mail '$email' já está em uso")
class CrachaoJaExisteException(codigo: String) : Exception("crachá '$codigo' já está em uso neste tenant")

data class UsuarioParaLogin(
    val tenantId: UUID,
    val userId: UUID,
    val senhaHash: String?,
    val perfil: String,
    val ativo: Boolean,
    val nome: String,
    val email: String,
    val turno: String?,
    val deveRedefinirSenha: Boolean = false,
)

object UsuariosRepository {

    private fun normalizar(email: String) = email.trim().lowercase()

    /**
     * Cria em duas etapas: reserva o e-mail em `tenancy.user_login_lookup`
     * (sempre no banco central) primeiro — é o que garante unicidade
     * global — depois grava em `app.users` (compartilhado OU dedicado,
     * conforme o tenant). Se a segunda etapa falhar, desfaz a reserva
     * (compensação manual — não é uma transação distribuída de verdade,
     * aceitável porque hoje nenhum tenant é dedicated na prática).
     */
    fun criar(tenantId: UUID, req: CriarUsuarioRequest): UsuarioDto {
        val email = normalizar(req.email)
        val userId = UUID.randomUUID()
        val agora = Instant.now()
        val hash = BCrypt.hashpw(req.senha, BCrypt.gensalt())

        try {
            transaction(SharedDatabase.shared) {
                UserLoginLookupTable.insert {
                    it[UserLoginLookupTable.email] = email
                    it[UserLoginLookupTable.tenantId] = tenantId
                    it[UserLoginLookupTable.userId] = userId
                }
            }
        } catch (e: Exception) {
            throw EmailJaExisteException(email)
        }

        try {
            TenantTx.run(tenantId) {
                UsersTable.insert {
                    it[id] = userId
                    it[UsersTable.tenantId] = tenantId
                    it[nome] = NomeUsuario.padronizar(req.nome)
                    it[UsersTable.email] = email
                    it[senhaHash] = hash
                    it[perfil] = req.perfil
                    it[ativo] = true
                    it[turno] = req.turno
                    it[codigoErp] = req.codusuSankhya
                    it[criadoEm] = agora
                    it[atualizadoEm] = agora
                }
            }
        } catch (e: Exception) {
            transaction(SharedDatabase.shared) {
                UserLoginLookupTable.deleteWhere { UserLoginLookupTable.email eq email }
            }
            throw e
        }

        return UsuarioDto(userId.toString(), NomeUsuario.padronizar(req.nome), email, req.perfil, true, turno = req.turno, codusuSankhya = req.codusuSankhya)
    }

    fun buscarPorId(tenantId: UUID, userId: UUID): UsuarioDto? = TenantTx.run(tenantId) {
        UsersTable.selectAll()
            .where { (UsersTable.tenantId eq tenantId) and (UsersTable.id eq userId) }
            .singleOrNull()
            ?.toDto()
    }

    /**
     * Resolve o operador pelo crachá — tenant já resolvido pela estação
     * (slug salvo no navegador, ver V32), então a busca já roda dentro do
     * contexto de RLS normal, sem precisar de lookup central tipo
     * buscarParaLogin.
     */
    fun buscarParaLoginCracha(tenantId: UUID, crachaoCodigo: String): UsuarioParaLogin? = TenantTx.run(tenantId) {
        UsersTable.selectAll()
            .where { (UsersTable.tenantId eq tenantId) and (UsersTable.crachaoCodigo eq crachaoCodigo) }
            .singleOrNull()
            ?.let { row ->
                UsuarioParaLogin(
                    tenantId = tenantId,
                    userId = row[UsersTable.id],
                    senhaHash = row[UsersTable.senhaHash],
                    perfil = row[UsersTable.perfil],
                    ativo = row[UsersTable.ativo],
                    nome = row[UsersTable.nome],
                    email = row[UsersTable.email],
                    turno = row[UsersTable.turno],
                )
            }
    }

    /** Define (ou remove, se null) o crachá do usuário. Único por tenant — ver índice parcial em V32. */
    /**
     * Grava o crachá. Operador SEMPRE tem crachá: vazio mantém o que já tem, ou gera um número
     * aleatório de 6 dígitos único no tenant (mesmo padrão dos crachás atuais).
     */
    fun definirCracha(tenantId: UUID, userId: UUID, crachaoCodigo: String?): Boolean {
        val informado = crachaoCodigo?.trim()?.takeIf { it.isNotBlank() }
        val codigo = informado ?: TenantTx.run(tenantId) {
            val row = UsersTable.selectAll()
                .where { (UsersTable.tenantId eq tenantId) and (UsersTable.id eq userId) }
                .singleOrNull() ?: return@run null
            if (row[UsersTable.perfil] != "OPERADOR") return@run null
            row[UsersTable.crachaoCodigo] ?: gerarCrachaUnico(tenantId)
        }
        try {
            return TenantTx.run(tenantId) {
                val linhas = UsersTable.update({ (UsersTable.tenantId eq tenantId) and (UsersTable.id eq userId) }) {
                    it[UsersTable.crachaoCodigo] = codigo
                    it[atualizadoEm] = Instant.now()
                }
                linhas > 0
            }
        } catch (e: Exception) {
            throw CrachaoJaExisteException(codigo ?: "")
        }
    }

    /** Número aleatório de 6 dígitos (100000–999999) que ainda não é crachá de ninguém no tenant. */
    private fun gerarCrachaUnico(tenantId: UUID): String {
        val usados = UsersTable.selectAll()
            .where { UsersTable.tenantId eq tenantId }
            .mapNotNull { it[UsersTable.crachaoCodigo] }
            .toSet()
        val rnd = java.security.SecureRandom()
        repeat(1000) {
            val c = (100000 + rnd.nextInt(900000)).toString()
            if (c !in usados) return c
        }
        throw IllegalStateException("não foi possível gerar um crachá único")
    }

    /** Ordem de exibição da tela de Usuários — pedido explícito: Admin primeiro, depois Estação, depois Operador. */
    private val ORDEM_PERFIL = listOf("ADMINISTRADOR", "COORDENADOR_EMPRESA", "COORDENADOR_UNIDADE", "ESTACAO", "TV", "OPERADOR")

    fun listar(tenantId: UUID): List<UsuarioDto> = TenantTx.run(tenantId) {
        // V80: empresas de cada usuário.
        val empresas = wms.backend.permissoes.UsuarioEmpresasTable.selectAll()
            .where { wms.backend.permissoes.UsuarioEmpresasTable.tenantId eq tenantId }
            .groupBy({ it[wms.backend.permissoes.UsuarioEmpresasTable.usuarioId] }, { it[wms.backend.permissoes.UsuarioEmpresasTable.codemp] })
        UsersTable.selectAll()
            .where { UsersTable.tenantId eq tenantId }
            .map { r -> r.toDto().copy(empresas = empresas[r[UsersTable.id]].orEmpty().sorted()) }
    }.sortedWith(
        compareBy(
            { usuario -> ORDEM_PERFIL.indexOf(usuario.perfil).let { if (it < 0) ORDEM_PERFIL.size else it } },
            { it.nome },
        ),
    )

    fun atualizar(tenantId: UUID, userId: UUID, req: AtualizarUsuarioRequest): Boolean = TenantTx.run(tenantId) {
        val linhas = UsersTable.update({ (UsersTable.tenantId eq tenantId) and (UsersTable.id eq userId) }) {
            req.nome?.let { v -> it[nome] = NomeUsuario.padronizar(v) }
            req.perfil?.let { v -> it[perfil] = v }
            req.ativo?.let { v -> it[ativo] = v }
            req.turno?.let { v -> it[turno] = v }
            req.deveRedefinirSenha?.let { v -> it[deveRedefinirSenha] = v }
            if (req.alterarCodusuSankhya) it[codigoErp] = req.codusuSankhya
            it[atualizadoEm] = Instant.now()
        }
        linhas > 0
    }

    /**
     * `senhaAtual` != null: o próprio usuário troca a senha (valida a
     * atual). `senhaAtual` == null: um ADMINISTRADOR troca a senha de
     * outro usuário (sem precisar saber a atual) — checagem de perfil já
     * feita na rota antes de chamar isto.
     */
    fun alterarSenha(tenantId: UUID, userId: UUID, senhaAtual: String?, senhaNova: String): Boolean = TenantTx.run(tenantId) {
        val row = UsersTable.selectAll().where { (UsersTable.tenantId eq tenantId) and (UsersTable.id eq userId) }.singleOrNull()
            ?: return@run false

        if (senhaAtual != null) {
            val hashAtual = row[UsersTable.senhaHash] ?: return@run false
            if (!BCrypt.checkpw(senhaAtual, hashAtual)) return@run false
        }

        UsersTable.update({ (UsersTable.tenantId eq tenantId) and (UsersTable.id eq userId) }) {
            it[senhaHash] = BCrypt.hashpw(senhaNova, BCrypt.gensalt())
            // V91: o próprio usuário trocou (validou a atual) → cumpriu a redefinição obrigatória.
            if (senhaAtual != null) it[deveRedefinirSenha] = false
            it[atualizadoEm] = Instant.now()
        }
        true
    }

    /** Remove o usuário e libera o e-mail no lookup global (outro tenant pode usá-lo depois). */
    enum class ResultadoRemocao { EXCLUIDO, DESATIVADO, NAO_ENCONTRADO }

    /**
     * Exclui o usuário. Quem já conferiu (separacao_sessoes / separacao_operador_historico apontam pra
     * ele, FK sem cascade — o histórico não pode perder o operador) não é apagado: vira INATIVO (não
     * entra mais nem aparece pra seleção). Antes a exclusão estourava a FK e a tela fechava sem aviso.
     */
    fun remover(tenantId: UUID, userId: UUID): ResultadoRemocao {
        val row = TenantTx.run(tenantId) {
            UsersTable.selectAll().where { (UsersTable.tenantId eq tenantId) and (UsersTable.id eq userId) }.singleOrNull()
        } ?: return ResultadoRemocao.NAO_ENCONTRADO

        val excluiu = runCatching {
            TenantTx.run(tenantId) {
                UsersTable.deleteWhere { (UsersTable.tenantId eq tenantId) and (UsersTable.id eq userId) }
            }
        }.isSuccess
        if (!excluiu) {
            TenantTx.run(tenantId) {
                UsersTable.update({ (UsersTable.tenantId eq tenantId) and (UsersTable.id eq userId) }) {
                    it[ativo] = false
                    it[atualizadoEm] = Instant.now()
                }
            }
            return ResultadoRemocao.DESATIVADO
        }
        transaction(SharedDatabase.shared) {
            UserLoginLookupTable.deleteWhere { UserLoginLookupTable.email eq row[UsersTable.email] }
        }
        return ResultadoRemocao.EXCLUIDO
    }

    /** Resolve tenant a partir do e-mail (banco central), depois busca o usuário no banco certo. */
    fun buscarParaLogin(email: String): UsuarioParaLogin? {
        val emailNormalizado = normalizar(email)
        val lookup = transaction(SharedDatabase.shared) {
            UserLoginLookupTable.selectAll().where { UserLoginLookupTable.email eq emailNormalizado }.singleOrNull()
        } ?: return null

        val tenantId = lookup[UserLoginLookupTable.tenantId]
        val userId = lookup[UserLoginLookupTable.userId]

        val row = TenantTx.run(tenantId) {
            UsersTable.selectAll().where { UsersTable.id eq userId }.singleOrNull()
        } ?: return null

        return UsuarioParaLogin(
            tenantId = tenantId,
            userId = userId,
            senhaHash = row[UsersTable.senhaHash],
            perfil = row[UsersTable.perfil],
            ativo = row[UsersTable.ativo],
            nome = row[UsersTable.nome],
            email = row[UsersTable.email],
            turno = row[UsersTable.turno],
            deveRedefinirSenha = row[UsersTable.deveRedefinirSenha],
        )
    }

    fun validarSenha(senhaPlana: String, hash: String?): Boolean =
        hash != null && BCrypt.checkpw(senhaPlana, hash)

    /** Gera token de "esqueci senha" (30min) — envio de e-mail é TODO (sem SMTP configurado ainda). */
    fun gerarTokenReset(email: String): String? {
        val emailNormalizado = normalizar(email)
        val lookup = transaction(SharedDatabase.shared) {
            UserLoginLookupTable.selectAll().where { UserLoginLookupTable.email eq emailNormalizado }.singleOrNull()
        } ?: return null

        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(SecureRandom().generateSeed(24))
        val tenantId = lookup[UserLoginLookupTable.tenantId]
        val userId = lookup[UserLoginLookupTable.userId]

        TenantTx.run(tenantId) {
            UsersTable.update({ UsersTable.id eq userId }) {
                it[resetToken] = token
                it[resetTokenExpira] = Instant.now().plusSeconds(30 * 60)
            }
        }
        return token
    }

    /** Token de reset não carrega o tenant — a rota pública exige e-mail + token juntos. */
    fun redefinirComTokenEEmail(email: String, token: String, senhaNova: String): Boolean {
        val emailNormalizado = normalizar(email)
        val lookup = transaction(SharedDatabase.shared) {
            UserLoginLookupTable.selectAll().where { UserLoginLookupTable.email eq emailNormalizado }.singleOrNull()
        } ?: return false

        val tenantId = lookup[UserLoginLookupTable.tenantId]
        val userId = lookup[UserLoginLookupTable.userId]

        return TenantTx.run(tenantId) {
            val row = UsersTable.selectAll().where { UsersTable.id eq userId }.singleOrNull() ?: return@run false
            val tokenValido = row[UsersTable.resetToken] == token
            val expira = row[UsersTable.resetTokenExpira]
            val naoExpirou = expira != null && expira.isAfter(Instant.now())
            if (!tokenValido || !naoExpirou) return@run false

            UsersTable.update({ UsersTable.id eq userId }) {
                it[senhaHash] = BCrypt.hashpw(senhaNova, BCrypt.gensalt())
                it[resetToken] = null
                it[resetTokenExpira] = null
                it[deveRedefinirSenha] = false
                it[atualizadoEm] = Instant.now()
            }
            true
        }
    }

    private fun ResultRow.toDto() = UsuarioDto(
        id = this[UsersTable.id].toString(),
        nome = this[UsersTable.nome],
        email = this[UsersTable.email],
        perfil = this[UsersTable.perfil],
        ativo = this[UsersTable.ativo],
        crachaoCodigo = this[UsersTable.crachaoCodigo],
        turno = this[UsersTable.turno],
        codusuSankhya = this[UsersTable.codigoErp],
        deveRedefinirSenha = this[UsersTable.deveRedefinirSenha],
    )

    /** TSIUSU.CODUSU vinculado ao usuário do WMS (codigo_erp) — null sem vínculo. */
    fun codusuSankhya(tenantId: UUID, userId: UUID): Int? = TenantTx.run(tenantId) {
        UsersTable.selectAll()
            .where { (UsersTable.tenantId eq tenantId) and (UsersTable.id eq userId) }
            .singleOrNull()
            ?.get(UsersTable.codigoErp)
    }
}
