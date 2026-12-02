import react from '@vitejs/plugin-react';
import { defineConfig, type Plugin } from 'vite';

// Proxy de dev vers l'ENT local (traefik :8090)
const proxyTarget = { target: 'http://localhost:8090', changeOrigin: false };

// @open-ent/bootstrap importe `@import url("/theme/brand.css")` dans son CSS : ce
// chemin est résolu par le navigateur au runtime (servi par l'hôte courant), pas par
// le bundle — `vite build` tente pourtant de l'inliner comme un fichier du projet et
// échoue avec ENOENT (postcss-import ne sait ignorer que les URLs http(s)/protocole-
// relatif, pas un chemin serveur absolu). On retire l'`@import` avant que le pipeline
// CSS de Vite ne le voie ; `main.tsx` injecte l'équivalent en `<link>` au runtime.
const stripRuntimeThemeCssImport = (): Plugin => ({
  name: 'strip-runtime-theme-css-import',
  enforce: 'pre',
  transform(code, id) {
    if (!id.replace(/\\/g, '/').endsWith('@open-ent/bootstrap/dist/index.css')) return;
    return code.replace(/@import\s*(?:url\(\s*)?["']\/theme\/brand\.css["']\s*\)?\s*;/, '');
  },
});

export default defineConfig(({ mode }) => ({
  // Servi sous /rbs par entcore (vue view/rbs-react.html générée depuis frontend/index.html)
  base: mode === 'production' ? '/rbs' : '',
  resolve: {
    dedupe: [
      'react',
      'react-dom',
      '@tanstack/react-query',
      'react-i18next',
      'i18next',
      'react-router-dom',
      '@open-ent/client',
      '@open-ent/react',
      '@open-ent/bootstrap',
    ],
  },
  build: {
    assetsDir: 'public',
    rollupOptions: {
      output: {
        // Tout porte une empreinte de contenu, entrée comprise (convention calendar, blog, wiki).
        // La vue n'est pas écrite à la main : Vite la génère (dist/index.html -> view/rbs-react.html)
        // avec les bons noms. Un `?v=` sur une entrée à nom fixe ne suffirait pas : les morceaux
        // différés importent `./index.js` SANS la requête, le navigateur charge alors l'entrée sous
        // deux adresses et l'import échoue ; et les morceaux à nom fixe resteraient en cache.
        entryFileNames: 'public/[name]-[hash].js',
        chunkFileNames: 'public/[name]-[hash].js',
        assetFileNames: 'public/[name]-[hash][extname]',
      },
    },
  },
  server: {
    port: 4200,
    proxy: {
      '/rbs': proxyTarget,
      '^/(?=assets|theme|locale|i18n|skin)': proxyTarget,
      '^/(?=auth|userbook|directory|portal|session|timeline|workspace|infra|conf|applications-list)':
        proxyTarget,
    },
  },
  plugins: [stripRuntimeThemeCssImport(), react()],
}));
