package io.panelassistant.android.dashboard

/** Actual initial-document source, selected only by an injected, captured native document port. */
internal object EntityObserverHostSource {
    fun script(
        document: String,
        haUrl: String,
        origins: Collection<String>,
        nativeSource: String,
        loadSource: String,
        codecSource: String,
        featureCostsEnabled: Boolean = true,
        mountedAutoEntities: Boolean = false,
    ): String {
        val export = "export function createSourceCodec"
        require(codecSource.length <= 65_536 && codecSource.indexOf(export) >= 0 && codecSource.indexOf(export) == codecSource.lastIndexOf(export))
        val codec = codecSource.replaceFirst(export, "function createSourceCodec")
        require(!Regex("\\b(?:export|import)\\b").containsMatchIn(codec))
        return EntityObserverBootstrap.script(document, nativeSource) + "\n" +
            EntityObserverAssembly.script(
                haUrl, origins, loadSource, featureCostsEnabled, accessOnly = true,
                mountedEntityCardWitness = mountedAutoEntities,
                autoEntitiesDeviceGrid = mountedAutoEntities,
            ) + "\n" + """
            (()=>{
              let closed=false,load=null,native=null,discovery=null,observedRoute=null;
              const events=['location-changed','popstate','pagehide'];
              function removeDiscovery(){
                if(!discovery)return false;
                const {proto,fetch,descriptor,wrapper}=discovery;discovery=null;
                try{
                  if(proto._fetchConfig!==wrapper)return false;
                  if(descriptor)Object.defineProperty(proto,'_fetchConfig',descriptor);else delete proto._fetchConfig;
                  return proto._fetchConfig===fetch;
                }catch(e){return false}
              }
              function stop(reason){
                if(closed)return;closed=true;
                removeDiscovery();
                try{if(load)load.stop(reason)}catch(e){}
                for(const event of events)try{window.removeEventListener(event,changed)}catch(e){}
              }
              function page(route,panel,dashboard){
                if(typeof route!=='string'||route!==window.location.pathname)throw Error('observer_route_changed');
                const root=document.querySelector('home-assistant'),hass=root&&root.hass,panels=hass&&hass.panels;
                const match=/^\/([a-z0-9_-]{1,64})(\/.*)?${'$'}/.exec(route);
                if(!match||!panels||!Object.hasOwn(panels,match[1]))throw Error('observer_not_dashboard');
                const key=match[1],registered=panels[key],prefix='/'+key,path=match[2]||'';
                if(!registered||registered.component_name!=='lovelace'||registered.url_path!==key)throw Error('observer_unregistered_dashboard');
                if(panel&&(dashboard!==key||panel.urlPath!==registered.url_path||panel.panel!==registered||
                  panel.hass?.connection!==hass.connection||panel.route?.prefix!==prefix||panel.route?.path!==path||
                  panel.route.prefix+panel.route.path!==route))throw Error('observer_ambiguous_route');
                // This is the untouched protocol path suffix, not a resolved saved-view index.
                const view=path.slice(1);
                if(view.length>255||[...view].some(c=>{const n=c.codePointAt(0);return n>=0xd800&&n<=0xdfff}))throw Error('observer_invalid_view');
                return view;
              }
              function changed(event){
                if(event.type==='pagehide'){stop('document_ended');return}
                if(load&&window.location.pathname!==observedRoute){
                  const route=window.location.pathname;
                  // Only Lovelace's default-view replacement of a bare dashboard route; the load decides.
                  if(event.type==='location-changed'&&event.detail?.replace===true&&load.follow(route)){observedRoute=route;return}
                  stop('observer_route_changed');return
                }
                try{page(window.location.pathname)}catch(e){stop('observer_left_dashboard')}
              }
              try{
                if(window.top!==window||window.__panelAssistantWebView!==true)return;
                native=window.__panelAssistantEntityObserverNative;
                const start=window.__panelAssistantStartEntityObserver;
                if(!native||typeof start!=='function')return;
                delete window.__panelAssistantStartEntityObserver;
                // Registry hydration may follow element definition. Until an actual fresh loader
                // call validates it, no collector, state proxy or polling timer is installed.
                if(document.querySelector('home-assistant')?.hass?.panels)page(window.location.pathname);
                if(!window.customElements||typeof window.customElements.whenDefined!=='function'||typeof window.customElements.get!=='function')throw Error('observer_frontend_unavailable');
                for(const event of events)window.addEventListener(event,changed);
                $codec
                const codec=createSourceCodec({crypto:window.crypto??null,TextEncoder:window.TextEncoder});
                // Definition discovery qualifies only later observed requests. It does not certify
                // a first/default load or replace a promise the frontend already consumed.
                Promise.resolve(window.customElements.whenDefined('ha-panel-lovelace')).then(()=>{
                  if(closed)return;
                  try{
                    if(window.__panelAssistantEntityObserverNative!==native)throw Error('observer_document_changed');
                    if(document.querySelector('home-assistant')?.hass?.panels)page(window.location.pathname);
                    const proto=window.customElements.get('ha-panel-lovelace')?.prototype,fetch=proto?._fetchConfig;
                    if(typeof fetch!=='function'||Object.hasOwn(proto,Symbol.for('panel-assistant.entity-observer-load')))throw Error('observer_frontend_unavailable');
                    const descriptor=Object.getOwnPropertyDescriptor(proto,'_fetchConfig');
                    function wrapper(...args){
                      let next=fetch;
                      if(!closed)try{
                        const route=window.location.pathname;
                        page(route,this,this.urlPath);
                        if(window.__panelAssistantEntityObserverNative!==native)throw Error('observer_document_changed');
                        if(discovery?.wrapper!==wrapper||!removeDiscovery())throw Error('observer_discovery_changed');
                        const started=start({panelPrototype:proto,codec:codec.identity,viewForLoad:input=>page(input.route,input.panel,input.dashboard)});
                        if(!started?.active)throw Error('observer_frontend_setup');
                        load=started;observedRoute=route;
                        next=proto._fetchConfig;
                      }catch(e){stop('observer_frontend_setup')}
                      return Reflect.apply(next,this,args);
                    }
                    discovery={proto,fetch,descriptor,wrapper};
                    Object.defineProperty(proto,'_fetchConfig',{configurable:true,writable:true,enumerable:descriptor?.enumerable??false,value:wrapper});
                  }catch(e){stop('observer_frontend_setup')}
                }).catch(()=>stop('observer_frontend_setup'));
              }catch(e){stop('observer_host_setup')}
            })();
            """.trimIndent()
    }
}
