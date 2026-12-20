package io.panelassistant.android

import android.os.Handler
import android.webkit.WebView
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import io.panelassistant.android.dashboard.EntityLearningProtocol
import io.panelassistant.android.dashboard.EntityObserverDocumentBridge
import io.panelassistant.android.dashboard.EntityObserverHostSource
import io.panelassistant.android.panelassistant.PanelAssistantFilterLoadOwner
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverPort
import io.panelassistant.android.panelassistant.PanelAssistantFilterReporter
import io.panelassistant.android.testsupport.Node
import java.io.File
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EntityObserverHostSourceTest {
    private val origins = setOf("https://ha.example")

    // Source-text reason: execute the packaged modules through the same source builder as the WebView.
    private fun script(codec: String = File("src/main/assets/entity-observer-codec.mjs").readText()): String =
        EntityObserverHostSource.script(
            DOCUMENT, "https://ha.example", origins,
            File("src/main/assets/entity-observer-native.mjs").readText(),
            File("src/main/assets/entity-observer-load.mjs").readText(), codec,
            featureCostsEnabled = false,
        )

    private fun bridge(
        scope: CoroutineScope,
        factory: ((EntityFilterTelemetry.Lease?) -> EntityObserverDocumentBridge?)? = null,
        lease: () -> EntityFilterTelemetry.Lease? = { null },
    ): DashboardFrontendBridge {
        val host = Proxy.newProxyInstance(
            DashboardFrontendBridge.Host::class.java.classLoader,
            arrayOf(DashboardFrontendBridge.Host::class.java),
        ) { _, method, _ -> when {
            method.name == "entityFilterLease" -> lease()
            method.returnType == java.lang.Boolean.TYPE -> true
            else -> null
        } } as DashboardFrontendBridge.Host
        return DashboardFrontendBridge(DashboardRendererRig.allocate(Handler::class.java), scope, host, factory)
    }

    @Test fun absentOrUnavailableObserverKeepsLegacyFallbackOnlyWhenThatBuildAllowsIt() {
        val config = Config(fakePreferences(mapOf("ha_url" to "https://ha.example", "dashboard_entity_learning" to true)).instance)
        val expected = if (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) null
            else EntityLearningProtocol.documentStartScript(config.haEffectiveUrl, origins, false)
        for (factory in listOf<((EntityFilterTelemetry.Lease?) -> EntityObserverDocumentBridge?)?>(
            null,
            { captured -> assertNull(captured); null },
            { captured -> assertNull(captured); error("optional source unavailable") },
        )) {
            val scope = CoroutineScope(Job())
            val bridge = bridge(scope, factory)
            try {
                bridge.openDocumentForCreate(config, 1)
                assertEquals(expected, bridge.legacyEntityLearningScript(config, origins, false))
                bridge.installObserver(DashboardRendererRig.allocate(SystemDashboardSurface::class.java), config) { error("default must not read assets") }
                assertEquals(expected, bridge.legacyEntityLearningScript(config, origins, false))
            } finally { bridge.abandonCreate(); scope.cancel() }
        }
    }

    @Test fun oneCapturedInitialPortSelectsReplacementAndAbandonmentClosesItWithoutReacquisition() = runBlocking {
        val config = Config(fakePreferences(mapOf("ha_url" to "https://ha.example", "dashboard_entity_learning" to true)).instance)
        val scope = CoroutineScope(Job())
        var captures = 0
        var statusReads = 0
        val port = PanelAssistantFilterObserverPort(PanelAssistantFilterLoadOwner(PanelAssistantFilterReporter())) { statusReads++; null }
        val bridge = bridge(scope, factory = { captures++; EntityObserverDocumentBridge.create(port) })
        try {
            bridge.openDocumentForCreate(config, 1)
            assertEquals(1, captures); assertEquals(0, statusReads)
            assertNull(bridge.legacyEntityLearningScript(config, origins, false))
            bridge.abandonCreate()
            assertEquals(1, captures); assertEquals(0, statusReads)
            assertNull(port.begin("after-retirement", "test", "main"))
            assertEquals("retirement must close the captured port before any later callback", 0, statusReads)
        } finally { bridge.abandonCreate(); scope.cancel() }
    }

    @Test fun factoryKeepsEachDocumentsCapturedLeaseAcrossReplacementAndLateClose() = runBlocking {
        val config = Config(fakePreferences(mapOf("ha_url" to "https://ha.example", "dashboard_entity_learning" to true)).instance)
        val scope = CoroutineScope(Job())
        val first = EntityFilterTelemetry.stopped()
        val second = EntityFilterTelemetry.stopped()
        var latest: EntityFilterTelemetry.Lease? = first
        var leaseReads = 0
        val captured = mutableListOf<EntityFilterTelemetry.Lease?>()
        val sampled = mutableListOf<EntityFilterTelemetry.Lease?>()
        val ports = mutableListOf<PanelAssistantFilterObserverPort>()
        val owner = PanelAssistantFilterLoadOwner(PanelAssistantFilterReporter())
        val bridge = bridge(scope, factory = { lease ->
            captured += lease
            val port = PanelAssistantFilterObserverPort(owner) { sampled += lease; null }
            ports += port
            EntityObserverDocumentBridge.create(port)
        }, lease = {
            leaseReads++
            latest.also { latest = second }
        })
        try {
            bridge.openDocumentForCreate(config, 1)
            assertSame(first, captured.single())
            assertEquals(1, leaseReads)
            assertTrue(sampled.isEmpty())
            assertNull(bridge.legacyEntityLearningScript(config, origins, false))

            bridge.openDocumentForCreate(config, 2)
            assertEquals(2, captured.size)
            assertSame(second, captured.last())
            assertEquals(2, leaseReads)
            latest = null
            assertNull(ports.first().begin("retired-document", "test", "main"))
            assertTrue(sampled.isEmpty())
            ports.first().close() // A late old-document close cannot close the separately captured port.
            assertNull(ports.last().begin("current-document", "test", "main"))
            assertSame(second, sampled.single())
            assertEquals("begin must not resolve the host's latest lease", 2, leaseReads)
            bridge.abandonCreate()
            assertNull(ports.last().begin("retired-successor", "test", "main"))
            assertEquals(1, sampled.size)
        } finally {
            bridge.abandonCreate()
            ports.forEach { it.close() }
            owner.close()
            EntityFilterTelemetry.stop(second)
            scope.cancel()
        }
    }

    private fun node(body: String) {
        Node.assumeAvailable()
        val source = JSONObject.quote(script())
        val theme = JSONObject.quote(ExternalAuthProtocol.dashboardThemeSocketJs(false, "https://ha.example", origins))
        val (code, output) = Node.run(stdin = """
            const assert=require('node:assert/strict'),vm=require('node:vm'),{createHash,webcrypto}=require('node:crypto');
            const source=$source,theme=$theme;
            const expectedHash=createHash('sha256').update(Buffer.from('pa-lovelace-source-v1\0o1:s5:viewsa0:')).digest('hex');
            const tick=()=>new Promise(resolve=>setImmediate(resolve));
            function fixture({pathname='/test/main',defined=true,registry=true,mounted=true,preload=false,crypto=webcrypto}={}){
              const events=[],rpc=[],legacy=[],intervals=new Map(),listeners=new Map(),store=new Map();
              let sequence=0,config,rootPresent=mounted,definitionReady=defined,define,usePreload=preload;
              const definition=new Promise(resolve=>{define=()=>{definitionReady=true;resolve()}});
              if(defined)define();
              const registered={url_path:'test',component_name:'lovelace'};
              const value={state:'on'},connection={sendMessagePromise(message){assert.equal(message.type,'lovelace/config');events.push('core');return Promise.resolve(config)}};
              const root={hass:{connection,states:{'light.named':value},...(registry?{panels:{test:registered}}:{})}};
              const host={location:{href:'https://ha.example'+pathname,pathname},URL,TextEncoder,crypto,performance:{now:()=>100},
                document:{querySelector:()=>rootPresent?root:null},queueMicrotask,setTimeout,clearTimeout,EventTarget,MessageEvent,
                setInterval(fn,ms){const id=++sequence;intervals.set(id,{fn,ms});return id},clearInterval:id=>intervals.delete(id),
                addEventListener(name,fn){if(!listeners.has(name))listeners.set(name,new Set());listeners.get(name).add(fn)},
                removeEventListener(name,fn){listeners.get(name)?.delete(fn)},
                localStorage:{getItem:key=>store.get(key)??null,setItem:(key,value)=>store.set(key,String(value)),removeItem:key=>store.delete(key)},
                matchMedia:query=>({media:query,matches:false}),haPaneldV2:{postMessage:raw=>legacy.push(raw)},console};
              host.window=host;host.top=host;
              class Socket extends EventTarget{constructor(url){super();this.url=url;this.wire=[]}send(raw){this.wire.push(JSON.parse(raw))}}
              Object.assign(Socket,{CONNECTING:0,OPEN:1,CLOSING:2,CLOSED:3});host.WebSocket=Socket;
              class Panel{
                constructor(){this.hass=root.hass;this.panel=registered;this.isConnected=true;this.lovelace={editMode:false};this.route={prefix:'/test',path:pathname.slice(5)}}
                get urlPath(){return this.panel.url_path}
                async _fetchConfig(force=false){const raw=usePreload?await Promise.resolve(config):await this.hass.connection.sendMessagePromise({type:'lovelace/config',url_path:this.urlPath,force});this._setLovelaceConfig(true,raw);return raw}
                _setLovelaceConfig(_fresh,raw){events.push('strategy');this.lovelace.rawConfig=raw;assert.equal(root.hass.states['light.named'],value);assert.equal('sensor.missing' in root.hass.states,false)}
              }
              const fetch=Panel.prototype._fetchConfig,publish=Panel.prototype._setLovelaceConfig;
              host.customElements={whenDefined(name){assert.equal(name,'ha-panel-lovelace');return definition},get:name=>definitionReady&&name==='ha-panel-lovelace'?Panel:undefined};
              const channel={onmessage:null,postMessage(raw){
                const request=JSON.parse(raw);rpc.push(request);events.push(request.method);
                let result;
                if(request.method==='begin')result={...request.params,handle:'captured-'+request.id,nonce:'native-'+request.id,life:'accepted-life'};
                else if(request.method==='capture'){assert.equal(request.params.source.hash,expectedHash);result={handle:request.params.handle,accepted:true}}
                else if(request.method==='callback'||request.method==='sourceError')result={handle:request.params.handle,accepted:true};
                else if(request.method==='close')return;
                else throw Error('unexpected RPC');
                queueMicrotask(()=>channel.onmessage?.({data:JSON.stringify({v:1,document:request.document,id:request.id,result})}));
              }};
              host.__panelAssistantEntityObserver=channel;
              const context=vm.createContext(host);config=vm.runInContext('({views:[]})',context);
              const panel=new Panel();
              return {host,root,registered,panel,Panel,fetch,publish,events,rpc,legacy,intervals,context,value,
                get config(){return config},define,mount(){rootPresent=true},useFreshConfig(){usePreload=false},
                hydrate(){root.hass.panels={test:registered};panel.hass=root.hass},
                event(name,detail){for(const fn of [...listeners.get(name)??[]])fn({type:name,detail})},
                flush(){const entry=[...intervals.values()].find(entry=>entry.ms===2000);assert.ok(entry);entry.fn()},
                async close(){this.event('pagehide');await tick()}};
            }
            const watchdog=setTimeout(()=>{console.error('host caller did not settle');process.exit(1)},5000);
            (async()=>{
              $body
            })().then(()=>clearTimeout(watchdog),error=>{clearTimeout(watchdog);console.error(error);process.exitCode=1});
        """.trimIndent())
        assertEquals(output, 0, code)
    }

    @Test fun actualSelectedSourceArmsOnlyAtFreshFetchAndLeavesThemeSocketOutermost() = node("""
        const f=fixture();vm.runInContext(theme,f.context);const outer=f.host.WebSocket;
        vm.runInContext(source,f.context);await tick();
        assert.equal(f.intervals.size,0,'definition discovery cannot start state polling');
        assert.equal(f.rpc.length,0);assert.equal(f.host.WebSocket,outer);
        assert.equal(await f.panel._fetchConfig(),f.config);await tick();
        assert.deepEqual(f.events,['begin','core','capture','strategy']);
        assert.equal(f.host.WebSocket,outer,'access-only collector must never replace the theme wrapper');
        const socket=new f.host.WebSocket('wss://ha.example/api/websocket');
        socket.send(JSON.stringify({id:1,type:'frontend/set_user_data',key:'theme',value:{dark:true}}));
        assert.equal(Object.hasOwn(socket.wire[0].value,'dark'),false,'actual theme wrapper does not save a forced preference');
        f.flush();await tick();
        const callback=f.rpc.find(frame=>frame.method==='callback');assert.ok(callback);
        assert.equal(callback.params.raw,JSON.stringify({type:'entityLearningAccesses',payload:{accessed:{'light.named':1},missing:['sensor.missing']}}));
        assert.equal(callback.document,'$DOCUMENT');assert.equal(f.rpc[0].params.dashboard,'test');assert.equal(f.rpc[0].params.view,'main');
        assert.equal(f.legacy.length,0,'selected callbacks never enter the old learning path');
        await f.close();assert.equal(f.intervals.size,0);assert.equal(f.Panel.prototype._fetchConfig,f.fetch);assert.equal(f.Panel.prototype._setLovelaceConfig,f.publish);
    """.trimIndent())

    @Test fun missingRegistryOrRootCanOnlyBindAfterHydrationAtAGenuinelyFreshFetch() = node("""
        for(const options of [{registry:false},{mounted:false}]){
          const f=fixture(options);vm.runInContext(source,f.context);await tick();
          assert.notEqual(f.Panel.prototype._fetchConfig,f.fetch,'only the passive discovery hook may exist before hydration');
          assert.equal(f.intervals.size,0);assert.equal(f.rpc.length,0);assert.equal(f.root.hass.states['light.named'],f.value);
          f.mount();f.hydrate();assert.equal(await f.panel._fetchConfig(),f.config);await tick();
          assert.deepEqual(f.events,['begin','core','capture','strategy']);
          f.flush();await tick();assert.equal(f.rpc.filter(frame=>frame.method==='callback').length,1);
          await f.close();assert.equal(f.intervals.size,0);assert.equal(f.Panel.prototype._fetchConfig,f.fetch);
        }
    """.trimIndent())

    @Test fun rawViewSuffixesIncludingEmptyAreNotNormalizedToSavedViewIndexes() = node("""
        for(const suffix of ['', '/', '/0', '/home', '/area%20one/more/']){
          const f=fixture({pathname:'/test'+suffix});vm.runInContext(source,f.context);await tick();
          assert.equal(await f.panel._fetchConfig(),f.config);await tick();
          assert.equal(f.rpc[0].params.view,suffix.slice(1));assert.equal(f.rpc[0].params.dashboard,'test');
          assert.equal(f.rpc.find(frame=>frame.method==='capture').params.source.hash,expectedHash);
          await f.close();
        }
    """.trimIndent())

    @Test fun unknownRegistrationAndAmbiguousLoadOwnershipRefuseWithoutChangingOriginalRendering() = node("""
        const changes=[f=>{f.registered.component_name='config'},f=>{delete f.root.hass.panels.test},
          f=>{f.registered.url_path='alias'},f=>{f.panel.panel={...f.registered}},f=>{f.panel.route.prefix='/alias'},
          f=>{f.panel.route.path='/other'},f=>{f.panel.hass={...f.root.hass,connection:{}}}];
        for(const change of changes){
          const f=fixture();vm.runInContext(source,f.context);await tick();change(f);
          if(f.panel.hass.connection!==f.root.hass.connection)f.panel.hass.connection.sendMessagePromise=f.root.hass.connection.sendMessagePromise;
          assert.equal(await f.panel._fetchConfig(),f.config);await tick();
          assert.equal(f.rpc.filter(frame=>frame.method==='begin').length,0);assert.equal(f.intervals.size,0);
          assert.equal(f.Panel.prototype._fetchConfig,f.fetch);assert.equal(f.panel.lovelace.rawConfig,f.config);await f.close();
        }
        const unrelated=fixture({pathname:'/config/devices'});vm.runInContext(source,unrelated.context);await tick();
        assert.equal(unrelated.Panel.prototype._fetchConfig,unrelated.fetch);assert.equal(unrelated.intervals.size,0);await unrelated.close();
    """.trimIndent())

    @Test fun sourceFailureAndSpaDepartureRestoreOriginalPageAndPendingDefinitionCannotReviveIt() = node("""
        const broken=fixture({crypto:{subtle:{digest(){throw Error('deliberate codec fault')}}}});
        vm.runInContext(source,broken.context);await tick();assert.equal(await broken.panel._fetchConfig(),broken.config);await tick();
        assert.equal(broken.panel.lovelace.rawConfig,broken.config);assert.equal(broken.intervals.size,0);
        assert.equal(broken.Panel.prototype._fetchConfig,broken.fetch);assert.equal(broken.rpc.some(frame=>frame.method==='callback'),false);await broken.close();
        const f=fixture();vm.runInContext(source,f.context);await tick();await f.panel._fetchConfig();
        f.host.location.pathname='/config/devices';f.event('location-changed');await tick();
        assert.equal(f.intervals.size,0);assert.equal(f.Panel.prototype._fetchConfig,f.fetch);assert.equal(f.root.hass.states['light.named'],f.value);await f.close();
        const waiting=fixture({defined:false});vm.runInContext(source,waiting.context);await waiting.close();waiting.define();await tick();
        assert.equal(waiting.Panel.prototype._fetchConfig,waiting.fetch);assert.equal(waiting.intervals.size,0);assert.equal(waiting.rpc.some(frame=>frame.method==='begin'),false);
    """.trimIndent())

    @Test fun preconsumedSourceRetainsUnknownLossWithoutPreventingALaterFreshLoad() = node("""
        const f=fixture({preload:true});vm.runInContext(source,f.context);await tick();
        assert.equal(await f.panel._fetchConfig(),f.config);await tick();
        assert.equal(f.panel.lovelace.rawConfig,f.config);assert.equal(f.rpc.some(frame=>['begin','capture'].includes(frame.method)),false);
        const port=f.Panel.prototype[Symbol.for('panel-assistant.entity-observer-load')];
        f.flush();await tick();
        assert.equal(port.active,true);assert.notEqual(f.Panel.prototype._fetchConfig,f.fetch);
        assert.equal(f.rpc.some(frame=>frame.method==='callback'),false,'unknown reads must not acquire a native handle');
        const loss=port.losses;
        assert.equal(loss.callbacks,1);assert.equal(loss.accessed,1);assert.equal(loss.missing,1);
        assert.equal(loss.last.reason,'unqualified_read_ownership');
        assert.equal(loss.last.raw,JSON.stringify({type:'entityLearningAccesses',payload:{accessed:{'light.named':1},missing:['sensor.missing']}}));
        assert.equal(loss.last.utf8Bytes,Buffer.byteLength(loss.last.raw,'utf8'));
        assert.equal(loss.last.owners.length,1);assert.equal(loss.last.owners[0].owner,null);
        assert.equal(loss.last.owners[0].lifetime_clean,false);
        assert.equal(loss.last.audit_eligible,false);assert.equal(loss.last.complete,false);
        assert.ok(Object.isFrozen(loss));assert.ok(Object.isFrozen(loss.last));
        const prior=f.events.length;f.useFreshConfig();
        assert.equal(await f.panel._fetchConfig(true),f.config);await tick();
        assert.deepEqual(f.events.slice(prior),['begin','core','capture','strategy']);
        f.flush();await tick();
        const callbacks=f.rpc.filter(frame=>frame.method==='callback');assert.equal(callbacks.length,1);
        assert.equal(callbacks[0].params.handle,f.rpc.find(frame=>frame.method==='capture').params.handle);
        assert.equal(callbacks[0].params.raw,loss.last.raw,'a new read batch has its own equal raw values, without replaying the old reads');
        assert.equal(port.losses.callbacks,1);assert.equal(port.active,true);
        await f.close();assert.equal(f.intervals.size,0);assert.equal(f.Panel.prototype._fetchConfig,f.fetch);
    """.trimIndent())

    @Test fun freshLoadBoundaryQuarantinesPendingPreloadReadsBeforeNewOwnership() = node("""
        const f=fixture({preload:true});vm.runInContext(source,f.context);await tick();
        assert.equal(await f.panel._fetchConfig(),f.config);await tick();
        const port=f.Panel.prototype[Symbol.for('panel-assistant.entity-observer-load')];
        assert.equal(port.losses.callbacks,0,'no timer flush has run');
        assert.equal(f.rpc.some(frame=>['begin','capture','callback'].includes(frame.method)),false);
        f.useFreshConfig();assert.equal(await f.panel._fetchConfig(true),f.config);await tick();
        assert.equal(port.losses.callbacks,1,'the genuine load boundary must account for pending unknown reads');
        assert.equal(port.losses.last.owners.length,1);assert.equal(port.losses.last.owners[0].owner,null);
        assert.equal(f.rpc.filter(frame=>frame.method==='begin').length,1);
        assert.equal(f.rpc.filter(frame=>frame.method==='capture').length,1);
        assert.equal(f.rpc.filter(frame=>frame.method==='callback').length,0,'preload reads never enter native ingress');
        f.flush();await tick();
        const callbacks=f.rpc.filter(frame=>frame.method==='callback');assert.equal(callbacks.length,1);
        assert.equal(callbacks[0].params.handle,f.rpc.find(frame=>frame.method==='capture').params.handle);
        const payload=JSON.parse(callbacks[0].params.raw).payload;
        assert.equal(payload.accessed['light.named'],1,'the preloaded count must not be relabelled or merged');
        assert.deepEqual(payload.missing,['sensor.missing']);
        assert.equal(port.losses.callbacks,1);assert.equal(port.active,true);
        await f.close();assert.equal(f.intervals.size,0);
    """.trimIndent())

    @Test fun malformedUnknownCallbacksStillStopWithoutLaunderingLossCustody() = node("""
        const malformed=[
          {type:'entityLearningAccesses',payload:{accessed:{'light.named':1},missing:'sensor.missing'}},
          {type:'entityLearningAccesses',payload:{accessed:{'light.named':2},missing:['sensor.missing']}},
          {type:'entityLearningAccesses',payload:{accessed:{'light.named':1},missing:['sensor.missing','sensor.missing']}},
          {type:'entityLearningAccesses',payload:{accessed:{'bad-id':1},missing:['sensor.missing']}}
        ];
        for(const raw of malformed){
          const f=fixture({preload:true});vm.runInContext(source,f.context);await tick();
          assert.equal(await f.panel._fetchConfig(),f.config);await tick();
          const port=f.Panel.prototype[Symbol.for('panel-assistant.entity-observer-load')];
          port.flush(JSON.stringify(raw));await tick();
          assert.equal(port.active,false);assert.equal(f.intervals.size,0);
          assert.equal(f.Panel.prototype._fetchConfig,f.fetch);assert.equal(f.panel.lovelace.rawConfig,f.config);
          assert.equal(port.losses.callbacks,0,'malformed input is an error, not retained as valid unknown reads');
          assert.equal(f.rpc.some(frame=>['begin','capture','callback'].includes(frame.method)),false);
          await f.close();
        }
    """.trimIndent())

    @Test fun registeredViewNavigationCannotReviveAnOldLoadAfterReturningToItsPath() = node("""
        const f=fixture();vm.runInContext(source,f.context);await tick();await f.panel._fetchConfig();await tick();
        const originalHandle=f.rpc.find(frame=>frame.method==='capture').params.handle;
        f.host.location.pathname='/test/other';f.panel.route.path='/other';f.event('location-changed');
        f.host.location.pathname='/test/main';f.panel.route.path='/main';f.event('location-changed');await tick();
        assert.equal(f.intervals.size,0);assert.equal(f.Panel.prototype._fetchConfig,f.fetch);
        assert.equal(f.rpc.some(frame=>frame.method==='sourceError'&&frame.params.handle===originalHandle),true);
        assert.equal(await f.panel._fetchConfig(),f.config);await tick();
        assert.equal(f.rpc.filter(frame=>frame.method==='begin').length,1,'returning to the old path cannot restore its lease');
        assert.equal(f.panel.lovelace.rawConfig,f.config);assert.equal(f.rpc.some(frame=>frame.method==='callback'),false);await f.close();
    """.trimIndent())

    @Test fun lovelaceDefaultViewRedirectKeepsABareDashboardLoadWhileOtherNavigationStillStops() = node("""
        const go=(f,path,detail)=>{f.host.location.pathname='/test'+path;f.panel.route.path=path;f.event('location-changed',detail)};
        // hui-root's own choice: the first view its _isVisible admits, by path or else by index.
        const lovelace=(f,views,visible=view=>view.visible!==false)=>{f.panel.lovelace.config={views};
          f.panel.shadowRoot={querySelector:name=>name==='hui-root'?{lovelace:f.panel.lovelace,_isVisible:visible}:null}};
        const bare=async(views)=>{const f=fixture({pathname:'/test'});vm.runInContext(source,f.context);await tick();
          assert.equal(await f.panel._fetchConfig(),f.config);await tick();if(views)lovelace(f,views);return f};
        const f=await bare([{path:'hidden',visible:false},{path:'home'},{path:'other'}]);assert.equal(f.rpc[0].params.view,'');
        go(f,'/home',{replace:true});await tick();
        assert.equal(f.rpc.some(frame=>frame.method==='sourceError'),false,'the default-view redirect is part of the bare load');
        f.flush();await tick();
        const callbacks=f.rpc.filter(frame=>frame.method==='callback');assert.equal(callbacks.length,1);
        assert.equal(callbacks[0].params.handle,f.rpc.find(frame=>frame.method==='capture').params.handle);
        go(f,'/other',{replace:true});await tick();
        assert.equal(f.intervals.size,0,'only one redirect follows the bare load');assert.equal(f.Panel.prototype._fetchConfig,f.fetch);
        assert.equal(f.rpc.some(frame=>frame.method==='sourceError'),true);await f.close();
        const indexed=await bare([{title:'no path'},{path:'later'}]);go(indexed,'/0',{replace:true});await tick();
        indexed.flush();await tick();assert.equal(indexed.rpc.filter(frame=>frame.method==='callback').length,1,'a pathless default is its index');await indexed.close();
        const cases=[[[{path:'home'},{path:'alternate'}],'/alternate',{replace:true},'a replacement to a view other than the default'],
          [[{path:'hidden',visible:false},{path:'home'}],'/hidden',{replace:true},'a view hui-root would not show'],
          [[{path:'home'}],'/home',{replace:false},'a pushed navigation'],[[{path:'home'}],'/home',undefined,'an event without detail'],
          [[{path:'home'}],'/home/more',{replace:true},'a deeper path'],[[{path:'home'}],'/home/',{replace:true},'a trailing slash'],
          [null,'/home',{replace:true},'no hui-root to name the default'],[[],'/0',{replace:true},'a dashboard without views']];
        for(const [views,path,detail,label] of cases){
          const g=await bare(views);go(g,path,detail);await tick();
          assert.equal(g.intervals.size,0,label);assert.equal(g.Panel.prototype._fetchConfig,g.fetch,label);
          assert.equal(g.rpc.some(frame=>frame.method==='callback'),false,label);await g.close();
        }
        const stale=await bare([{path:'home'}]);stale.panel.shadowRoot={querySelector:()=>({lovelace:{config:{views:[{path:'home'}]}},_isVisible:()=>true})};
        go(stale,'/home',{replace:true});await tick();assert.equal(stale.intervals.size,0,'only the hui-root of this load names its default');await stale.close();
        const viewed=fixture();vm.runInContext(source,viewed.context);await tick();await viewed.panel._fetchConfig();await tick();
        lovelace(viewed,[{path:'main'}]);viewed.host.location.pathname='/test/main/again';viewed.event('location-changed',{replace:true});await tick();
        assert.equal(viewed.intervals.size,0,'a load begun at a view path never follows a redirect');await viewed.close();
        const foreign=await bare([{path:'home'}]);foreign.host.location.pathname='/testing/home';foreign.event('location-changed',{replace:true});await tick();
        assert.equal(foreign.intervals.size,0,'a redirect leaves the dashboard prefix only as a departure');await foreign.close();
    """.trimIndent())

    @Test fun interposedDiscoveryRemainsOwnedByItsCallerWithoutRecursionOrCollectorStart() = node("""
        const f=fixture();vm.runInContext(source,f.context);await tick();
        const discovery=f.Panel.prototype._fetchConfig;let calls=0;
        function replacement(...args){calls++;return Reflect.apply(discovery,this,args)}
        f.Panel.prototype._fetchConfig=replacement;
        assert.equal(await f.panel._fetchConfig(),f.config);await tick();
        assert.equal(calls,1);assert.equal(f.Panel.prototype._fetchConfig,replacement);
        assert.equal(f.rpc.filter(frame=>frame.method==='begin').length,0);assert.equal(f.intervals.size,0);
        await f.close();assert.equal(f.Panel.prototype._fetchConfig,replacement);
        assert.equal(await f.panel._fetchConfig(),f.config);assert.equal(calls,2);
    """.trimIndent())

    @Test fun leftoverCodecImportsAndExportsAreRejectedBeforeInstallingSource() {
        // Source-text reason: malformed module fixtures exercise the source builder's public input boundary.
        val codec = File("src/main/assets/entity-observer-codec.mjs").readText()
        for (invalid in listOf("import 'untrusted';\n$codec", "$codec\nexport const extra=1;")) {
            assertThrows(IllegalArgumentException::class.java) { script(invalid) }
        }
    }

    private companion object { const val DOCUMENT = "11111111-1111-4111-8111-111111111111" }
}
