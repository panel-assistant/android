package io.panelassistant.android

import io.panelassistant.android.testsupport.Node
import org.junit.Assert.assertEquals
import org.junit.Test

class OfflineCopyScriptTest {
    @Test fun `the dashboard finds no service workers and what Home Assistant stored is removed`() {
        assertEquals(
            """{"offered":false,"workers":["https://ha/add-on/"],"caches":["a-card","workbox-a-card","workbox-precache-v2-https://ha/add-on/"],"databases":["workbox-expiration","icons"]}""",
            page(framed = false),
        )
    }

    @Test fun `an add-on's page in a frame keeps its service worker`() {
        assertEquals(
            """{"offered":true,"workers":["https://ha/","https://ha/add-on/"],""" +
                """"caches":["workbox-precache-v2-https://ha/","file-cache","brands","a-card","workbox-a-card","workbox-precache-v2-https://ha/add-on/"],"databases":["workbox-expiration","icons"]}""",
            page(framed = true),
        )
    }

    /** What Home Assistant's page still finds after the script ran on it. */
    private fun page(framed: Boolean): String {
        Node.assumeAvailable()
        val (code, output) = Node.run(
            stdin = """
                const define=(name,value)=>Object.defineProperty(globalThis,name,{value,configurable:true});
                let workers=['https://ha/','https://ha/add-on/'],databases=['workbox-expiration','icons'];
                let stored=['workbox-precache-v2-https://ha/','file-cache','brands','a-card','workbox-a-card','workbox-precache-v2-https://ha/add-on/'];
                class Navigator{
                  get serviceWorker(){return {getRegistrations:async()=>workers.map(scope=>({scope,unregister(){workers=workers.filter(it=>it!==scope);}}))};}
                }
                define('Navigator',Navigator);
                define('navigator',new Navigator());
                define('window',globalThis);
                define('top',$framed?{}:globalThis);
                define('location',{origin:'https://ha'});
                define('caches',{keys:async()=>[...stored],delete(name){stored=stored.filter(it=>it!==name);}});
                define('indexedDB',{deleteDatabase(name){databases=databases.filter(it=>it!==name);}});
                ${OfflineCopyScript.REMOVE};
                setTimeout(()=>console.log(JSON.stringify({offered:'serviceWorker' in navigator,workers,caches:stored,databases})),10);
            """.trimIndent(),
        )
        assertEquals(output, 0, code)
        return output.trim()
    }
}
