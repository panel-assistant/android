package io.panelassistant.android

/**
 * The WebView and origin survive a reload. The injected externalAppV2 object belongs to one frame.
 * Reply to that object, then let its document report readiness with the epoch it received at commit.
 * Either event can arrive first. An outgoing frame cannot borrow its successor's epoch.
 */
internal object DashboardLaunchHandoff {
    const val LOADED = "haPaneld.frontendLoaded"

    fun commit(epoch: Long, covered: Boolean) =
        "window.__haPaneldCommit && window.__haPaneldCommit('$epoch', $covered);"

    val start = """
        (() => {
          const bus = window.externalAppV2;
          const panel = window.haPaneldV2;
          if (window !== window.top || !bus || !panel) return;
          let epoch, loaded = false;
          let observer, deadline, awaitingUpgrade = false;
          function stopWatching() {
            if (observer) observer.disconnect();
            observer = null;
            clearTimeout(deadline);
            window.removeEventListener('pagehide', stopWatching);
          }
          function send(type) {
            stopWatching();
            panel.postMessage(JSON.stringify({type, epoch}));
          }
          function onMessage(event) {
            if (event.data !== "$LOADED" || loaded) return;
            loaded = true;
            bus.removeEventListener('message', onMessage);
            if (epoch) send('launchLoaded');
          }
          bus.addEventListener('message', onMessage);

          // HA removes its launch element before frontend/loaded. Only explicit recovery UI
          // may exit here. Lit updates the existing init page inside its own shadow root.
          function inspect() {
            if (!observer) return;
            const box = document.getElementById('ha-launch-screen-info-box');
            const init = box && box.querySelector('ha-init-page');
            const root = init && init.shadowRoot;
            if (document.querySelector('ha-authorize, ha-onboarding, form input[type=password]') ||
                (box && (box.querySelector('button') || (!box.childElementCount && box.textContent.trim()))) ||
                (init && (init.error || init.migration)) || (root && root.querySelector('ha-button'))) {
              send('launchRecovery');
              return;
            }
            if (root) observer.observe(root, {childList: true, subtree: true, characterData: true});
            if (init && !root && !awaitingUpgrade && !customElements.get('ha-init-page')) {
              awaitingUpgrade = true;
              customElements.whenDefined('ha-init-page').then(inspect);
            }
          }
          window.__haPaneldCommit = (value, covered) => {
            if (epoch) return;
            epoch = value;
            if (loaded) return send('launchLoaded');
            if (!covered) return;
            observer = new MutationObserver(inspect);
            observer.observe(document, {childList: true, subtree: true});
            deadline = setTimeout(stopWatching, ${DashboardRendererPacer.INITIAL_HANDSHAKE_MS});
            window.addEventListener('pagehide', stopWatching);
            inspect();
          };
        })();
    """.trimIndent()
}
