import { defineConfig } from 'vite'

export default defineConfig({
  root: 'src',
  base: './',
  build: {
    outDir: '../dist',
    emptyOutDir: true,
    target: 'es2020',
    modulePreload: false,
    rollupOptions: {
      // foliate-js lazily imports archive/PDF helpers we never ship; books come from our own loader. mobi.js and fb2.js
      // are shipped (C-131): the reader imports them itself; view.js's lazy imports of them are never reached.
      external: [/vendor\/zip\.js$/, /vendor\/fflate\.js$/, /vendor\/pdfjs\//, /\/(pdf|comic-book|tts)\.js$/],
    },
  },
  test: { root: '.', environment: 'jsdom', include: ['test/**/*.test.ts'] },
})
