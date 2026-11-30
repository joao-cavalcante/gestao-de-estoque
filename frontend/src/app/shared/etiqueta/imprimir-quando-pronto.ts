/**
 * Imprime a página só depois de ela estar desenhada (30/11/2026): na aba nova o print disparava antes da carga e a
 * etiqueta saía em branco. Espera a carga, as fontes, as imagens (logo, barras) e dois quadros de desenho.
 */
export async function imprimirQuandoPronto(): Promise<void> {
  if (document.readyState !== 'complete') await new Promise<void>((r) => window.addEventListener('load', () => r(), { once: true }));
  try {
    await (document as Document & { fonts?: { ready: Promise<unknown> } }).fonts?.ready;
  } catch {
    /* sem API de fontes */
  }
  await Promise.all(
    Array.from(document.images).filter((i) => !i.complete).map((i) => new Promise<void>((r) => { i.onload = i.onerror = () => r(); })),
  );
  await new Promise<void>((r) => requestAnimationFrame(() => requestAnimationFrame(() => r())));
  window.print();
}
