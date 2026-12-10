import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import tailwindcss from '@tailwindcss/vite';

const host = process.env.TAURI_DEV_HOST;

export default defineConfig({
  plugins: [react(), tailwindcss()],
  clearScreen: false,
  server: {
    port: 1420,
    strictPort: false,
    host: host || '127.0.0.1',
    hmr: host
      ? {
          protocol: 'ws',
          host,
          port: 1421,
        }
      : undefined,
    watch: {
      ignored: ['**/src-tauri/**'],
    },
  },
  build: {
    target: 'es2022',
    outDir: 'dist',
    sourcemap: false,
    rollupOptions: {
      output: {
        manualChunks(id) {
          if (!id.includes('node_modules')) return undefined;
          if (id.includes('/react/') || id.includes('/react-dom/') || id.includes('/zustand/') || id.includes('/scheduler/')) {
            return 'react';
          }
          if (id.includes('/react-markdown/') || id.includes('/remark-') || id.includes('/unified/') || id.includes('/micromark') || id.includes('/mdast') || id.includes('/hast')) {
            return 'markdown';
          }
          if (id.includes('/@xterm/')) {
            return 'xterm';
          }
          if (id.includes('/qrcode/') || id.includes('/jsqr/')) {
            return 'qr';
          }
          if (id.includes('/lucide-react/')) {
            return 'icons';
          }
          if (id.includes('/@tauri-apps/')) {
            return 'tauri';
          }
          return undefined;
        },
      },
    },
  },
});
