package io.panelassistant.android.gesture

/** Home Assistant's own quick search, opened the way its frontend opens it for a keyboard. */
internal object QuickSearch {
    /**
     * Presses Ctrl+K in the page, the frontend's shortcut for the quick search on every release the panel
     * supports; pressed again it closes it. A person can turn keyboard shortcuts off in their Home Assistant
     * profile, which says nothing about a gesture chosen on this panel, so they count as on for this one press.
     * Answers false until the frontend is connected.
     */
    const val OPEN_JS = """(function(){try{
var h=document.querySelector('home-assistant').hass;
if(!h||!h.connected)return false;
var on=h.enableShortcuts;h.enableShortcuts=true;
try{window.dispatchEvent(new KeyboardEvent('keydown',{key:'k',code:'KeyK',ctrlKey:true,bubbles:true,cancelable:true}))}
finally{h.enableShortcuts=on}
return true;
}catch(e){return false}})()"""
}
