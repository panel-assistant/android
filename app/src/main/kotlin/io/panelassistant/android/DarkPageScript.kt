package io.panelassistant.android

/**
 * Tells the dashboard it is hidden, or shown again, whatever the engine says. Camera cards close their
 * stream when the page hides, most from a timer up to a minute later; but a page the engine hides loses its
 * timers, in GeckoView at once and in newer WebViews after a minute, while a WebRTC stream plays on. So the
 * page is told first, and hidden and frozen once its cards have closed. Until it is told otherwise it does
 * not hear the engine's own changes: a second "hidden" would start the cards' timers again.
 *
 * An MJPEG image has no such clean-up, so it is closed here. Home Assistant goes on giving images new
 * addresses in the dark, and adding new ones: until the wake a stream's address is only remembered, whichever
 * image it is set on and however, and the images still on the page then open their latest one.
 */
internal object DarkPageScript {
    private const val STATE = "__haPanelDark"

    /** A page the engine has already hidden is not told twice: some players would forget their first timer. */
    val HIDE =
        """
        (()=>{try{
          if(window.$STATE)return;
          const stream=/\/camera_proxy_stream\/|\bmjpe?g\b/i;
          const image=HTMLImageElement.prototype,element=Element.prototype,src=Object.getOwnPropertyDescriptor(image,'src');
          const held=new Map();
          const hold=(target,address)=>{held.set(target,address);element.removeAttribute.call(target,'src');};
          const dark=window.$STATE={held,src,swallow:event=>{if(event.isTrusted)event.stopImmediatePropagation();}};
          const visit=root=>{
            root.querySelectorAll('img').forEach(target=>{if(stream.test(target.src))hold(target,target.src);});
            root.querySelectorAll('*').forEach(child=>{if(child.shadowRoot)visit(child.shadowRoot);});
          };
          visit(document);
          Object.defineProperty(image,'src',{...src,
            get(){return held.has(this)?held.get(this):src.get.call(this);},
            set(value){if(stream.test(value))hold(this,value);else{held.delete(this);src.set.call(this,value);}}});
          image.setAttribute=function(name,value){if(name==='src')this.src=value;else element.setAttribute.call(this,name,value);};
          const hidden=document.hidden;
          window.addEventListener('visibilitychange',dark.swallow,true);
          Object.defineProperty(document,'hidden',{configurable:true,get:()=>true});
          Object.defineProperty(document,'visibilityState',{configurable:true,get:()=>'hidden'});
          if(!hidden)document.dispatchEvent(new Event('visibilitychange',{bubbles:true}));
        }catch(_){}})()
        """.trimIndent()

    /** Still hidden by the engine, the page hears it is shown from the engine itself a moment later. */
    val SHOW =
        """
        (()=>{
          const dark=window.$STATE;
          if(!dark)return;
          delete window.$STATE;
          window.removeEventListener('visibilitychange',dark.swallow,true);
          delete document.hidden;
          delete document.visibilityState;
          Object.defineProperty(HTMLImageElement.prototype,'src',dark.src);
          delete HTMLImageElement.prototype.setAttribute;
          dark.held.forEach((address,target)=>{if(target.isConnected)target.src=address;});
          if(!document.hidden)document.dispatchEvent(new Event('visibilitychange',{bubbles:true}));
        })()
        """.trimIndent()
}
