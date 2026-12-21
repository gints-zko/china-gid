const CACHE = 'pdd-v1.1.12-b1';
const FILES = ['./', 'index.html', 'style.css', 'app.js', 'policy.js', 'config.json', 'manifest.json', 'icon-192.png', 'icon-512.png'];
self.addEventListener('install', e => e.waitUntil(caches.open(CACHE).then(c => c.addAll(FILES)).then(() => self.skipWaiting())));
self.addEventListener('activate', e => e.waitUntil(caches.keys().then(k => Promise.all(k.filter(n => n.startsWith('pdd-v') && n !== CACHE).map(n => caches.delete(n)))).then(() => self.clients.claim())));
self.addEventListener('fetch', e => {
  const url = new URL(e.request.url);
  if (url.origin !== location.origin || url.pathname.includes('/api/')) return;
  if (e.request.method === 'POST' && url.pathname.endsWith('/share')) {
    e.respondWith((async () => {
      const form = await e.request.formData(), files = form.getAll('image').filter(f => typeof f !== 'string').slice(0, 6);
      const cache = await caches.open('pdd-share');
      const text = ['title', 'text', 'url'].map(k => form.get(k)).filter(x => typeof x === 'string' && x).join('\n');
      if (text) await cache.put('shared-text', new Response(text));
      await Promise.all(files.map((f, i) => cache.put(`shared-${Date.now()}-${i}`, new Response(f))));
      return Response.redirect('./index.html?shared=1', 303);
    })());
  } else if (e.request.method === 'GET') {
    e.respondWith(fetch(e.request).catch(() => caches.match(e.request, { ignoreSearch: true })));
  }
});
