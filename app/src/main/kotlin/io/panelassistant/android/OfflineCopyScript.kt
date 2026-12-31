package io.panelassistant.android

/**
 * Keeps Home Assistant's offline copy of the dashboard off the panel's storage. Over HTTPS its frontend
 * installs a service worker that writes every card file again at each load, wearing out small flash chips.
 * A panel has no use for the copy: without Home Assistant it shows its own reconnecting page. So the page
 * finds no service workers, as on plain HTTP, and what an earlier version stored for this address goes.
 *
 * Only the frontend's own: an add-on's page in a frame keeps its service worker, and a card its caches.
 */
internal object OfflineCopyScript {
    val REMOVE =
        """
        (()=>{try{
          const workers=navigator.serviceWorker;
          if(window.top!==window||!workers)return;
          delete Navigator.prototype.serviceWorker;
          workers.getRegistrations().then(all=>all.forEach(worker=>{if(worker.scope===location.origin+'/')worker.unregister();}));
          // Workbox uses one expiration database across scopes. Leave it and other workers' caches alone.
          const frontend=['workbox-precache-v2-'+location.origin+'/','file-cache','brands'];
          caches.keys().then(names=>names.forEach(name=>{if(frontend.includes(name))caches.delete(name);}));
        }catch(_){}})()
        """.trimIndent()
}
