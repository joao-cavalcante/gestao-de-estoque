package br.com.torre.addon.recebimento;

import br.com.sankhya.jape.EntityFacade;
import br.com.sankhya.jape.vo.DynamicVO;
import br.com.sankhya.jape.vo.PrePersistEntityState;
import br.com.sankhya.modelcore.auth.AuthenticationInfo;
import br.com.sankhya.modelcore.comercial.CentralItemNota;
import br.com.sankhya.modelcore.comercial.UnidadeProdutoUtils;
import br.com.sankhya.modelcore.comercial.centrais.CACHelper;
import br.com.sankhya.modelcore.util.EntityFacadeFactory;
import br.com.sankhya.ws.ServiceContext;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Divide o item da nota de COMPRA pendente pelos lotes conferidos na doca (Torre, D3 opção A — 28/11/2026).
 *
 * A conferência de entrada do Sankhya só confere o lote que já está no item da nota (EXPLODIRLOTE é proibido na entrada,
 * COM_E00028). O WMS nativo resolve assim (mgewms-model 5.21.2 `RecebimentoHelper.processaExplosaoLoteRecebimento`):
 * altera o item existente (QTDNEG, CONTROLE) e inclui um item por lote a mais, com o mesmo VLRUNIT/PERCDESC/local,
 * `CentralItemNota.recalcularValores` + `CACHelper.incluirAlterarItem`. Aqui é o mesmo, sem o lote "AJUSTE": a
 * quantidade da nota é repartida na proporção do conferido em cada lote (o total da nota não muda; a divergência de
 * quantidade continua sendo tratada pela conferência, lote a lote).
 *
 * Pedido de compra (TGFVAR): como o WMS — remove as ligações do item, divide, e recria repartindo a QTDATENDIDA de cada
 * origem entre os itens dos lotes, na ordem, até esgotar (incluirAlterarTGFVAR do RecebimentoHelper do WMS).
 * Idempotente: produto já dividido (sem item genérico e com os lotes pedidos) é pulado.
 */
public final class LoteNotaHelper {

    public static final class Lote {
        final String lote;
        final BigDecimal qtd;

        public Lote(String lote, BigDecimal qtd) {
            this.lote = lote;
            this.qtd = qtd;
        }
    }

    public Map<String, Object> dividir(BigDecimal nunota, Map<BigDecimal, List<Lote>> lotesPorProduto) throws Exception {
        EntityFacade dwf = EntityFacadeFactory.getDWFFacade();
        Map<String, Object> r = new LinkedHashMap<String, Object>();
        List<Map<String, Object>> cab = DocaHelper.lista("SELECT STATUSNOTA, TIPMOV FROM TGFCAB WHERE NUNOTA = :NUNOTA", "NUNOTA", nunota);
        if (cab.isEmpty()) throw new Exception("Nota " + nunota + " não encontrada.");
        if ("L".equals(String.valueOf(cab.get(0).get("STATUSNOTA")))) throw new Exception("Nota " + nunota + " já confirmada: não dá para dividir por lote.");
        if (!"C".equals(String.valueOf(cab.get(0).get("TIPMOV")).trim())) throw new Exception("Nota " + nunota + " não é compra.");

        CentralItemNota cin = new CentralItemNota();
        CACHelper cac = new CACHelper();
        // Como o WMS nativo na explosão de lote: a alteração de item corre "pela Central".
        Object centralAntes = br.com.sankhya.jape.util.JapeSessionContext.getProperty("br.com.sankhya.com.CentralCompraVenda");
        br.com.sankhya.jape.util.JapeSessionContext.putProperty("br.com.sankhya.com.CentralCompraVenda", Boolean.TRUE);
        try {
        List<Map<String, Object>> feitos = new ArrayList<Map<String, Object>>();

        for (Map.Entry<BigDecimal, List<Lote>> e : lotesPorProduto.entrySet()) {
            BigDecimal codprod = e.getKey();
            List<Lote> lotes = e.getValue();
            Map<String, Object> res = new LinkedHashMap<String, Object>();
            res.put("CODPROD", codprod);
            List<Map<String, Object>> itens = DocaHelper.lista2(
                "SELECT I.SEQUENCIA, I.QTDNEG, I.VLRUNIT, I.PERCDESC, I.CODLOCALORIG, I.CONTROLE, NVL(P.DECQTD, 3) DECQTD "
                    + "FROM TGFITE I JOIN TGFPRO P ON P.CODPROD = I.CODPROD WHERE I.NUNOTA = :NUNOTA AND I.CODPROD = :CODPROD AND I.SEQUENCIA > 0 ORDER BY I.SEQUENCIA",
                "NUNOTA", nunota, "CODPROD", codprod);
            List<Map<String, Object>> genericos = new ArrayList<Map<String, Object>>();
            for (Map<String, Object> it : itens) {
                Object c = it.get("CONTROLE");
                if (c == null || String.valueOf(c).trim().isEmpty()) genericos.add(it);
            }
            if (genericos.isEmpty()) {
                res.put("SITUACAO", "JA_DIVIDIDO");
                res.put("ITENS", itensPorLote(nunota, codprod));
                feitos.add(res);
                continue;
            }
            if (genericos.size() > 1) throw new Exception("Produto " + codprod + " tem " + genericos.size() + " itens sem lote na nota: divisão não suportada.");
            Map<String, Object> g = genericos.get(0);
            BigDecimal seq = DocaHelper.dec(g.get("SEQUENCIA"));
            // Ligações com o pedido de compra: guardadas e removidas antes de alterar (como o WMS), recriadas no fim.
            List<Map<String, Object>> vars = DocaHelper.lista2(
                "SELECT NUNOTAORIG, SEQUENCIAORIG, QTDATENDIDA, STATUSNOTA FROM TGFVAR WHERE NUNOTA = :NUNOTA AND SEQUENCIA = :SEQ ORDER BY NUNOTAORIG, SEQUENCIAORIG",
                "NUNOTA", nunota, "SEQ", seq);
            for (Map<String, Object> v : vars) {
                dwf.removeEntity("CompraVendavariosPedido", new Object[]{nunota, seq, DocaHelper.dec(v.get("NUNOTAORIG")), DocaHelper.dec(v.get("SEQUENCIAORIG"))});
            }
            BigDecimal qtdNota = DocaHelper.dec(g.get("QTDNEG"));
            BigDecimal vlrUnit = DocaHelper.dec(g.get("VLRUNIT"));
            BigDecimal percDesc = DocaHelper.dec(g.get("PERCDESC"));
            if (percDesc == null) percDesc = BigDecimal.ZERO;
            BigDecimal local = DocaHelper.dec(g.get("CODLOCALORIG"));
            int dec = DocaHelper.dec(g.get("DECQTD")).intValue();

            BigDecimal total = BigDecimal.ZERO;
            for (Lote l : lotes) total = total.add(l.qtd);
            if (total.signum() <= 0) throw new Exception("Produto " + codprod + " sem quantidade nos lotes.");

            // Repartição proporcional, a última parte leva o resto (o total da nota não muda).
            List<BigDecimal> partes = new ArrayList<BigDecimal>();
            BigDecimal resto = qtdNota;
            for (int i = 0; i < lotes.size(); i++) {
                BigDecimal q = i == lotes.size() - 1 ? resto
                    : qtdNota.multiply(lotes.get(i).qtd).divide(total, dec, RoundingMode.HALF_UP);
                partes.add(q);
                resto = resto.subtract(q);
            }
            for (BigDecimal q : partes) {
                if (q.signum() <= 0) throw new Exception("Produto " + codprod + ": a divisão daria lote com quantidade zero — confira as quantidades.");
            }

            // 1) o item existente fica com o primeiro lote
            DynamicVO itemVO = (DynamicVO) dwf.findEntityByPrimaryKeyAsVO("ItemNota", new Object[]{nunota, seq});
            itemVO.setProperty("QTDNEG", partes.get(0));
            itemVO.setProperty("CONTROLE", lotes.get(0).lote);
            itemVO.setProperty("VLRTOT", valorTotal(partes.get(0), vlrUnit, percDesc));
            UnidadeProdutoUtils.converterUNPadraoParaUNAlternativa(itemVO);
            cin.recalcularValores("QTDNEG", itemVO.asBigDecimalOrZero("QTDNEG").toString(), itemVO, nunota);
            List<DynamicVO> alterados = new ArrayList<DynamicVO>();
            alterados.add(itemVO);
            cac.incluirAlterarItem(nunota, ServiceContext.getCurrent(), (org.jdom.Element) null, false, alterados);

            // 2) um item novo para cada lote a mais
            List<BigDecimal> seqs = new ArrayList<BigDecimal>();
            seqs.add(seq);
            if (lotes.size() > 1) {
                List<PrePersistEntityState> novos = new ArrayList<PrePersistEntityState>();
                for (int i = 1; i < lotes.size(); i++) {
                    DynamicVO vo = (DynamicVO) dwf.getDefaultValueObjectInstance("ItemNota");
                    vo.setProperty("CODPROD", codprod);
                    vo.setProperty("QTDNEG", partes.get(i));
                    vo.setProperty("CONTROLE", lotes.get(i).lote);
                    vo.setProperty("VLRTOT", valorTotal(partes.get(i), vlrUnit, percDesc));
                    vo.setProperty("VLRUNIT", vlrUnit);
                    vo.setProperty("PERCDESC", percDesc);
                    vo.setProperty("CODLOCALORIG", local);
                    vo.setProperty("OBSERVACAO", "Lote dividido na doca (Torre)");
                    cin.recalcularValores("QTDNEG", vo.asBigDecimalOrZero("QTDNEG").toString(), vo, nunota);
                    novos.add(PrePersistEntityState.build(dwf, "ItemNota", vo, null, null));
                    vo.setAceptTransientProperties(true);
                    vo.setProperty("__IS_INSERINDO_DESCONTO_PUI", Boolean.TRUE);
                }
                cac.incluirAlterarItem(nunota, AuthenticationInfo.getCurrent(), novos, true);
                for (PrePersistEntityState n : novos) seqs.add(n.getNewVO().asBigDecimal("SEQUENCIA"));
            }
            // 3) ligações com o pedido recriadas: a QTDATENDIDA de cada origem vai para os itens, na ordem, até esgotar.
            BigDecimal[] livre = partes.toArray(new BigDecimal[0]);
            for (Map<String, Object> v : vars) {
                BigDecimal resta = DocaHelper.dec(v.get("QTDATENDIDA"));
                if (resta == null) resta = BigDecimal.ZERO;
                for (int i = 0; i < seqs.size() && resta.signum() > 0; i++) {
                    BigDecimal q = livre[i].min(resta);
                    if (q.signum() <= 0) continue;
                    vincularPedido(dwf, nunota, seqs.get(i), DocaHelper.dec(v.get("NUNOTAORIG")), DocaHelper.dec(v.get("SEQUENCIAORIG")),
                        v.get("STATUSNOTA") == null ? null : String.valueOf(v.get("STATUSNOTA")), q);
                    livre[i] = livre[i].subtract(q);
                    resta = resta.subtract(q);
                }
                // sobra (pedido atendido acima do que a nota tem): fica no primeiro item, como estava antes da divisão
                if (resta.signum() > 0) {
                    vincularPedido(dwf, nunota, seqs.get(0), DocaHelper.dec(v.get("NUNOTAORIG")), DocaHelper.dec(v.get("SEQUENCIAORIG")),
                        v.get("STATUSNOTA") == null ? null : String.valueOf(v.get("STATUSNOTA")), resta);
                }
            }
            res.put("SITUACAO", "DIVIDIDO");
            res.put("ITENS", itensPorLote(nunota, codprod));
            res.put("LOTES", lotes.size());
            feitos.add(res);
        }
        r.put("PRODUTOS", feitos);
        return r;
        } finally {
            if (centralAntes == null) br.com.sankhya.jape.util.JapeSessionContext.removeProperty("br.com.sankhya.com.CentralCompraVenda");
        }
    }

    /** Itens do produto na nota, por lote: LOTE, QTD (unidade padrão), SEQUENCIA — a Torre usa no envio da conferência. */
    private static List<Map<String, Object>> itensPorLote(BigDecimal nunota, BigDecimal codprod) throws Exception {
        List<Map<String, Object>> r = new ArrayList<Map<String, Object>>();
        for (Map<String, Object> l : DocaHelper.lista2(
            "SELECT SEQUENCIA, CONTROLE, QTDNEG FROM TGFITE WHERE NUNOTA = :NUNOTA AND CODPROD = :CODPROD AND SEQUENCIA > 0 ORDER BY SEQUENCIA",
            "NUNOTA", nunota, "CODPROD", codprod)) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("SEQUENCIA", l.get("SEQUENCIA"));
            m.put("LOTE", l.get("CONTROLE") == null ? "" : String.valueOf(l.get("CONTROLE")).trim());
            m.put("QTD", DocaHelper.dec(l.get("QTDNEG")).toPlainString());
            r.add(m);
        }
        return r;
    }

    /** Mesmo que RecebimentoHelper.incluirAlterarTGFVAR do WMS: soma na ligação existente ou cria. */
    private static void vincularPedido(EntityFacade dwf, BigDecimal nunota, BigDecimal seq, BigDecimal nuOrig, BigDecimal seqOrig,
                                       String statusNota, BigDecimal qtd) throws Exception {
        if (seq == null || seq.signum() <= 0 || seqOrig == null || seqOrig.signum() <= 0 || qtd.signum() <= 0) return;
        br.com.sankhya.jape.bmp.PersistentLocalEntity e = null;
        DynamicVO vo;
        try {
            e = dwf.findEntityByPrimaryKey("CompraVendavariosPedido", new Object[]{nunota, seq, nuOrig, seqOrig});
            vo = (DynamicVO) e.getValueObject();
            vo.setProperty("QTDATENDIDA", vo.asBigDecimal("QTDATENDIDA").add(qtd));
        } catch (Exception naoAchou) {
            vo = (DynamicVO) dwf.getDefaultValueObjectInstance("CompraVendavariosPedido");
            vo.setProperty("NUNOTA", nunota);
            vo.setProperty("SEQUENCIA", seq);
            vo.setProperty("NUNOTAORIG", nuOrig);
            vo.setProperty("SEQUENCIAORIG", seqOrig);
            vo.setProperty("QTDATENDIDA", qtd);
        }
        if (statusNota != null) vo.setProperty("STATUSNOTA", statusNota);
        if (e != null) e.setValueObject((br.com.sankhya.jape.vo.EntityVO) vo);
        else dwf.createEntity("CompraVendavariosPedido", (br.com.sankhya.jape.vo.EntityVO) vo);
    }

    private static BigDecimal valorTotal(BigDecimal qtd, BigDecimal vlrUnit, BigDecimal percDesc) {
        if (vlrUnit == null) return BigDecimal.ZERO;
        BigDecimal bruto = qtd.multiply(vlrUnit);
        BigDecimal desc = bruto.multiply(percDesc).divide(new BigDecimal("100"), 10, RoundingMode.HALF_UP);
        return bruto.subtract(desc).setScale(2, RoundingMode.HALF_UP);
    }
}
