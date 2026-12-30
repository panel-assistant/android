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
          caches.keys().then(names=>names.forEach(name=>{if(/^(workbox-|file-cache$|brands$)/.test(name))caches.delete(name);}));
          indexedDB.deleteDatabase('workbox-expiration');
        }catch(_){}})()
        """.trimIndent()
}
