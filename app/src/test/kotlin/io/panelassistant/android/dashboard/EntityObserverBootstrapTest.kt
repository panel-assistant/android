package io.panelassistant.android.dashboard

import io.panelassistant.android.testsupport.Node
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Executes the packaged facade through the document-start builder its Android host installs. */
class EntityObserverBootstrapTest {
    // Source-text reason: execute the actual packaged module through the production bootstrap builder.
    private fun source(): String = File("src/main/assets/entity-observer-native.mjs").readText()
    private fun script(document: String = DOCUMENT_A): String = EntityObserverBootstrap.script(document, source())

    private fun node(body: String) {
        Node.assumeAvailable()
        val (code, output) = Node.run(stdin = """
            const assert=require('node:assert/strict'),vm=require('node:vm');
            function page({channel=true,subframe=false,post=null}={}){
              const sent=[],listeners=new Map(),timers=new Map();let timer=0;
              const host={setTimeout(fn){const id=++timer;timers.set(id,fn);return id},
                clearTimeout(id){timers.delete(id)},
                addEventListener(name,fn){listeners.set(name,fn)},
                removeEventListener(name,fn){if(listeners.get(name)===fn)listeners.delete(name)}};
              host.window=host;host.top=subframe?{}:host;
              Object.defineProperty(host,'navigator',{get(){throw Error('user agent must never be inspected')}});
              const bridge={postMessage:post??(raw=>sent.push(raw)),onmessage:null};
              if(channel)host.__panelAssistantEntityObserver=bridge;
              return {host,bridge,sent,listeners,timers,context:vm.createContext(host)};
            }
            function reply(page,request,value){page.bridge.onmessage({data:JSON.stringify({v:1,document:request.document,id:request.id,result:value})})}
            (async()=>{
              $body
            })().catch(error=>{console.error(error);process.exitCode=1});
        """.trimIndent())
        assertEquals(output, 0, code)
    }

    @Test fun missingChannelsLeaveNoRpcStateAndSubframesRemainUntouched() {
        val script = JSONObject.quote(script())
        node("""
            for(const options of [{channel:false},{post:4},{subframe:true}]){
              const p=page(options);
              assert.doesNotThrow(()=>vm.runInContext($script,p.context));
              assert.equal(p.host.__panelAssistantEntityObserverNative,undefined);
              assert.equal(p.sent.length,0);assert.equal(p.listeners.size,0);assert.equal(p.timers.size,0);
              // Explicit panel identity survives a missing observer channel on the main frame.
              assert.equal(p.host.__panelAssistantWebView,options.subframe?undefined:true);
            }
        """.trimIndent())
    }

    @Test fun activeBootstrapUsesItsNativeDocumentTokenAndPreservesRawCallbackText() {
        val script = JSONObject.quote(script())
        node("""
            const p=page();vm.runInContext($script,p.context);
            const native=p.host.__panelAssistantEntityObserverNative;
            assert.equal(typeof native.begin,'function');assert.equal(p.sent.length,0);
            const begin=native.begin({request:'entity-load-1',dashboard:'lovelace',view:'main'});
            const request=JSON.parse(p.sent[0]);
            assert.equal(request.document,${JSONObject.quote(DOCUMENT_A)});
            assert.equal(request.method,'begin');assert.equal(request.params.request,'entity-load-1');
            const ready={request:'entity-load-1',handle:'captured-handle',nonce:'native-nonce',life:'native-life',context:'lease'};
            reply(p,request,ready);
            assert.deepEqual(JSON.parse(JSON.stringify(await begin)),ready);
            const raw='{"type":"entityLearningAccesses","payload":{"accessed":{"light.room":3},"missing":["light.room"]}}';
            const callback=native.callback({handle:ready.handle,raw});
            const sent=JSON.parse(p.sent[1]);
            assert.equal(sent.document,request.document);assert.equal(sent.method,'callback');
            assert.equal(sent.params.handle,ready.handle);assert.equal(sent.params.raw,raw);
            reply(p,sent,{handle:ready.handle,accepted:true});
            assert.deepEqual(JSON.parse(JSON.stringify(await callback)),{handle:ready.handle,accepted:true});
            assert.equal(p.timers.size,0);
            p.listeners.get('pagehide')({});
            assert.equal(JSON.parse(p.sent.at(-1)).method,'close');
        """.trimIndent())
    }

    @Test fun pagehideAndLateForeignRepliesRetainTheirOriginalDocumentChannel() {
        val a = JSONObject.quote(script(DOCUMENT_A))
        val b = JSONObject.quote(script(DOCUMENT_B))
        node("""
            const a=page(),b=page();vm.runInContext($a,a.context);vm.runInContext($b,b.context);
            const old=a.host.__panelAssistantEntityObserverNative,current=b.host.__panelAssistantEntityObserverNative;
            const oldPromise=old.begin({request:'old',dashboard:'lovelace',view:'main'});
            const oldRefusal=assert.rejects(oldPromise,/entity_observer_closed/);
            const next=current.begin({request:'new',dashboard:'lovelace',view:'main'});
            const aRequest=JSON.parse(a.sent[0]),bRequest=JSON.parse(b.sent[0]);
            let settled=false;next.then(()=>{settled=true});
            a.listeners.get('pagehide')({});await oldRefusal;
            assert.equal(a.timers.size,0);assert.equal(JSON.parse(a.sent.at(-1)).document,aRequest.document);
            assert.equal(JSON.parse(a.sent.at(-1)).method,'close');assert.equal(b.sent.length,1);
            reply(b,aRequest,{handle:'old-handle'});await Promise.resolve();
            assert.equal(settled,false,'foreign reply cannot satisfy the successor document');
            reply(b,bRequest,{handle:'new-handle'});
            assert.deepEqual(JSON.parse(JSON.stringify(await next)),{handle:'new-handle'});
            await assert.rejects(old.sourceError({handle:'old-handle'}),/entity_observer_closed/);
            assert.equal(b.sent.length,1,'old teardown does not fetch or close a successor port');
            b.listeners.get('pagehide')({});assert.equal(b.timers.size,0);
        """.trimIndent())
    }

    @Test fun optInMarkerIsExplicitAndSetupFailureLeavesThePageUsable() {
        val script = JSONObject.quote(script())
        node("""
            const active=page();vm.runInContext($script,active.context);
            assert.equal(active.host.__panelAssistantWebView,true);
            const descriptor=Object.getOwnPropertyDescriptor(active.host,'__panelAssistantWebView');
            assert.equal(descriptor.writable,false);assert.equal(descriptor.configurable,false);
            active.listeners.get('pagehide')({});
            const broken=page();broken.host.addEventListener=()=>{throw Error('deliberately broken bootstrap')};
            assert.doesNotThrow(()=>vm.runInContext($script,broken.context));
            broken.host.pageValue={state:'on'};
            assert.equal(broken.host.pageValue.state,'on');
            assert.equal(broken.timers.size,0);
            assert.equal(broken.host.__panelAssistantEntityObserverNative,undefined,'failed setup must not expose a half-installed port');
        """.trimIndent())
    }

    @Test fun builderRejectsInvalidDocumentOrUnexpectedModuleExportsBeforeExecution() {
        val module = source()
        for (document in listOf("", "x".repeat(129), "bad\ncontext", "unicode-É")) {
            assertThrows(IllegalArgumentException::class.java) { EntityObserverBootstrap.script(document, module) }
        }
        for (invalid in listOf("", "export function other(){throw Error('must not execute')}",
            "import 'unexpected';\n$module", "$module\nexport const unexpected=1;")) {
            assertThrows(IllegalArgumentException::class.java) { EntityObserverBootstrap.script(DOCUMENT_A, invalid) }
        }
    }

    private companion object {
        const val DOCUMENT_A = "11111111-1111-4111-8111-111111111111"
        const val DOCUMENT_B = "22222222-2222-4222-8222-222222222222"
    }
}
