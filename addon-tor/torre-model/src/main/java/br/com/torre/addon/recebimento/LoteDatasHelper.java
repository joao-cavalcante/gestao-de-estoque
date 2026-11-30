package br.com.torre.addon.recebimento;

import br.com.sankhya.jape.EntityFacade;
import br.com.sankhya.modelcore.comercial.ControleLoteHelper;
import br.com.sankhya.modelcore.comercial.util.LoteInfoUtil;
import br.com.sankhya.modelcore.util.EntityFacadeFactory;
import br.com.sankhya.modelcore.util.MGECoreParameter;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Validade e fabricação dos lotes da compra, gravadas no estoque do lote ANTES da confirmação (Torre D3, 29/11/2026).
 *
 * Na confirmação de compra o Sankhya chama `EstoqueHelpper.validarDtVal` depois de lançar o estoque e recusa lote sem
 * validade (LOTEDTVAL) e/ou sem fabricação (LOTEDTFAB) — por produto quando LOTEDTVALFABPRO. A gravação é a mesma do
 * `CACSP.salvarInformacoesLote` (o usuário de integração não tem acesso a esse serviço): `ControleLoteHelper`
 * (cria a linha de estoque do lote se ainda não existe), com as mesmas travas — validade vencida (COM_E00200, salvo
 * PERPRODVENC) e fabricação futura (COM_E00201).
 */
public final class LoteDatasHelper {

    public static final class Datas {
        final BigDecimal codprod;
        final String lote;
        final Timestamp validade;
        final Timestamp fabricacao;

        public Datas(BigDecimal codprod, String lote, Timestamp validade, Timestamp fabricacao) {
            this.codprod = codprod;
            this.lote = lote;
            this.validade = validade;
            this.fabricacao = fabricacao;
        }
    }

    /** "2027-05-01" ou "01/05/2027" → Timestamp; vazio → null. */
    public static Timestamp data(Object v) throws Exception {
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        if (s.isEmpty() || "null".equals(s)) return null;
        SimpleDateFormat f = new SimpleDateFormat(s.contains("/") ? "dd/MM/yyyy" : "yyyy-MM-dd");
        f.setLenient(false);
        return new Timestamp(f.parse(s.length() > 10 ? s.substring(0, 10) : s).getTime());
    }

    /** Grava as datas nos itens da nota com esse produto e lote. Devolve o que gravou (para o log). */
    public List<String> gravar(BigDecimal nunota, List<Datas> datas) throws Exception {
        List<String> feitos = new ArrayList<String>();
        if (datas == null || datas.isEmpty()) return feitos;
        EntityFacade dwf = EntityFacadeFactory.getDWFFacade();
        boolean permiteVencido = MGECoreParameter.getParameterAsBoolean("com.permite.produto.vencido");
        long agora = System.currentTimeMillis();
        for (Datas d : datas) {
            if (d.validade == null && d.fabricacao == null) continue;
            if (d.validade != null && d.validade.getTime() < agora && !permiteVencido) {
                throw new Exception("Produto " + d.codprod + ", lote " + d.lote + ": validade vencida.");
            }
            if (d.fabricacao != null && d.fabricacao.getTime() > agora) {
                throw new Exception("Produto " + d.codprod + ", lote " + d.lote + ": fabricação no futuro.");
            }
            List<Map<String, Object>> itens = DocaHelper.lista2(
                "SELECT I.CODEMP, I.CODLOCALORIG, I.STATUSLOTE FROM TGFITE I WHERE I.NUNOTA = :NUNOTA AND I.CODPROD = :CODPROD AND I.SEQUENCIA > 0 "
                    + "AND I.CONTROLE = '" + d.lote.replace("'", "''") + "'",
                "NUNOTA", nunota, "CODPROD", d.codprod);
            for (Map<String, Object> it : itens) {
                LoteInfoUtil.EstoqueLoteInfo info = new LoteInfoUtil.EstoqueLoteInfo(
                    DocaHelper.dec(it.get("CODEMP")), d.codprod, DocaHelper.dec(it.get("CODLOCALORIG")), d.lote);
                info.setCodParc(BigDecimal.ZERO);
                info.setTipoEstoque("P");
                Object st = it.get("STATUSLOTE");
                info.setStatusLote(st == null || String.valueOf(st).trim().isEmpty() ? "N" : String.valueOf(st).trim());
                ControleLoteHelper h = new ControleLoteHelper(info);
                if (d.validade != null) h.salvarValidadeEstoque(d.validade, dwf);
                if (d.fabricacao != null) h.salvarFabricacaoEstoque(d.fabricacao, dwf);
                feitos.add(d.codprod + "/" + d.lote);
            }
        }
        return feitos;
    }
}
