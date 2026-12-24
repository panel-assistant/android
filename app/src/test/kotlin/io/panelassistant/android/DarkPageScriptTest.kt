package io.panelassistant.android

import io.panelassistant.android.testsupport.Node
import org.junit.Assert.assertEquals
import org.junit.Test

class DarkPageScriptTest {
    /**
     * What a camera card hears over a dark spell: hidden once, whenever the engine really hides the page, then
     * shown once. And what its MJPEG images do, which stream for as long as they have an address.
     */
    @Test fun `the page hears one hide and one show and its camera images close between them`() {
        Node.assumeAvailable()
        val harness =
            """
            global.window=globalThis;
            const heard=[],opened=[],engine={hidden:false},engineEvent={};
            let first=[]; // the window's capturing listeners, which run before any of the page's on the document
            window.addEventListener=(type,listener,capture)=>{if(type!=='visibilitychange'||!capture)throw Error(type);first.push(listener);};
            window.removeEventListener=(type,listener)=>{first=first.filter(other=>other!==listener);};
            class Document{
              get hidden(){return engine.hidden;}
              get visibilityState(){return engine.hidden?'hidden':'visible';}
              dispatchEvent(event){
                let stopped=false;
                first.forEach(listener=>listener({isTrusted:event===engineEvent,stopImmediatePropagation(){stopped=true;}}));
                if(!stopped)heard.push(document.visibilityState);
              }
            }
            const engineHides=hidden=>{engine.hidden=hidden;document.dispatchEvent(engineEvent);};
            global.Element=class{
              setAttribute(name,value){if(name==='src')this.load(String(value));}
              removeAttribute(name){if(name==='src')this.address='';}
            };
            global.HTMLImageElement=class extends Element{
              constructor(src,isConnected=true){super();this.isConnected=isConnected;this.src=src;}
              get src(){return this.address;}
              set src(value){this.load(value);}
              load(address){this.address=address;opened.push(address);}
            };
            const Image=HTMLImageElement;
            const page=(images=[],elements=[])=>selector=>selector==='img'?images:elements;
            const hide=()=>{${'$'}HIDE;};
            const show=()=>{${'$'}SHOW;};
            const expect=(list,want,label)=>{const got=JSON.stringify(list.splice(0));if(got!==JSON.stringify(want))throw Error(label+': '+got);};
            const stream='http://ha:8123/api/camera_proxy_stream/camera.door?token=';
            const camera=new Image(stream+1);
            const relay=new Image('http://ha:1984/api/stream.mjpeg?src=yard');
            const still=new Image('http://ha:8123/api/camera_proxy/camera.door?token=1');
            global.document=new Document();
            document.querySelectorAll=page([relay,still],[{shadowRoot:{querySelectorAll:page([],[{shadowRoot:{querySelectorAll:page([camera])}}])}}]);
            opened.length=0;

            show();
            expect(heard,[],'a wake with nothing hidden');
            hide();
            expect(heard,['hidden'],'told it is hidden while the engine still shows it');
            hide();
            engineHides(true);
            expect(heard,[],'the engine hiding it later, and a second screen-off');
            if(camera.address!==''||relay.address!=='')throw Error('a camera stream stayed open');
            if(!still.address)throw Error('a still picture was closed');
            camera.src=stream+2;
            camera.src=stream+3;
            relay.setAttribute('src','http://ha:1984/api/stream.mjpeg?src=gate');
            const added=new Image(stream+7),dropped=new Image(stream+8);
            dropped.isConnected=false;
            expect(opened,[],'new addresses, and new images, in the dark');
            still.src='http://ha:8123/api/camera_proxy/camera.door?token=2';
            expect(opened,['http://ha:8123/api/camera_proxy/camera.door?token=2'],'a still picture goes on changing');
            if(camera.src!==stream+3)throw Error('the page does not read back what it set: '+camera.src);

            show();
            expect(heard,[],'the engine has not shown it yet');
            engineHides(false);
            expect(heard,['visible'],'the engine shows it');
            expect(opened.sort(),['http://ha:1984/api/stream.mjpeg?src=gate',stream+3,stream+7].sort(),'the images still on the page, on wake');

            hide();
            engineHides(true);
            engineHides(false);
            expect(heard,['hidden'],'the engine shows it before the page is told');
            show();
            expect(heard,['visible'],'then it is told');
            opened.length=0;
            camera.src=stream+4;
            camera.setAttribute('src',stream+5);
            expect(opened,[stream+4,stream+5],'the page owns its image again');
            engineHides(true);
            expect(heard,['hidden'],'and hears the engine again');
            hide();
            expect(heard,[],'the engine had already hidden it');
            engineHides(false);
            show();
            expect(heard,['visible'],'shown once after that too');
            """.trimIndent()
                .replace("${'$'}HIDE", DarkPageScript.HIDE).replace("${'$'}SHOW", DarkPageScript.SHOW)
        val (code, output) = Node.run(stdin = harness)
        assertEquals(output, 0, code)
    }
}
