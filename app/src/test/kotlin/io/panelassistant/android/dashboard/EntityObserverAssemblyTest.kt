package io.panelassistant.android.dashboard

import io.panelassistant.android.testsupport.Node
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** Executes the packaged load module and generated app collector through the opt-in assembly. */
class EntityObserverAssemblyTest {
    private fun script(
        accessOnly: Boolean = false,
        mountedEntityCardWitness: Boolean = false,
        autoEntitiesDeviceGrid: Boolean = false,
    ): String {
        // Source-text reason: execute the real packaged loader through its production assembly builder.
        val loadSource = File("src/main/assets/entity-observer-load.mjs").readText()
        return EntityObserverAssembly.script(
            "https://ha.example", setOf("https://ha.example"), loadSource,
            featureCostsEnabled = false, accessOnly = accessOnly, mountedEntityCardWitness = mountedEntityCardWitness,
            autoEntitiesDeviceGrid = autoEntitiesDeviceGrid,
        )
    }

    private fun node(body: String) {
        Node.assumeAvailable()
        val (code, output) = Node.run(stdin = """
            const assert=require('node:assert/strict'),vm=require('node:vm');
            function fixture(){
              const events=[],callbacks=[],projections=[],legacy=[],retired=[],intervals=new Map(),intervalHistory=[],listeners=new Map();
              let interval=0,nativeClosed=0,config={title:'C'};
              const value={state:'on'},states={'light.one':value,'light.two':{state:'off'}},getterError=Error('original getter');
              Object.defineProperty(states,'sensor.throw',{enumerable:true,get(){throw getterError}});
              const connection={sendMessagePromise(message){events.push('core');assert.equal(message.type,'lovelace/config');return Promise.resolve(config)}};
              const root={hass:{states,connection}};
              const host={location:{href:'https://ha.example/test/main',pathname:'/test/main'},
                document:{querySelector(){return root}},URL,TextEncoder,performance:{now(){return 0}},
                setInterval(fn,ms){const id=++interval;intervals.set(id,{fn,ms});intervalHistory.push({id,fn,ms});return id},
                clearInterval(id){intervals.delete(id)},setTimeout,clearTimeout,queueMicrotask,
                addEventListener(name,fn){listeners.set(name,fn)},removeEventListener(name,fn){if(listeners.get(name)===fn)listeners.delete(name)},
                haPaneldV2:{postMessage(raw){legacy.push(raw)}},console};
              function Socket(){};Socket.prototype.send=function(){};Socket.prototype.addEventListener=function(){};
              Object.assign(Socket,{CONNECTING:0,OPEN:1,CLOSING:2,CLOSED:3});host.WebSocket=Socket;
              host.window=host;host.top=host;host.__panelAssistantWebView=true;
              const native={
                async begin(input){events.push('begin');return {...input,handle:input.request,nonce:'native-'+input.request,life:'accepted-life',context:'lease'}},
                async capture(input){events.push('capture');assert.equal(input.source.hash,'c'.repeat(64));return {handle:input.handle,accepted:true}},
                async callback(input){callbacks.push(input);return {handle:input.handle,accepted:true}},
                async sourceError(input){retired.push(input);return {handle:input.handle,accepted:true}},
                close(){nativeClosed++}
              };
              host.__panelAssistantEntityObserverNative=native;
              class Panel{
                constructor(){this.hass=root.hass;this.urlPath='test';this.isConnected=true;this.lovelace={editMode:false}}
                async _fetchConfig(force=false){const raw=await this.hass.connection.sendMessagePromise({type:'lovelace/config',url_path:this.urlPath,force});this._setLovelaceConfig(true,raw);return raw}
                _setLovelaceConfig(_fresh,raw){events.push('publish');this.lovelace.rawConfig=raw}
              }
              const originalFetch=Panel.prototype._fetchConfig,originalPublish=Panel.prototype._setLovelaceConfig;
              const codec=raw=>{events.push('codec');assert.equal(raw,config);return {version:'pa-lovelace-source-v1',hash:'c'.repeat(64)}};
              const options={panelPrototype:Panel.prototype,codec,viewForLoad:()=> 'main',onProjection:value=>projections.push(value)};
              return {host,native,root,states,value,getterError,Panel,panel:new Panel(),options,events,callbacks,projections,legacy,retired,
                intervals,intervalHistory,listeners,originalFetch,originalPublish,get config(){return config},context:vm.createContext(host),
                nextConfig(){config={...config}},
                flush(){intervalHistory.find(({ms})=>ms===2000).fn()},get nativeClosed(){return nativeClosed}};
            }
            const watchdog=setTimeout(()=>{console.error('assembly caller did not settle');process.exit(1)},5000);
            (async()=>{
              $body
            })().then(()=>clearTimeout(watchdog),error=>{clearTimeout(watchdog);console.error(error);process.exitCode=1});
        """.trimIndent())
        assertEquals(output, 0, code)
    }

    @Test fun explicitStartRunsActualCollectorWithFreshSourceOwnershipAndUnchangedPageReads() {
        val assembly = JSONObject.quote(script())
        node("""
            const f=fixture();vm.runInContext($assembly,f.context);
            assert.equal(f.intervals.size,0);assert.deepEqual(f.events,[]);
            assert.equal(f.Panel.prototype._fetchConfig,f.originalFetch);
            const port=f.host.__panelAssistantStartEntityObserver(f.options);
            assert.ok(port&&port.active);assert.ok(f.intervals.size>=2);
            assert.equal(Object.hasOwn(f.host,'__panelAssistantNativeObserverPort'),false,'temporary port must be removed after setup');
            assert.equal(await f.panel._fetchConfig(),f.config);
            assert.deepEqual(f.events,['begin','core','codec','capture','publish']);
            assert.equal(f.root.hass.states['light.one'],f.value);assert.equal(f.root.hass.states['light.one'],f.value);
            assert.equal('sensor.absent' in f.root.hass.states,false);
            assert.throws(()=>f.root.hass.states['sensor.throw'],error=>error===f.getterError,'original getter error identity survives');
            f.flush();await port.settled();
            assert.equal(f.callbacks.length,1);assert.equal(f.projections.length,1);
            const callback=f.callbacks[0],raw=callback.raw,message=JSON.parse(raw),projection=f.projections[0];
            assert.equal(callback.handle,'entity-load-1');assert.equal(message.type,'entityLearningAccesses');
            assert.deepEqual(message.payload.accessed,{'light.one':2,'sensor.throw':1});assert.deepEqual(message.payload.missing,['sensor.absent']);
            assert.ok(f.legacy.includes(raw),'the existing typed legacy callback remains unchanged');
            assert.equal(projection.raw,raw);assert.equal(projection.owners.length,1);
            assert.equal(projection.owners[0].owner.source.hash,'c'.repeat(64));
            assert.equal(projection.owners[0].owner.dashboard,'test');assert.equal(projection.owners[0].owner.view,'main');
            assert.equal(projection.audit_eligible,false);assert.equal(projection.complete,false);
            f.listeners.get('pagehide')({});
        """.trimIndent())
    }

    @Test fun optInWitnessKeepsBoundedRawBatchesAndIdentifiesTheMountedReadOnly() {
        val stock = JSONObject.quote(script(accessOnly = true))
        val candidate = JSONObject.quote(script(accessOnly = true, mountedEntityCardWitness = true))
        node("""
            const ids=Array.from({length:4000},(_,index)=>'sensor.registry_'+index);
            const target=ids.at(-1);
            for(const [optIn,assembly] of [[false,$stock],[true,$candidate]]){
              const f=fixture();
              for(const id of ids)f.states[id]={entity_id:id,state:id};
              class EntityCard{
                render(){return this.hass.states[this._config.entity]?.state}
              }
              f.host.customElements={get(){return EntityCard}};
              vm.runInContext(assembly,f.context);
              const port=f.host.__panelAssistantStartEntityObserver(f.options);
              assert.equal(await f.panel._fetchConfig(),f.config);
              const stateMap=f.root.hass.states;
              const root={localName:'hui-root',parentElement:f.panel,lovelace:f.panel.lovelace,_curView:0};
              const container={localName:'hui-view-container',getRootNode:()=>({host:root})};
              const view={localName:'hui-view',parentElement:container,lovelace:root.lovelace,index:0};
              container.lastElementChild=view;root._viewRoot=container;
              const card=Object.assign(new EntityCard(),{isConnected:true,parentElement:view,_config:{entity:target},hass:f.root.hass});
              for(const id of ids)assert.equal(stateMap[id],f.states[id]);
              assert.equal(card.render(),target);
              assert.throws(()=>stateMap['sensor.throw'],error=>error===f.getterError);
              f.flush();await port.settled();
              assert.equal(port.active,optIn);
              assert.deepEqual(f.legacy,[]);
              if(!optIn){
                assert.equal(f.callbacks.length,0);
                assert.deepEqual(f.retired.map(row=>row.error),['collector_loss']);
                continue;
              }
              assert.ok(f.callbacks.length>1);
              const access=new Map();
              for(const [index,{handle,raw}] of f.callbacks.entries()){
                assert.equal(handle,'entity-load-1');
                assert.ok(Buffer.byteLength(raw)<=65536);
                assert.equal(raw,f.projections[index].raw);
                const projection=f.projections[index];
                assert.equal(projection.audit_eligible,false);
                assert.equal(projection.complete,false);
                const entries=Object.entries(JSON.parse(raw).payload.accessed);
                assert.ok(entries.length<=1024);
                for(const [id,count] of entries)access.set(id,(access.get(id)??0)+count);
              }
              assert.deepEqual(access,new Map(ids.map(id=>[id,id===target?2:1]).concat([['sensor.throw',1]])));
              assert.deepEqual(f.projections.flatMap(row=>Array.from(row.owners[0].rendered)),[target]);
              assert.equal(port.losses.callbacks,0);
              f.listeners.get('pagehide')({});
            }
        """.trimIndent())
    }

    @Test fun theFiniteGridObserverNeedsBothItsExplicitAssemblyOptionAndNativeOperation() {
        val diagnostic = JSONObject.quote(script(accessOnly = true, mountedEntityCardWitness = true))
        val admitted = JSONObject.quote(script(accessOnly = true, mountedEntityCardWitness = true, autoEntitiesDeviceGrid = true))
        node("""
            for(const [assembly,hasOperation,wantsHook] of [[$diagnostic,true,false],[$admitted,false,false],[$admitted,true,true]]){
              const f=fixture();
              class EntityCard{render(){return this.hass.states[this._config.entity]}}
              class AutoEntities{}
              const r=function(){return Promise.resolve([])},i=function(){return Promise.resolve()};
              const original=function(){return r.apply(this,arguments)};
              Object.assign(AutoEntities.prototype,{
                setConfig:function(t){var e,n,r,i=this;if(!t)throw new Error("No configuration.");i._config=t;},
                update_entities:original,
                update_card:function(t){return i.apply(this,arguments)}
              });
              f.host.customElements={get(name){return name==='auto-entities'?AutoEntities:EntityCard}};
              if(hasOperation)f.native.cohort=()=>{throw Error('no cohort without an actual admitted generation')};
              vm.runInContext(assembly,f.context);
              const port=f.host.__panelAssistantStartEntityObserver(f.options);
              assert.ok(port?.active);
              assert.equal(AutoEntities.prototype.update_entities!==original,wantsHook);
              const loaded=await f.panel._fetchConfig();
              assert.equal(loaded,f.config);
              f.listeners.get('pagehide')({});
              assert.equal(AutoEntities.prototype.update_entities,original);
            }
        """.trimIndent())
    }

    @Test fun preexistingLegacyCollectorOrTemporaryPortRefusesBeforeTouchingDependencies() {
        val assembly = JSONObject.quote(script())
        node("""
            for(const key of ['__haPaneldEntityLearning','__panelAssistantNativeObserverPort']){
              const f=fixture(),sentinel=key==='__haPaneldEntityLearning'?false:{};f.host[key]=sentinel;
              vm.runInContext($assembly,f.context);
              const options=new Proxy({}, {get(){throw Error('occupied observer must refuse before reading dependencies')}});
              const start=f.host.__panelAssistantStartEntityObserver;
              assert.equal(typeof start==='function'?start(options):null,null);
              assert.equal(f.Panel.prototype._fetchConfig,f.originalFetch);assert.equal(f.Panel.prototype._setLovelaceConfig,f.originalPublish);
              assert.equal(f.intervals.size,0);assert.deepEqual(f.events,[]);assert.equal(f.host[key],sentinel);
              assert.equal(f.host.__panelAssistantEntityObserverNative,f.native);
            }
        """.trimIndent())
    }

    @Test fun unownedCallbacksKeepOneImmutableReceiptAndCumulativeLossCountsWithoutForwarding() {
        val assembly = JSONObject.quote(script())
        node("""
            const f=fixture();vm.runInContext($assembly,f.context);
            const port=f.host.__panelAssistantStartEntityObserver(f.options);
            f.intervalHistory.find(({ms})=>ms===1000).fn();
            assert.equal(f.root.hass.states['light.one'],f.value);assert.equal(f.root.hass.states['light.one'],f.value);
            assert.equal('sensor.absent' in f.root.hass.states,false);assert.equal('sensor.absent' in f.root.hass.states,false);
            f.flush();await port.settled();
            const first=port.losses;
            assert.equal(port.active,true);assert.equal(first.callbacks,1);assert.equal(first.accessed,2);assert.equal(first.missing,1);
            assert.equal(first.last.reason,'unqualified_read_ownership');assert.equal(first.last.audit_eligible,false);assert.equal(first.last.complete,false);
            assert.equal(first.last.raw,f.projections[0].raw);assert.equal(first.last.utf8Bytes,new TextEncoder().encode(first.last.raw).length);
            assert.equal(first.last.owners.length,1);assert.equal(first.last.owners[0].owner,null);assert.equal(first.last.owners[0].lifetime_clean,false);
            for(const value of [first,first.last,first.last.owners,first.last.owners[0],first.last.owners[0].accessed,first.last.owners[0].missing])assert.ok(Object.isFrozen(value));
            assert.equal(Reflect.set(first,'callbacks',99),false);assert.equal(Reflect.set(first.last.owners[0].accessed,'light.one',99),false);
            assert.equal(f.root.hass.states['light.two'],f.states['light.two']);assert.equal('sensor.other' in f.root.hass.states,false);
            f.flush();await port.settled();
            assert.equal(port.active,true);assert.equal(port.losses.callbacks,2);assert.equal(port.losses.accessed,3);assert.equal(port.losses.missing,2);
            assert.notEqual(port.losses.last,first.last);assert.equal(port.losses.last.raw,f.projections[1].raw);
            assert.equal(first.callbacks,1);assert.equal(first.last.raw,f.projections[0].raw,'previously exported custody stays immutable');
            assert.deepEqual(f.events,[]);assert.equal(f.callbacks.length,0,'unknown reads cannot acquire a native handle');
            f.listeners.get('pagehide')({});
        """.trimIndent())
    }

    @Test fun malformedUnknownCallbacksStillStopInsteadOfEnteringLossCustody() {
        val assembly = JSONObject.quote(script())
        node("""
            for(const payload of [
              {accessed:{'light.one':0},missing:[]},
              {accessed:{'light.one':2},missing:[]},
              {accessed:{'light.other':1},missing:[]},
              {accessed:{'light.one':1},missing:{}},
              {accessed:{'light.one':1},missing:[],extra:true}
            ]){
              const f=fixture();vm.runInContext($assembly,f.context);
              const port=f.host.__panelAssistantStartEntityObserver(f.options);
              f.intervalHistory.find(({ms})=>ms===1000).fn();assert.equal(f.root.hass.states['light.one'],f.value);
              port.flush(JSON.stringify({type:'entityLearningAccesses',payload}));await port.settled();
              assert.equal(port.active,false);assert.equal(f.Panel.prototype._fetchConfig,f.originalFetch);
              assert.equal(port.losses.callbacks,0);assert.equal(port.losses.last,null);assert.equal(f.projections.length,0);assert.equal(f.callbacks.length,0);
              assert.equal(f.root.hass.states['light.one'],f.value);assert.equal(await f.panel._fetchConfig(),f.config,'the unchanged page still loads after observer failure');
              f.listeners.get('pagehide')({});
            }
        """.trimIndent())
    }

    @Test fun pendingCapturedReadsAtANewLoadBoundaryStayInExplicitCustodyWithoutPoisoningTheSuccessor() {
        val assembly = JSONObject.quote(script())
        node("""
            const f=fixture();vm.runInContext($assembly,f.context);
            const port=f.host.__panelAssistantStartEntityObserver(f.options);
            assert.equal(await f.panel._fetchConfig(),f.config);assert.equal(f.root.hass.states['light.one'],f.value);
            f.nextConfig();assert.equal(await f.panel._fetchConfig(true),f.config);await port.settled();
            assert.equal(port.active,true);assert.equal(f.callbacks.length,0,'the superseded callback is not dispatched against a retired load');
            assert.equal(port.losses.callbacks,1);assert.equal(port.losses.accessed,1);assert.equal(port.losses.last.reason,'superseded_load_reads');
            assert.equal(port.losses.last.owners.length,1);assert.equal(port.losses.last.owners[0].owner.handle,'entity-load-1');
            assert.deepEqual(JSON.parse(port.losses.last.raw).payload,{accessed:{'light.one':1},missing:[]});
            assert.equal(f.root.hass.states['light.two'],f.states['light.two']);f.flush();await port.settled();
            assert.equal(port.active,true);assert.equal(f.callbacks.length,1);assert.equal(f.callbacks[0].handle,'entity-load-2');
            assert.deepEqual(JSON.parse(f.callbacks[0].raw).payload,{accessed:{'light.two':1},missing:[]});
            assert.equal(port.losses.callbacks,1,'successful successor callback cannot erase the retained predecessor loss');
            f.listeners.get('pagehide')({});
        """.trimIndent())
    }

    @Test fun aDashboardSavedWhileItsOldCardsStillDrawKeepsReportingWithoutAPageReload() {
        val assembly = JSONObject.quote(script(accessOnly = true))
        node("""
            const f=fixture();vm.runInContext($assembly,f.context);
            const port=f.host.__panelAssistantStartEntityObserver(f.options);
            assert.equal(await f.panel._fetchConfig(),f.config);
            const capture=f.native.capture;
            f.native.capture=input=>{assert.equal(f.root.hass.states['light.one'],f.value);return capture(input)};
            f.nextConfig();assert.equal(await f.panel._fetchConfig(),f.config);
            for(let batch=0;batch<2;batch++){assert.equal('sensor.absent' in f.root.hass.states,false);f.flush();await port.settled()}
            assert.equal(port.active,true);
            assert.deepEqual(f.callbacks.map(({handle,raw})=>[handle,JSON.parse(raw).payload]),
              Array(2).fill(['entity-load-2',{accessed:{},missing:['sensor.absent']}]));
            assert.equal(port.losses.callbacks,1);assert.deepEqual(JSON.parse(port.losses.last.raw).payload,{accessed:{'light.one':1},missing:[]});
            f.listeners.get('pagehide')({});
        """.trimIndent())
    }

    @Test fun mixedOldAndCurrentReadsRetireOnlyTheCurrentLoadAndLeaveAFutureFreshLoadReachable() {
        val assembly = JSONObject.quote(script())
        node("""
            const f=fixture();vm.runInContext($assembly,f.context);
            const port=f.host.__panelAssistantStartEntityObserver(f.options);
            assert.equal(await f.panel._fetchConfig(),f.config);const oldStates=f.root.hass.states;
            f.nextConfig();assert.equal(await f.panel._fetchConfig(true),f.config);
            assert.equal(oldStates['light.one'],f.value);assert.equal(f.root.hass.states['light.two'],f.states['light.two']);
            f.flush();await port.settled();await Promise.resolve();
            assert.equal(port.active,true);assert.equal(f.callbacks.length,0);
            const loss=port.losses.last;assert.equal(port.losses.callbacks,1);assert.equal(port.losses.accessed,2);
            assert.equal(loss.owners.length,2);assert.deepEqual(Array.from(loss.owners,bin=>bin.owner.handle),['entity-load-1','entity-load-2']);
            assert.equal(loss.owners[0].lifetime_clean,false);assert.equal(loss.owners[1].lifetime_clean,true);
            assert.equal(f.retired.filter(value=>value.error==='unqualified_read_ownership').length,1);
            assert.equal(f.retired.find(value=>value.error==='unqualified_read_ownership').handle,'entity-load-2');
            f.nextConfig();assert.equal(await f.panel._fetchConfig(true),f.config);assert.equal(f.root.hass.states['light.one'],f.value);
            f.flush();await port.settled();
            assert.equal(port.active,true);assert.equal(f.callbacks.length,1);assert.equal(f.callbacks[0].handle,'entity-load-3');
            assert.deepEqual(JSON.parse(f.callbacks[0].raw).payload,{accessed:{'light.one':1},missing:[]});
            assert.equal(port.losses.last,loss,'fresh admission does not erase earlier loss custody');
            f.listeners.get('pagehide')({});
        """.trimIndent())
    }

    @Test fun missingDependenciesAndFaultyCodecCannotBreakTheOriginalConfigLoad() {
        val assembly = JSONObject.quote(script())
        node("""
            for(const change of [()=>({}),options=>({...options,panelPrototype:{}}),options=>({...options,codec:null}),options=>({...options,viewForLoad:null})]){
              const f=fixture();vm.runInContext($assembly,f.context);
              assert.equal(f.host.__panelAssistantStartEntityObserver(change(f.options)),null);
              assert.equal(f.Panel.prototype._fetchConfig,f.originalFetch);assert.equal(f.Panel.prototype._setLovelaceConfig,f.originalPublish);
              assert.equal(f.intervals.size,0);assert.deepEqual(f.events,[]);
              assert.equal(await f.panel._fetchConfig(),f.config);assert.deepEqual(f.events,['core','publish']);
            }
            const f=fixture();vm.runInContext($assembly,f.context);
            const port=f.host.__panelAssistantStartEntityObserver({...f.options,codec(){throw Error('deliberately broken codec')}});
            assert.ok(port&&port.active);
            assert.equal(await f.panel._fetchConfig(),f.config,'observer failure releases the unchanged Core response');
            assert.equal(port.active,false);assert.equal(f.panel.lovelace.rawConfig,f.config);
            assert.equal(f.callbacks.length,0);assert.equal(f.Panel.prototype._fetchConfig,f.originalFetch);
        """.trimIndent())
    }

    @Test fun repeatedStartAndPagehideKeepTheirCapturedLoadWithoutClosingTheNativePort() {
        val assembly = JSONObject.quote(script())
        node("""
            const unopened=fixture();vm.runInContext($assembly,unopened.context);
            const retainedStart=unopened.host.__panelAssistantStartEntityObserver;
            unopened.listeners.get('pagehide')({});
            assert.equal(unopened.host.__panelAssistantStartEntityObserver,undefined);
            assert.equal(unopened.host.__panelAssistantEntityObserverNative,unopened.native);
            assert.equal(retainedStart(unopened.options),null,'a saved starter cannot revive a document that ended before setup');
            assert.equal(unopened.Panel.prototype._fetchConfig,unopened.originalFetch);
            assert.equal(unopened.Panel.prototype._setLovelaceConfig,unopened.originalPublish);
            assert.equal(unopened.intervals.size,0);assert.deepEqual(unopened.events,[]);assert.equal(unopened.nativeClosed,0);
            const f=fixture();vm.runInContext($assembly,f.context);
            const start=f.host.__panelAssistantStartEntityObserver,port=start(f.options);
            assert.ok(port&&port.active);const installed=f.Panel.prototype._fetchConfig,timers=f.intervals.size;
            assert.equal(start(f.options),null);assert.equal(port.active,true);
            assert.equal(f.Panel.prototype._fetchConfig,installed);assert.equal(f.intervals.size,timers);
            await f.panel._fetchConfig();const retained=f.root.hass.states;
            retained['light.one'];f.listeners.get('pagehide')({});await port.settled();await Promise.resolve();
            assert.equal(port.active,false);assert.equal(f.Panel.prototype._fetchConfig,f.originalFetch);
            assert.equal(retained['light.two'],f.states['light.two']);
            f.flush();await port.settled();
            assert.equal(f.callbacks.length,0,'retired reads never acquire a later/current load');
            assert.equal(f.nativeClosed,0,'native bootstrap owns native channel disposal');
            assert.equal(start(f.options),null);
        """.trimIndent())
    }

    @Test fun unmarkedSubframeMissingOrReplacedNativeDocumentsRemainInert() {
        val assembly = JSONObject.quote(script())
        node("""
            for(const condition of ['unmarked','subframe','missing-native','replaced-native']){
              const f=fixture();
              if(condition==='unmarked')delete f.host.__panelAssistantWebView;
              if(condition==='subframe')f.host.top={};
              if(condition==='missing-native')delete f.host.__panelAssistantEntityObserverNative;
              vm.runInContext($assembly,f.context);
              if(condition==='replaced-native')f.host.__panelAssistantEntityObserverNative={...f.native};
              const start=f.host.__panelAssistantStartEntityObserver;
              assert.equal(typeof start==='function'?start(f.options):null,null);
              assert.equal(f.Panel.prototype._fetchConfig,f.originalFetch);assert.equal(f.Panel.prototype._setLovelaceConfig,f.originalPublish);
              assert.equal(f.intervals.size,0);assert.deepEqual(f.events,[]);
              assert.equal(Object.hasOwn(f.host,'__panelAssistantNativeObserverPort'),false);
            }
        """.trimIndent())
    }
}
