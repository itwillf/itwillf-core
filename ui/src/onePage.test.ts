import { mkdtemp, rm, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { build, type Rolldown } from 'vite'
import { afterEach, beforeEach, expect, test } from 'vitest'
import { onePage } from '../vite.config'

let root: string

beforeEach(async () => {
  root = await mkdtemp(join(tmpdir(), 'one-page-'))
})
afterEach(() => rm(root, { recursive: true }))

const PAGE = '<!doctype html><html><head></head><body><script type="module" src="/main.js"></script></body></html>'

async function builtFrom(files: Record<string, string>) {
  await Promise.all(
    Object.entries({ 'index.html': PAGE, ...files }).map(([name, text]) => writeFile(join(root, name), text)),
  )
  const result = await build({ root, configFile: false, logLevel: 'silent', plugins: [onePage()], build: { write: false } })
  return (result as Rolldown.RolldownOutput).output
}

function textOf(file: Rolldown.OutputChunk | Rolldown.OutputAsset): string {
  return file.type === 'asset' ? String(file.source) : file.code
}

test('puts the script and the style into the page', async () => {
  const output = await builtFrom({
    'main.js': 'import "./main.css"; document.title = "$& $1 $$"',
    'main.css': 'body { color: red }',
  })

  expect(output.map((file) => file.fileName)).toEqual(['index.html'])
  const html = textOf(output[0])
  expect(html).toMatch(/<style>body\s*{\s*color:\s*red/)
  expect(html).toContain('$& $1 $$')
  expect(html).not.toContain('src=')
  expect(html).not.toContain('<link')
})

test('text in the script cannot end it', async () => {
  const [page] = await builtFrom({
    'main.js': 'window.texts = ["</script>", "</SCRIPT x", "<!-- <script>", `</script ${window.name}>`]',
  })

  const html = textOf(page)
  expect(html.match(/<\/script/gi)).toHaveLength(1)
  expect(html.match(/<script/gi)).toHaveLength(1)
  // The script still means the same.
  const code = html.slice(html.indexOf('>', html.indexOf('<script')) + 1, html.indexOf('</script'))
  const window = { name: 'x', texts: [] }
  new Function('window', code)(window)
  expect(window.texts).toEqual(['</script>', '</SCRIPT x', '<!-- <script>', '</script x>'])
})

test('a file left over fails the build', async () => {
  await expect(
    builtFrom({ 'main.js': 'import("./later.js")', 'later.js': 'document.title = "later"' }),
  ).rejects.toThrow(/later/)
})
