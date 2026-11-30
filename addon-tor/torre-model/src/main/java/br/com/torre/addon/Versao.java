package br.com.torre.addon;

/** Versão do contrato entre a Torre e o addon TOR (a Torre confere antes de chamar os serviços). */
public final class Versao {
    public static final String CONTRATO = "7"; // 7 = dividirLotes refaz a ligação com o pedido (TGFVAR) e devolve ITENS por lote, 29/11/2026; 6 = aprovar com LOTES (validade/fabricação antes de confirmar), 29/11/2026; 5 = RecebimentoSP.dividirLotes (lote da doca na nota), 28/11/2026; 4 = RecebimentoSP.doca (leitura da doca), 28/11/2026; 3 = endereçamento (EnderecamentoSP + job), 27/11/2026; 2 = plano B, 25/11/2026

    private Versao() {
    }
}
