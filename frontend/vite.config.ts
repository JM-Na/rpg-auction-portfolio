import react from '@vitejs/plugin-react';
import { defineConfig, loadEnv } from 'vite';

const apiRoutes = '^/(?:auctions|auth|me|members)(?:[/?]|$)';
const screenRoutes = /^\/(?:market|account|login)(?:\/|$)|^\/signup$/;

export default defineConfig(({ mode }) => {
  const { RPG_AUCTION_API_TARGET } = loadEnv(mode, process.cwd(), 'RPG_AUCTION_');

  return {
    // 지정된 화면 경로에만 HTML 진입점을 제공한다.
    appType: 'mpa',
    plugins: [
      react(),
      {
        name: 'rpg-auction-screen-routes',
        configureServer(server) {
          server.middlewares.use((request, _response, next) => {
            const pathname = request.url?.split('?', 1)[0] ?? '';
            const readsPage = request.method === 'GET' || request.method === 'HEAD';
            if (readsPage && request.headers.accept?.includes('text/html') && screenRoutes.test(pathname)) {
              request.url = '/index.html';
            }
            next();
          });
        },
      },
    ],
    server: {
      host: '127.0.0.1',
      port: 5173,
      strictPort: true,
      proxy: {
        [apiRoutes]: {
          target: RPG_AUCTION_API_TARGET || 'http://127.0.0.1:8080',
        },
      },
    },
  };
});
