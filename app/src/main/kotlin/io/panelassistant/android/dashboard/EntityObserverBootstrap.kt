package io.panelassistant.android.dashboard

import org.json.JSONObject

/** Embeds the packaged facade only for an explicitly prepared initial document. */
internal object EntityObserverBootstrap {
    private const val EXPORT = "export function createEntityObserverNativePort"

    fun script(document: String, source: String): String {
        require(document.length in 1..128 && document.all { it.code in 32..126 })
        require(source.length <= 65_536 && source.indexOf(EXPORT) >= 0 && source.indexOf(EXPORT) == source.lastIndexOf(EXPORT))
        val module = source.replaceFirst(EXPORT, "function createEntityObserverNativePort")
        require(!Regex("\\b(?:export|import)\\b").containsMatchIn(module))
        return """
            (()=>{
              let channel=null,facade=null,receive=null,pagehide=null,published=false;
              function stop(){
                try{facade&&facade.close()}catch(e){}
                try{if(channel&&channel.onmessage===receive)channel.onmessage=null}catch(e){}
                try{if(pagehide)window.removeEventListener('pagehide',pagehide)}catch(e){}
                try{if(published&&window.__panelAssistantEntityObserverNative===facade.native)delete window.__panelAssistantEntityObserverNative}catch(e){}
              }
              try{
                if(window.top!==window)return;
                ${InjectionScript.panelWebViewMarkerJs()}
                channel=window.__panelAssistantEntityObserver;
                if(!channel||typeof channel.postMessage!=='function'||Object.hasOwn(window,'__panelAssistantEntityObserverNative'))return;
                $module
                facade=createEntityObserverNativePort({document:${JSONObject.quote(document)},post:raw=>channel.postMessage(raw)});
                receive=event=>{try{facade.receive(event&&event.data)}catch(e){stop()}};
                channel.onmessage=receive;
                Object.defineProperty(window,'__panelAssistantEntityObserverNative',{value:facade.native,configurable:true,enumerable:false,writable:false});
                published=true;
                pagehide=()=>stop();window.addEventListener('pagehide',pagehide,{once:true});
              }catch(e){stop()}
            })();
        """.trimIndent()
    }
}
