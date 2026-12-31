// The page shell's download handler as the panel ships it, cut from a page PicklesPageFixtureTest rendered.
import { readFile } from 'node:fs/promises';

export const renderedPage = (name) => readFile(new URL(`../../../app/build/test-fixtures/pickles/${name}-en.html`, import.meta.url), 'utf8');

export async function downloadHandler() {
  const scripts = [...(await renderedPage('dashboard')).matchAll(/<script>([\s\S]*?)<\/script>/g)].map((match) => match[1]);
  const found = scripts.filter((script) => script.includes("'a[data-op]'"));
  if (found.length !== 1) throw new Error(`expected one download handler in the rendered page, found ${found.length}`);
  return found[0];
}
