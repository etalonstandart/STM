'use strict';

const CACHE_PREFIX='stm-multi-pwa-';
const CACHE_NAME=CACHE_PREFIX+'v13-fixed-zoom-system-photo-picker-20261215';
const APP_SHELL=[
  './','./index.html','./manifest.json','./icon.png','./icon-180.png','./html5-qrcode.min.js',
  './population/index.html','./commerce/index.html'
];
const REMOTE_LIBRARIES=[
  'https://www.gstatic.com/firebasejs/13.4.0/firebase-app-compat.js',
  'https://www.gstatic.com/firebasejs/13.4.0/firebase-auth-compat.js',
  'https://www.gstatic.com/firebasejs/13.4.0/firebase-database-compat.js',
  'https://www.gstatic.com/firebasejs/13.4.0/firebase-storage-compat.js'
];

self.addEventListener('install',event=>{
  event.waitUntil((async()=>{
    const cache=await caches.open(CACHE_NAME);
    await cache.addAll(APP_SHELL);
    await Promise.all(REMOTE_LIBRARIES.map(async url=>{
      try{
        const response=await fetch(url,{mode:'no-cors',cache:'reload'});
        if(response&&(response.ok||response.type==='opaque'))await cache.put(url,response.clone());
      }catch(error){console.warn('STM: Firebase SDK could not be cached:',url,error);}
    }));
    await self.skipWaiting();
  })());
});

self.addEventListener('activate',event=>{
  event.waitUntil((async()=>{
    const names=await caches.keys();
    await Promise.all(names.map(name=>{
      if(name.startsWith(CACHE_PREFIX)&&name!==CACHE_NAME)return caches.delete(name);
      return Promise.resolve(false);
    }));
    await self.clients.claim();
  })());
});

self.addEventListener('fetch',event=>{
  const request=event.request;
  if(request.method!=='GET')return;
  const url=new URL(request.url);
  const remote=REMOTE_LIBRARIES.includes(request.url);
  const sameOrigin=url.origin===self.location.origin;

  if(remote){
    event.respondWith((async()=>{
      const cache=await caches.open(CACHE_NAME);
      const cached=await cache.match(request);
      if(cached)return cached;
      const response=await fetch(request);
      if(response&&(response.ok||response.type==='opaque'))await cache.put(request,response.clone());
      return response;
    })());
    return;
  }
  if(!sameOrigin)return;

  if(request.mode==='navigate'){
    event.respondWith((async()=>{
      const cache=await caches.open(CACHE_NAME);
      try{
        const response=await fetch(request);
        if(response&&response.ok)await cache.put(request,response.clone());
        return response;
      }catch(error){
        return (await cache.match(request))||(await cache.match('./index.html'))||
          new Response('Приложение временно недоступно. Проверьте подключение к интернету.',{
            status:503,headers:{'Content-Type':'text/plain; charset=utf-8'}
          });
      }
    })());
    return;
  }

  event.respondWith((async()=>{
    const cache=await caches.open(CACHE_NAME);
    const cached=await cache.match(request);
    if(cached)return cached;
    const response=await fetch(request);
    if(response&&response.ok)await cache.put(request,response.clone());
    return response;
  })());
});
