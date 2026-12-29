import type { Plugin } from 'vite'
import { defineConfig } from 'vitest/config'
import react from '@vitejs/plugin-react'

/**
 * Puts the built script and style into index.html, so that a page never asks a machine for a file
 * that only another version has. Fails the build if any file is left over. Files in public/ are
 * not part of this: their names do not change.
 */
export function onePage(): Plugin {
  return {
    name: 'one-page',
    enforce: 'post', // after Vite has written index.html
    config: () => ({ build: { modulePreload: false } }), // there is nothing to preload
    generateBundle(_, bundle) {
      const page = bundle['index.html']
      if (page?.type !== 'asset') {
        this.error('There is no index.html to put the script and the style into')
      }
      let html = String(page.source)
      // The replacements are functions, because in a text $ would have a meaning.
      html = html.replace(/<script\b[^>]*\ssrc="\/([^"]+)"[^>]*><\/script>/g, (tag, name: string) => {
        const script = bundle[name]
        if (script?.type !== 'chunk') return tag
        delete bundle[name]
        return `<script type="module">${withoutTags(script.code)}</script>`
      })
      html = html.replace(/<link\b[^>]*\shref="\/([^"]+\.css)"[^>]*>/g, (tag, name: string) => {
        const style = bundle[name]
        if (style?.type !== 'asset') return tag
        delete bundle[name]
        return `<style>${String(style.source).replace(/<\/(?=style)/gi, '<\\/')}</style>`
      })
      page.source = html

      const left = Object.keys(bundle).filter((name) => name !== 'index.html')
      if (left.length > 0) {
        this.error(`Not in the page: ${left.join(', ')}`)
      }
    },
  }
}

/**
 * Writes the s of every <script and </script in the code as an escape, which means the same to
 * JavaScript, so that the HTML around it does not end the script there. The exception is a
 * String.raw template, which would show the escape as it is: do not write such a tag in one.
 */
function withoutTags(code: string): string {
  return code.replace(/(<\/?)(s)(?=cript)/gi, (_, start: string, s: string) => `${start}\\u00${s === 's' ? '73' : '53'}`)
}

// In dev, the page runs on Vite and forwards API and WebSocket calls to the
// web app on :8080. In production both share one origin, so no proxy is needed.
export default defineConfig({
  plugins: [react(), onePage()],
  test: {
    include: ['src/**/*.test.{ts,tsx}'],
  },
  server: {
    proxy: {
      '/api': 'http://localhost:8080',
      '/ws': { target: 'ws://localhost:8080', ws: true },
    },
  },
})
