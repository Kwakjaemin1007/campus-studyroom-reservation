import { fileURLToPath, URL } from 'node:url';
import react from '@vitejs/plugin-react';
import { loadEnv } from 'vite';
import { defineConfig } from 'vitest/config';

// 개발 서버가 /api 요청을 Spring 서버로 대신 보내 준다(브라우저 입장에서는 같은 출처라 CORS가 필요 없다).
// 서버 주소는 VITE_API_TARGET 으로 바꾼다(기본 http://localhost:8080). 예전 이름 VITE_BACKEND_ORIGIN 도 받는다.
// 셸 환경 변수와 .env.local 모두 읽는다.
export default defineConfig(({ mode }) => {
  const env = { ...loadEnv(mode, process.cwd(), ''), ...process.env };
  const target = env.VITE_API_TARGET || env.VITE_BACKEND_ORIGIN || 'http://localhost:8080';

  const proxy = {
    '/api': {
      target,
      changeOrigin: true,
      rewrite: (path: string) => path.replace(/^\/api/, ''),
      // 브라우저가 붙인 Origin(예: localhost:5173, 터널 주소)을 그대로 넘기면 Spring 이 이것을 교차 출처 요청으로 보고
      // studyroom.cors.allowed-origins 에 없는 주소를 403 으로 거절한다. 프록시를 거친 요청은 같은 출처이므로 뗀다.
      configure: (p: { on: (event: 'proxyReq', handler: (req: { removeHeader: (name: string) => void }) => void) => void }) => {
        p.on('proxyReq', (req) => req.removeHeader('origin'));
      },
    },
  };

  return {
    // 데모 빌드는 정적 호스팅(하위 경로 포함)에서 열리도록 상대 경로로 만든다.
    base: env.VITE_DEMO === '1' ? './' : '/',
    plugins: [react()],
    resolve: {
      alias: { '@': fileURLToPath(new URL('./src', import.meta.url)) },
    },
    // 팀 공유용 임시 터널(cloudflared) 주소를 허용한다. Vite는 모르는 Host 헤더를 기본으로 막는다.
    server: { port: 5173, proxy, allowedHosts: ['.trycloudflare.com'] },
    preview: { port: 4173, proxy, allowedHosts: ['.trycloudflare.com'] },
    test: {
      environment: 'node',
      include: ['src/**/*.test.ts'],
    },
  };
});
