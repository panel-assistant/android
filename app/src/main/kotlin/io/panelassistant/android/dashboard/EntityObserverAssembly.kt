package io.panelassistant.android.dashboard

/**
 * Prepares an explicit starter from the packaged loader and generated native collector. A host must
 * replace the legacy document-start learner before using this assembly; it never stacks collectors.
 */
internal object EntityObserverAssembly {
    private const val EXPORT = "export function installEntityObserverLoad"
    private const val PORT = "__panelAssistantNativeObserverPort"

    fun script(
        haUrl: String,
        documentOrigins: Collection<String>,
        loadSource: String,
        featureCostsEnabled: Boolean = true,
        accessOnly: Boolean = false,
        mountedEntityCardWitness: Boolean = false,
        autoEntitiesDeviceGrid: Boolean = false,
    ): String {
        require(!autoEntitiesDeviceGrid || mountedEntityCardWitness)
        require(loadSource.length <= 65_536 && loadSource.indexOf(EXPORT) >= 0 && loadSource.indexOf(EXPORT) == loadSource.lastIndexOf(EXPORT))
        val module = loadSource.replaceFirst(EXPORT, "function installEntityObserverLoad")
        require(!Regex("\\b(?:export|import)\\b").containsMatchIn(module))
        val collector = EntityLearningProtocol.documentStartScript(
            haUrl,
            documentOrigins,
            featureCostsEnabled,
            observerPortName = PORT,
            accessOnly = accessOnly,
            mountedEntityCardWitness = mountedEntityCardWitness,
        )
        val witnessOptions = buildString {
            if (mountedEntityCardWitness) append("mountedEntityCardWitness:true,")
            if (autoEntitiesDeviceGrid) append("autoEntitiesDeviceGrid:true,")
        }
        return """
            (()=>{
              let load=null,started=false,closed=false,published=false,pagehide=null;
              function removePort(){try{if(load&&window.$PORT===load)delete window.$PORT}catch(e){}}
              function stop(reason){
                closed=true;
                try{if(load)load.stop(reason)}catch(e){}
                removePort();
                try{if(pagehide)window.removeEventListener('pagehide',pagehide)}catch(e){}
                try{if(published&&window.__panelAssistantStartEntityObserver===start)delete window.__panelAssistantStartEntityObserver}catch(e){}
              }
              let native;
              $module
              function start(options){
                if(started||closed)return null;
                try{
                  // These collisions are checked before even reading the caller's prototype.
                  if(window.top!==window||window.__panelAssistantWebView!==true||window.__panelAssistantEntityObserverNative!==native||
                    '__haPaneldEntityLearning' in window||'$PORT' in window)return null;
                  if(!options||typeof options!=='object'||Array.isArray(options))return null;
                  const keys=Object.keys(options);
                  if(keys.some(key=>!['panelPrototype','codec','viewForLoad','onProjection'].includes(key)))return null;
                  const {panelPrototype,codec,viewForLoad,onProjection}=options;
                  if(!panelPrototype||!['object','function'].includes(typeof panelPrototype)||typeof codec!=='function'||
                    typeof viewForLoad!=='function'||(onProjection!==undefined&&typeof onProjection!=='function'))return null;
                  if(Object.hasOwn(panelPrototype,Symbol.for('panel-assistant.entity-observer-load')))return null;
                  started=true;
                  load=installEntityObserverLoad({host:window,panelPrototype,codec,native,viewForLoad,$witnessOptions
                    ...(onProjection===undefined?{}:{onProjection})});
                  if(!load.active)throw Error('observer_load_setup');
                  if('__haPaneldEntityLearning' in window||'$PORT' in window||window.__panelAssistantEntityObserverNative!==native)throw Error('observer_setup_changed');
                  Object.defineProperty(window,'$PORT',{value:load,configurable:true,enumerable:false,writable:false});
                  try{
                    $collector
                  }finally{removePort()}
                  if(!load.active)throw Error('observer_collector_setup');
                  return load;
                }catch(e){stop('observer_assembly_failed');return null}
              }
              try{
                if(window.top!==window||window.__panelAssistantWebView!==true||'__panelAssistantStartEntityObserver' in window)return;
                native=window.__panelAssistantEntityObserverNative;
                if(!native||!['begin','capture','callback','sourceError'].every(key=>typeof native[key]==='function'))return;
                Object.defineProperty(window,'__panelAssistantStartEntityObserver',{value:start,configurable:true,enumerable:false,writable:false});
                published=true;
                pagehide=()=>stop('document_ended');window.addEventListener('pagehide',pagehide,{once:true});
              }catch(e){stop('observer_assembly_setup_failed')}
            })();
        """.trimIndent()
    }
}
